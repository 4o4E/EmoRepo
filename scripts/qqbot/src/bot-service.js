import { renderTemplate, sanitizeText } from "./config.js";
import { ProtocolError, inspectImageContent } from "./protocol.js";

const MAX_SEEN_MSG_IDS = 5000;

/**
 * 单聊表情收录核心业务编排：
 * - msg_id 幂等去重
 * - 一次性内存配对码校验 / 白名单鉴权（非授权消息静默忽略）
 * - 附件下载 + 魔数校验（非图片/不支持消息回复不支持）
 * - 协议入库（重复提示、新增按配置回执并进入无感防抖队列）
 * - Git Push 成功/失败按模板被动回复
 */
export class BotService {
  constructor({ config, pairing, gitSync, apiClient, logger = console }) {
    this.config = config;
    this.pairing = pairing;
    this.gitSync = gitSync;
    this.apiClient = apiClient;
    this.logger = logger;
    this.seenMsgIds = new Set();

    this.gitSync.onPushSuccess = async (batch) => {
      await this.#notifyPushSuccess(batch);
    };
    this.gitSync.onPushError = async (batch) => {
      await this.#notifyPushError(batch);
    };
  }

  async handleC2cMessage(event) {
    if (!event || typeof event !== "object") return;
    const msgId = typeof event.id === "string" ? event.id : "";
    const openid = event.author?.user_openid || event.author?.id || "";
    if (!msgId || !openid) return;

    if (this.#isDuplicateEvent(msgId)) {
      return;
    }

    // 未完成配对时，仅接受匹配的内存一次性配对码，其他消息一律静默忽略
    if (!this.pairing.isPaired()) {
      const paired = this.pairing.tryPair(openid, event.content || "");
      if (!paired) {
        return;
      }
      this.logger.info(`[pairing] 配对成功，已绑定授权用户并写入配对文件`);
      await this.#safeReply(openid, msgId, this.config.messages.pairingSuccess, {
        package: this.config.defaultPackage,
      });
      return;
    }

    // 已配对后，非授权用户的私聊一律静默忽略
    if (!this.pairing.isAuthorized(openid)) {
      return;
    }

    const attachments = Array.isArray(event.attachments) ? event.attachments : [];
    if (attachments.length === 0) {
      await this.#safeReply(openid, msgId, this.config.messages.unsupported, {
        package: this.config.defaultPackage,
      });
      return;
    }

    const validBuffers = [];
    let unsupportedCount = 0;

    for (const attachment of attachments) {
      const url = attachment?.url;
      if (typeof url !== "string" || url.trim().length === 0) {
        unsupportedCount += 1;
        continue;
      }
      let bytes;
      try {
        bytes = await this.apiClient.downloadAttachment(url);
      } catch (error) {
        const safeError = sanitizeText(error.message || String(error), this.config.secrets);
        this.logger.error(`[bot] 下载附件失败: ${safeError}`);
        await this.#safeReply(openid, msgId, this.config.messages.onError, {
          package: this.config.defaultPackage,
          error: safeError,
        });
        return;
      }

      try {
        inspectImageContent(bytes);
        validBuffers.push(bytes);
      } catch (error) {
        if (error instanceof ProtocolError) {
          unsupportedCount += 1;
        } else {
          throw error;
        }
      }
    }

    if (validBuffers.length === 0) {
      await this.#safeReply(openid, msgId, this.config.messages.unsupported, {
        package: this.config.defaultPackage,
      });
      return;
    }

    let importResults;
    try {
      importResults = await this.gitSync.runExclusive(async () =>
        this.gitSync.repository.importImages(this.config.defaultPackage, validBuffers),
      );
    } catch (error) {
      const safeError = sanitizeText(error.message || String(error), this.config.secrets);
      this.logger.error(`[bot] 写入本地仓库失败: ${safeError}`);
      await this.#safeReply(openid, msgId, this.config.messages.onError, {
        package: this.config.defaultPackage,
        error: safeError,
      });
      return;
    }

    const added = importResults.filter((item) => item.status === "added");
    const duplicates = importResults.filter((item) => item.status === "duplicate");

    if (added.length > 0) {
      const filenames = added.map((item) => item.record.name);
      this.logger.info(
        `[bot] 已本地入库 ${added.length} 张表情到 ${this.config.defaultPackage}: ${filenames.join(", ")}`,
      );
      await this.#safeReply(openid, msgId, this.config.messages.onAdded, {
        package: this.config.defaultPackage,
        count: added.length,
        duplicate_count: duplicates.length,
        filename: filenames.join(","),
      });
      this.gitSync.schedulePush({
        packageName: this.config.defaultPackage,
        filenames,
        replyTarget: { openid, msgId },
      });
    }

    if (duplicates.length > 0) {
      const dupFilenames = duplicates.map((item) => item.record.name);
      this.logger.info(
        `[bot] 检测到 ${duplicates.length} 张重复表情（${this.config.defaultPackage}）: ${dupFilenames.join(", ")}`,
      );
      await this.#safeReply(openid, msgId, this.config.messages.onDuplicate, {
        package: this.config.defaultPackage,
        count: added.length,
        duplicate_count: duplicates.length,
        filename: dupFilenames.join(","),
      });
    }

    if (unsupportedCount > 0) {
      await this.#safeReply(openid, msgId, this.config.messages.unsupported, {
        package: this.config.defaultPackage,
      });
    }
  }

  async #notifyPushSuccess(batch) {
    if (!batch.replyTarget) return;
    this.logger.info(
      `[git-sync] 已推送 ${batch.count} 张表情到 ${batch.packageName} (commit=${batch.commit})`,
    );
    await this.#safeReply(batch.replyTarget.openid, batch.replyTarget.msgId, this.config.messages.onPushed, {
      package: batch.packageName,
      count: batch.count,
      filename: batch.filenames.join(","),
      commit: batch.commit,
    });
  }

  async #notifyPushError(batch) {
    if (!batch.replyTarget) return;
    await this.#safeReply(batch.replyTarget.openid, batch.replyTarget.msgId, this.config.messages.onError, {
      package: batch.packageName,
      count: batch.count,
      filename: batch.filenames.join(","),
      error: batch.error,
    });
  }

  async #safeReply(openid, msgId, template, vars) {
    const text = renderTemplate(template, vars).trim();
    if (!text) return;
    try {
      await this.apiClient.replyC2cMessage(openid, msgId, text);
    } catch (error) {
      this.logger.error(
        `[bot] 发送回复消息失败: ${sanitizeText(error.message || String(error), this.config.secrets)}`,
      );
    }
  }

  #isDuplicateEvent(msgId) {
    if (this.seenMsgIds.has(msgId)) {
      return true;
    }
    this.seenMsgIds.add(msgId);
    if (this.seenMsgIds.size > MAX_SEEN_MSG_IDS) {
      const oldest = this.seenMsgIds.values().next().value;
      this.seenMsgIds.delete(oldest);
    }
    return false;
  }
}
