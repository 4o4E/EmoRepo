import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

// 去除易混淆字符（0/O/1/I/L）便于用户在手机上输入
const CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

export function generatePairingCode() {
  const bytes = crypto.randomBytes(8);
  const chars = [];
  for (let i = 0; i < 8; i += 1) {
    chars.push(CODE_ALPHABET[bytes[i] % CODE_ALPHABET.length]);
  }
  return `${chars.slice(0, 4).join("")}-${chars.slice(4).join("")}`;
}

/**
 * 管理 QQ 单聊用户授权与一次性内存配对码：
 * 1. ALLOWED_USER_OPENIDS 非空时直接使用白名单，不生成配对码；
 * 2. 否则尝试读取本地配对文件，若已绑定则不生成配对码；
 * 3. 若均未绑定，每次启动在内存中生成随机一次性配对码，绑定成功后原子落盘并销毁内存码。
 */
export class PairingManager {
  constructor({ allowedUserOpenids = [], pairingFile, codeGenerator = generatePairingCode } = {}) {
    this.pairingFile = pairingFile;
    this.codeGenerator = codeGenerator;
    this.authorizedOpenids = new Set();
    this.pendingCode = null;
    this.mode = "uninitialized";

    if (allowedUserOpenids.length > 0) {
      for (const openid of allowedUserOpenids) {
        this.authorizedOpenids.add(openid);
      }
      this.mode = "env";
      return;
    }

    const saved = this.#loadPairingFile();
    if (saved) {
      this.authorizedOpenids.add(saved);
      this.mode = "paired-file";
      return;
    }

    this.pendingCode = this.codeGenerator();
    this.mode = "pending-pairing";
  }

  isPaired() {
    return this.authorizedOpenids.size > 0;
  }

  getPendingCode() {
    return this.pendingCode;
  }

  isAuthorized(openid) {
    return typeof openid === "string" && openid.length > 0 && this.authorizedOpenids.has(openid);
  }

  /**
   * 尝试使用用户发来的文本完成一次性配对。
   * 仅在未配对且文本（去首尾空白，不区分大小写）完全等于内存配对码时生效。
   */
  tryPair(openid, content) {
    if (!this.pendingCode || typeof openid !== "string" || openid.trim().length === 0) {
      return false;
    }
    if (typeof content !== "string") {
      return false;
    }
    const candidate = content.trim().replace(/－/g, "-").toUpperCase();
    if (candidate !== this.pendingCode.toUpperCase()) {
      return false;
    }

    const normalizedOpenid = openid.trim();
    this.#savePairingFile(normalizedOpenid);
    this.authorizedOpenids.add(normalizedOpenid);
    this.pendingCode = null;
    this.mode = "paired-file";
    return true;
  }

  #loadPairingFile() {
    if (!this.pairingFile || !fs.existsSync(this.pairingFile)) {
      return null;
    }
    const raw = fs.readFileSync(this.pairingFile, "utf8");
    let parsed;
    try {
      parsed = JSON.parse(raw);
    } catch (error) {
      throw new Error(`配对文件损坏 (${this.pairingFile})，请修复或删除后重新配对: ${error.message}`);
    }
    if (!parsed || typeof parsed.userOpenid !== "string" || parsed.userOpenid.trim().length === 0) {
      throw new Error(`配对文件缺少有效 userOpenid (${this.pairingFile})，请删除后重新配对`);
    }
    return parsed.userOpenid.trim();
  }

  #savePairingFile(userOpenid) {
    const dir = path.dirname(this.pairingFile);
    fs.mkdirSync(dir, { recursive: true });
    const payload = `${JSON.stringify(
      {
        userOpenid,
        pairedAt: new Date().toISOString(),
      },
      null,
      2,
    )}\n`;
    const tempPath = `${this.pairingFile}.tmp-${process.pid}-${Date.now()}`;
    const fd = fs.openSync(tempPath, "w", 0o600);
    try {
      fs.writeSync(fd, payload, 0, "utf8");
      fs.fsyncSync(fd);
    } finally {
      fs.closeSync(fd);
    }
    fs.renameSync(tempPath, this.pairingFile);
  }
}
