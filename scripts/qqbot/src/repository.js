import fs from "node:fs";
import path from "node:path";
import {
  ProtocolError,
  decodePackIndex,
  decodeRootIndex,
  encodePackIndex,
  inspectImageContent,
  requireSafePackName,
} from "./protocol.js";

/**
 * 原子写入同目录临时文件并 fsync 后替换目标文件，防止进程异常退出导致索引半写入。
 */
export function atomicWriteFile(filePath, content) {
  const dir = path.dirname(filePath);
  const base = path.basename(filePath);
  const tempPath = path.join(dir, `.${base}.tmp-${process.pid}-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`);
  const fd = fs.openSync(tempPath, "w");
  try {
    if (Buffer.isBuffer(content)) {
      fs.writeSync(fd, content, 0, content.length, 0);
    } else {
      fs.writeSync(fd, content, 0, "utf8");
    }
    fs.fsyncSync(fd);
  } catch (error) {
    try {
      fs.closeSync(fd);
    } catch {
      // ignore close error on rollback
    }
    try {
      fs.unlinkSync(tempPath);
    } catch {
      // ignore unlink error on rollback
    }
    throw error;
  }
  fs.closeSync(fd);
  fs.renameSync(tempPath, filePath);
}

/**
 * 面向 EmoRepo 本地工作树的协议校验与表情入库操作。
 * 绝不自动新建表情包；默认包缺失或任意索引损坏直接 fast-fail。
 */
export class EmoticonRepository {
  constructor(rootDir, { now = () => Date.now() } = {}) {
    this.rootDir = path.resolve(rootDir);
    this.now = now;
  }

  /**
   * 校验仓库根索引与实际表情包目录一致，并确保目标默认表情包已存在且其 index.jsonl 合法。
   */
  validateRepository(requiredPackName) {
    if (!fs.existsSync(this.rootDir) || !fs.statSync(this.rootDir).isDirectory()) {
      throw new ProtocolError(`仓库目录不存在: ${this.rootDir}`);
    }
    requireSafePackName(requiredPackName, "DEFAULT_PACKAGE");

    const actualPackNames = this.#listPackDirectories();
    const rootIndexPath = path.join(this.rootDir, "index.jsonl");
    if (fs.existsSync(rootIndexPath)) {
      const rootRecords = decodeRootIndex(fs.readFileSync(rootIndexPath, "utf8"));
      const indexedNames = rootRecords.map((r) => r.name);
      const indexedSet = new Set(indexedNames);
      const actualSet = new Set(actualPackNames);
      if (indexedSet.size !== actualSet.size || [...actualSet].some((name) => !indexedSet.has(name))) {
        throw new ProtocolError("根目录 index.jsonl 与实际表情包目录不一致");
      }
    }

    if (!actualPackNames.includes(requiredPackName)) {
      throw new ProtocolError(`默认表情包不存在，无法启动或写入：${requiredPackName}`);
    }

    const packDir = path.join(this.rootDir, requiredPackName);
    this.#readPackRecords(packDir);
  }

  /**
   * 批量导入一组已经下载的图片字节到目标表情包（新项插入首行，保持原顺序）。
   */
  importImages(packName, buffers) {
    this.validateRepository(packName);
    const packDir = path.join(this.rootDir, packName);
    const results = [];
    // 与 Android 端 EmoticonRepository.import 一致：倒序头插以保持同条消息多图顺序
    const reversed = [...buffers].reverse();
    for (const bytes of reversed) {
      results.push(this.#importOne(packDir, bytes));
    }
    return results.reverse();
  }

  #importOne(packDir, bytes) {
    const image = inspectImageContent(bytes);
    const records = this.#readPackRecords(packDir);
    const existing = records.find((record) => record.md5 === image.md5);

    if (existing) {
      const existingFile = path.join(packDir, existing.name);
      if (!fs.existsSync(existingFile)) {
        atomicWriteFile(existingFile, image.bytes);
      } else if (!fs.readFileSync(existingFile).equals(image.bytes)) {
        throw new ProtocolError(`相同 MD5 对应不同图片字节，仓库协议损坏：${existing.name}`);
      }
      return {
        status: "duplicate",
        record: existing,
      };
    }

    const record = {
      name: image.name,
      md5: image.md5,
      ext: image.extension,
      time: this.now(),
      icon: false,
    };
    const imagePath = path.join(packDir, record.name);
    let createdImage = false;
    if (fs.existsSync(imagePath)) {
      if (!fs.readFileSync(imagePath).equals(image.bytes)) {
        throw new ProtocolError(`目标路径已存在不同内容的图片：${record.name}`);
      }
    } else {
      atomicWriteFile(imagePath, image.bytes);
      createdImage = true;
    }

    try {
      const updated = [record, ...records];
      const encoded = encodePackIndex(updated);
      const indexPath = path.join(packDir, "index.jsonl");
      atomicWriteFile(indexPath, encoded);
      // 落盘后立即反序列化回读校验
      decodePackIndex(fs.readFileSync(indexPath, "utf8"));
    } catch (error) {
      if (createdImage) {
        try {
          fs.unlinkSync(imagePath);
        } catch {
          // ignore cleanup failure
        }
      }
      throw error;
    }

    return {
      status: "added",
      record,
    };
  }

  #listPackDirectories() {
    const entries = fs.readdirSync(this.rootDir, { withFileTypes: true });
    const names = [];
    for (const entry of entries) {
      if (!entry.isDirectory()) continue;
      if (entry.name === ".git" || entry.name === "recent" || entry.name.startsWith(".")) continue;
      requireSafePackName(entry.name, "repository directory");
      names.push(entry.name);
    }
    return names.sort();
  }

  #readPackRecords(packDir) {
    const indexPath = path.join(packDir, "index.jsonl");
    if (!fs.existsSync(indexPath)) {
      return [];
    }
    return decodePackIndex(fs.readFileSync(indexPath, "utf8"));
  }
}
