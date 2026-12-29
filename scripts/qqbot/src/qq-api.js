import { sanitizeText } from "./config.js";

const MAX_ATTACHMENT_BYTES = 64 * 1024 * 1024;
const MAX_SEQ_CACHE_SIZE = 2000;

export class QqApiError extends Error {
  constructor(message, { status = 0, code = null } = {}) {
    super(message);
    this.name = "QqApiError";
    this.status = status;
    this.code = code;
  }
}

/**
 * QQ 开放平台 OpenAPI v2 客户端：
 * - 自动缓存并在过期前刷新 access_token
 * - 获取 WebSocket Gateway 地址
 * - 单聊被动回复（自动按 msg_id 递增 msg_seq 避免平台去重）
 * - 有界限流下载附件图片
 */
export class QqApiClient {
  constructor(config, { fetchImpl = globalThis.fetch, now = () => Date.now() } = {}) {
    this.config = config;
    this.fetch = fetchImpl;
    this.now = now;
    this.accessToken = null;
    this.tokenExpiresAt = 0;
    this.tokenPromise = null;
    this.msgSeqMap = new Map();
  }

  async getAccessToken({ forceRefresh = false } = {}) {
    // 提前 60 秒主动刷新，与 QQ 官方文档建议一致
    if (!forceRefresh && this.accessToken && this.now() < this.tokenExpiresAt - 60_000) {
      return this.accessToken;
    }
    if (this.tokenPromise) {
      return this.tokenPromise;
    }
    this.tokenPromise = this.#fetchAccessToken().finally(() => {
      this.tokenPromise = null;
    });
    return this.tokenPromise;
  }

  async getGatewayUrl() {
    const data = await this.#requestJson("GET", "/gateway");
    if (!data || typeof data.url !== "string" || !data.url.startsWith("ws")) {
      throw new QqApiError("获取 QQ WebSocket Gateway 地址失败：返回缺少有效 url");
    }
    return data.url;
  }

  /**
   * 单聊被动回复：空文案直接跳过，同一 msg_id 自动递增 msg_seq。
   */
  async replyC2cMessage(openid, msgId, content) {
    if (!content || content.trim().length === 0) {
      return null;
    }
    const seq = this.#nextMsgSeq(msgId);
    return this.#requestJson("POST", `/v2/users/${encodeURIComponent(openid)}/messages`, {
      content,
      msg_type: 0,
      msg_id: msgId,
      msg_seq: seq,
    });
  }

  /**
   * 立即下载 QQ 附件临时 URL，限制最大 64 MiB 防止异常大文件撑爆内存。
   */
  async downloadAttachment(rawUrl, maxBytes = MAX_ATTACHMENT_BYTES) {
    const url = normalizeAttachmentUrl(rawUrl);
    const response = await this.fetch(url, { method: "GET" });
    if (!response.ok) {
      throw new QqApiError(`下载附件失败 (HTTP ${response.status})`, { status: response.status });
    }
    const contentLengthHeader = response.headers?.get?.("content-length");
    if (contentLengthHeader) {
      const expected = Number.parseInt(contentLengthHeader, 10);
      if (Number.isFinite(expected) && expected > maxBytes) {
        throw new QqApiError(`附件体积超过 ${Math.floor(maxBytes / (1024 * 1024))} MiB 上限`);
      }
    }

    if (response.body && typeof response.body.getReader === "function") {
      const reader = response.body.getReader();
      const chunks = [];
      let total = 0;
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        total += value.byteLength;
        if (total > maxBytes) {
          await reader.cancel();
          throw new QqApiError(`附件体积超过 ${Math.floor(maxBytes / (1024 * 1024))} MiB 上限`);
        }
        chunks.push(Buffer.from(value));
      }
      return Buffer.concat(chunks, total);
    }

    const arrayBuffer = await response.arrayBuffer();
    if (arrayBuffer.byteLength > maxBytes) {
      throw new QqApiError(`附件体积超过 ${Math.floor(maxBytes / (1024 * 1024))} MiB 上限`);
    }
    return Buffer.from(arrayBuffer);
  }

  async #fetchAccessToken() {
    const response = await this.fetch(this.config.qq.tokenUrl, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        appId: this.config.qq.appId,
        clientSecret: this.config.qq.appSecret,
      }),
    });

    const text = await response.text();
    let payload;
    try {
      payload = JSON.parse(text);
    } catch {
      throw new QqApiError(`获取 AccessToken 返回非 JSON (HTTP ${response.status})`, {
        status: response.status,
      });
    }

    if (!response.ok || !payload.access_token) {
      const detail = sanitizeText(payload.message || text, this.config.secrets);
      throw new QqApiError(
        `获取 QQ AccessToken 失败 (HTTP ${response.status}, code=${payload.code ?? "unknown"}): ${detail}`,
        { status: response.status, code: payload.code ?? null },
      );
    }

    const expiresInSeconds = Number.parseInt(String(payload.expires_in ?? "7200"), 10);
    this.accessToken = payload.access_token;
    this.tokenExpiresAt = this.now() + (Number.isFinite(expiresInSeconds) ? expiresInSeconds : 7200) * 1000;
    return this.accessToken;
  }

  async #requestJson(method, apiPath, body = undefined, retriedAuth = false) {
    const token = await this.getAccessToken({ forceRefresh: retriedAuth });
    const url = `${this.config.qq.apiBaseUrl}${apiPath}`;
    const headers = {
      Authorization: `QQBot ${token}`,
    };
    const init = { method, headers };
    if (body !== undefined) {
      headers["Content-Type"] = "application/json";
      init.body = JSON.stringify(body);
    }

    const response = await this.fetch(url, init);
    if (response.status === 401 && !retriedAuth) {
      this.accessToken = null;
      return this.#requestJson(method, apiPath, body, true);
    }

    const text = await response.text();
    let payload = null;
    if (text.length > 0) {
      try {
        payload = JSON.parse(text);
      } catch {
        payload = { raw: text };
      }
    }

    if (!response.ok) {
      const detail = sanitizeText(payload?.message || text, this.config.secrets);
      throw new QqApiError(
        `QQ API ${method} ${apiPath} 失败 (HTTP ${response.status}, code=${payload?.code ?? "unknown"}): ${detail}`,
        { status: response.status, code: payload?.code ?? null },
      );
    }
    return payload;
  }

  #nextMsgSeq(msgId) {
    const key = String(msgId);
    const current = this.msgSeqMap.get(key) ?? 0;
    const next = current + 1;
    this.msgSeqMap.delete(key);
    this.msgSeqMap.set(key, next);
    if (this.msgSeqMap.size > MAX_SEQ_CACHE_SIZE) {
      const oldestKey = this.msgSeqMap.keys().next().value;
      this.msgSeqMap.delete(oldestKey);
    }
    return next;
  }
}

export function normalizeAttachmentUrl(rawUrl) {
  if (typeof rawUrl !== "string" || rawUrl.trim().length === 0) {
    throw new QqApiError("附件缺少有效下载链接");
  }
  const trimmed = rawUrl.trim();
  const normalized = trimmed.startsWith("//") ? `https:${trimmed}` : trimmed;
  let parsed;
  try {
    parsed = new URL(normalized);
  } catch {
    throw new QqApiError("附件下载链接格式非法");
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    throw new QqApiError("附件下载链接协议不受支持");
  }
  return parsed.toString();
}
