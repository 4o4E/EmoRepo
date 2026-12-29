import WebSocket from "ws";
import { sanitizeText } from "./config.js";

// QQ 开放平台 GROUP_AND_C2C_EVENT 意图位（1 << 25）
export const GROUP_AND_C2C_INTENT = 1 << 25;

const OP = Object.freeze({
  DISPATCH: 0,
  HEARTBEAT: 1,
  IDENTIFY: 2,
  RESUME: 6,
  RECONNECT: 7,
  INVALID_SESSION: 9,
  HELLO: 10,
  HEARTBEAT_ACK: 11,
});

/**
 * QQ 官方机器人 WebSocket 网关客户端：
 * 仅转发单聊 C2C_MESSAGE_CREATE 事件，维护心跳、session_id 恢复与指数退避重连。
 */
export class QqGatewayClient {
  constructor(apiClient, { onC2cMessage, logger = console, secrets = [] } = {}) {
    this.apiClient = apiClient;
    this.onC2cMessage = onC2cMessage;
    this.logger = logger;
    this.secrets = secrets;
    this.ws = null;
    this.heartbeatTimer = null;
    this.reconnectTimer = null;
    this.sessionId = null;
    this.lastSeq = null;
    this.stopped = false;
    this.reconnectAttempt = 0;
  }

  async start() {
    this.stopped = false;
    await this.#connect();
  }

  async stop() {
    this.stopped = true;
    this.#clearTimers();
    if (this.ws) {
      const current = this.ws;
      this.ws = null;
      await new Promise((resolve) => {
        current.once("close", resolve);
        try {
          current.close(1000, "shutdown");
        } catch {
          resolve();
        }
      });
    }
  }

  async #connect() {
    if (this.stopped) return;
    this.#clearTimers();

    const gatewayUrl = await this.apiClient.getGatewayUrl();
    const token = await this.apiClient.getAccessToken();
    this.logger.info(`[gateway] 正在连接 QQ 网关: ${gatewayUrl}`);

    const ws = new WebSocket(gatewayUrl);
    this.ws = ws;

    ws.on("message", (raw) => {
      void this.#handleFrame(ws, token, raw);
    });

    ws.on("error", (error) => {
      this.logger.error(`[gateway] WebSocket 错误: ${sanitizeText(error.message, this.secrets)}`);
    });

    ws.on("close", (code, reasonBuffer) => {
      if (this.ws === ws) {
        this.ws = null;
      }
      this.#clearHeartbeat();
      const reason = reasonBuffer ? reasonBuffer.toString("utf8") : "";
      if (this.stopped) {
        this.logger.info(`[gateway] 连接已关闭 (code=${code})`);
        return;
      }
      this.logger.warn(`[gateway] 连接断开 (code=${code}, reason=${reason || "none"})，准备重连`);
      // 认证或意图类致命错误清空 session 重新 Identify
      if (code === 4004 || code === 4010 || code === 4011 || code === 4012 || code === 4013 || code === 4014) {
        this.sessionId = null;
        this.lastSeq = null;
      }
      this.#scheduleReconnect();
    });
  }

  async #handleFrame(ws, token, raw) {
    let payload;
    try {
      payload = JSON.parse(raw.toString("utf8"));
    } catch {
      this.logger.warn("[gateway] 忽略无法解析的网关帧");
      return;
    }

    if (typeof payload.s === "number") {
      this.lastSeq = payload.s;
    }

    switch (payload.op) {
      case OP.HELLO: {
        const interval = payload.d?.heartbeat_interval;
        if (typeof interval === "number" && interval > 0) {
          this.#startHeartbeat(ws, interval);
        }
        if (this.sessionId && this.lastSeq !== null) {
          this.#send(ws, {
            op: OP.RESUME,
            d: {
              token: `QQBot ${token}`,
              session_id: this.sessionId,
              seq: this.lastSeq,
            },
          });
        } else {
          this.#send(ws, {
            op: OP.IDENTIFY,
            d: {
              token: `QQBot ${token}`,
              intents: GROUP_AND_C2C_INTENT,
              shard: [0, 1],
              properties: {
                $os: process.platform,
                $browser: "emorepo-qqbot",
                $device: "emorepo-qqbot",
              },
            },
          });
        }
        break;
      }

      case OP.DISPATCH: {
        if (payload.t === "READY") {
          this.sessionId = payload.d?.session_id ?? null;
          this.reconnectAttempt = 0;
          this.logger.info(
            `[gateway] 已就绪（bot=${payload.d?.user?.username || "unknown"}, session=${this.sessionId || "none"}）`,
          );
          return;
        }
        if (payload.t === "RESUMED") {
          this.reconnectAttempt = 0;
          this.logger.info("[gateway] 会话已恢复 (RESUMED)");
          return;
        }
        if (payload.t === "C2C_MESSAGE_CREATE" && this.onC2cMessage) {
          try {
            await this.onC2cMessage(payload.d);
          } catch (error) {
            this.logger.error(
              `[gateway] 处理私聊消息异常: ${sanitizeText(error.message || String(error), this.secrets)}`,
            );
          }
        }
        break;
      }

      case OP.HEARTBEAT_ACK:
        break;

      case OP.RECONNECT:
        this.logger.info("[gateway] 收到平台重连通知 (op=7)");
        ws.close(4000, "reconnect");
        break;

      case OP.INVALID_SESSION:
        this.logger.warn("[gateway] 收到无效会话通知 (op=9)，将重新鉴权");
        this.sessionId = null;
        this.lastSeq = null;
        ws.close(4000, "invalid session");
        break;

      default:
        break;
    }
  }

  #startHeartbeat(ws, intervalMs) {
    this.#clearHeartbeat();
    this.heartbeatTimer = setInterval(() => {
      if (ws.readyState === WebSocket.OPEN) {
        this.#send(ws, { op: OP.HEARTBEAT, d: this.lastSeq });
      }
    }, intervalMs);
    if (typeof this.heartbeatTimer.unref === "function") {
      this.heartbeatTimer.unref();
    }
  }

  #scheduleReconnect() {
    if (this.stopped || this.reconnectTimer) return;
    this.reconnectAttempt += 1;
    const delayMs = Math.min(30_000, 1000 * 2 ** Math.min(this.reconnectAttempt - 1, 5));
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      void this.#connect().catch((error) => {
        this.logger.error(`[gateway] 重连失败: ${sanitizeText(error.message || String(error), this.secrets)}`);
        this.#scheduleReconnect();
      });
    }, delayMs);
    if (typeof this.reconnectTimer.unref === "function") {
      this.reconnectTimer.unref();
    }
  }

  #send(ws, payload) {
    if (ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(payload));
    }
  }

  #clearHeartbeat() {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
  }

  #clearTimers() {
    this.#clearHeartbeat();
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }
}
