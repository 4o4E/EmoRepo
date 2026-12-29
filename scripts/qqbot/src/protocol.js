import crypto from "node:crypto";

export class ProtocolError extends Error {
  constructor(message) {
    super(message);
    this.name = "ProtocolError";
  }
}

export const SUPPORTED_EXTENSIONS = new Set(["png", "jpg", "jpeg", "gif", "webp"]);
const MD5_PATTERN = /^[0-9a-f]{32}$/;
const ROOT_FIELDS = new Set(["name", "collapsed"]);
const PACK_FIELDS = new Set(["name", "md5", "ext", "time", "icon"]);

export function requireSafeSegment(value, field) {
  if (typeof value !== "string" || value.length === 0 || value === "." || value === "..") {
    throw new ProtocolError(`${field} must be a safe path segment`);
  }
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (value[i] === "/" || value[i] === "\\" || code <= 0x1f || (code >= 0x7f && code <= 0x9f)) {
      throw new ProtocolError(`${field} must be a safe path segment`);
    }
  }
}

export function requireSafePackName(name, field = "pack name") {
  requireSafeSegment(name, field);
  if (name === "recent" || name === ".git" || name.startsWith(".")) {
    throw new ProtocolError(`${field} is reserved: ${name}`);
  }
}

/**
 * 与 Android 端 ImageContentInspector 保持一致，仅通过文件头魔数识别受支持图片格式。
 */
export function inspectImageContent(buffer) {
  if (!Buffer.isBuffer(buffer) || buffer.length === 0) {
    throw new ProtocolError("unsupported image content");
  }
  let extension = null;
  if (
    buffer.length >= 8 &&
    buffer[0] === 0x89 &&
    buffer[1] === 0x50 &&
    buffer[2] === 0x4e &&
    buffer[3] === 0x47 &&
    buffer[4] === 0x0d &&
    buffer[5] === 0x0a &&
    buffer[6] === 0x1a &&
    buffer[7] === 0x0a
  ) {
    extension = "png";
  } else if (
    buffer.length >= 4 &&
    buffer[0] === 0x47 &&
    buffer[1] === 0x49 &&
    buffer[2] === 0x46 &&
    buffer[3] === 0x38
  ) {
    extension = "gif";
  } else if (buffer.length >= 3 && buffer[0] === 0xff && buffer[1] === 0xd8 && buffer[2] === 0xff) {
    extension = "jpg";
  } else if (
    buffer.length >= 12 &&
    buffer[0] === 0x52 &&
    buffer[1] === 0x49 &&
    buffer[2] === 0x46 &&
    buffer[3] === 0x46 &&
    buffer.subarray(8, 12).toString("ascii") === "WEBP"
  ) {
    extension = "webp";
  }

  if (!extension) {
    throw new ProtocolError("unsupported image content");
  }

  const md5 = crypto.createHash("md5").update(buffer).digest("hex");
  return {
    bytes: buffer,
    md5,
    extension,
    name: `${md5}.${extension}`,
  };
}

export function decodeRootIndex(content) {
  if (typeof content !== "string") {
    throw new ProtocolError("root index.jsonl content must be a string");
  }
  const stripped = content.startsWith("\uFEFF") ? content.slice(1) : content;
  if (content.startsWith("\uFEFF")) {
    throw new ProtocolError("root index.jsonl must not contain UTF-8 BOM");
  }
  const lines = stripped.split("\n");
  const records = [];
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i].replace(/\r$/, "");
    if (line.trim().length === 0) continue;
    records.push(decodeRootLine(line, i + 1));
  }
  validateRootDocument(records);
  return records;
}

export function encodeRootIndex(records) {
  validateRootDocument(records);
  if (records.length === 0) return "";
  return `${records
    .map((record) => {
      const obj = { name: record.name };
      if (record.collapsed) obj.collapsed = true;
      return JSON.stringify(obj);
    })
    .join("\n")}\n`;
}

export function decodePackIndex(content) {
  if (typeof content !== "string") {
    throw new ProtocolError("index.jsonl content must be a string");
  }
  if (content.startsWith("\uFEFF")) {
    throw new ProtocolError("index.jsonl must not contain UTF-8 BOM");
  }
  const lines = content.split("\n");
  const records = [];
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i].replace(/\r$/, "");
    if (line.trim().length === 0) continue;
    records.push(decodePackLine(line, i + 1));
  }
  validatePackDocument(records);
  return records;
}

export function encodePackIndex(records) {
  validatePackDocument(records);
  if (records.length === 0) return "";
  return `${records
    .map((record) => {
      const obj = {
        name: record.name,
        md5: record.md5,
        ext: record.ext,
        time: record.time,
      };
      if (record.icon) obj.icon = true;
      return JSON.stringify(obj);
    })
    .join("\n")}\n`;
}

/**
 * 与 Android 端 ProtocolConflictResolver 对齐的协议三方合并：
 * 支持根目录 index.jsonl、包内 index.jsonl 和图片文件；非协议文件或同路径不同图片字节 fast-fail。
 */
export function resolveProtocolConflict(relPath, baseBytes, localBytes, remoteBytes) {
  if (relPath === "index.jsonl") {
    return resolveRootIndexConflict(relPath, baseBytes, localBytes, remoteBytes);
  }
  if (relPath.endsWith("/index.jsonl") && relPath.split("/").length === 2) {
    return resolvePackIndexConflict(relPath, baseBytes, localBytes, remoteBytes);
  }
  const ext = relPath.includes(".") ? relPath.slice(relPath.lastIndexOf(".") + 1).toLowerCase() : "";
  if (SUPPORTED_EXTENSIONS.has(ext)) {
    return resolveImageConflict(relPath, baseBytes, localBytes, remoteBytes);
  }
  throw new ProtocolError(`无法自动解决非协议文件冲突: ${relPath}`);
}

function decodeRootLine(line, lineNumber) {
  let obj;
  try {
    obj = JSON.parse(line);
  } catch (error) {
    throw new ProtocolError(`root index.jsonl line ${lineNumber} is not valid JSON: ${error.message}`);
  }
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
    throw new ProtocolError(`root index.jsonl line ${lineNumber} must be a JSON object`);
  }
  const unknown = Object.keys(obj).filter((k) => !ROOT_FIELDS.has(k));
  if (unknown.length > 0) {
    throw new ProtocolError(`root index.jsonl line ${lineNumber} has unknown fields: ${unknown.sort().join(", ")}`);
  }
  if (typeof obj.name !== "string") {
    throw new ProtocolError(`root index.jsonl line ${lineNumber} name must be a string`);
  }
  let collapsed = false;
  if (obj.collapsed !== undefined) {
    if (obj.collapsed !== true) {
      throw new ProtocolError(`root index.jsonl line ${lineNumber} collapsed must be true or omitted`);
    }
    collapsed = true;
  }
  const record = { name: obj.name, collapsed };
  validateRootRecord(record, `root index.jsonl line ${lineNumber}`);
  return record;
}

function validateRootDocument(records) {
  const seen = new Set();
  records.forEach((record, index) => {
    validateRootRecord(record, `record ${index + 1}`);
    if (seen.has(record.name)) {
      throw new ProtocolError(`root index.jsonl contains duplicate pack name: ${record.name}`);
    }
    seen.add(record.name);
  });
}

function validateRootRecord(record, location) {
  requireSafePackName(record.name, `${location} name`);
}

function decodePackLine(line, lineNumber) {
  let obj;
  try {
    obj = JSON.parse(line);
  } catch (error) {
    throw new ProtocolError(`index.jsonl line ${lineNumber} is not valid JSON: ${error.message}`);
  }
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
    throw new ProtocolError(`index.jsonl line ${lineNumber} must be a JSON object`);
  }
  const unknown = Object.keys(obj).filter((k) => !PACK_FIELDS.has(k));
  if (unknown.length > 0) {
    throw new ProtocolError(`index.jsonl line ${lineNumber} has unknown fields: ${unknown.sort().join(", ")}`);
  }
  if (typeof obj.name !== "string") {
    throw new ProtocolError(`index.jsonl line ${lineNumber} name must be a string`);
  }
  if (typeof obj.md5 !== "string") {
    throw new ProtocolError(`index.jsonl line ${lineNumber} md5 must be a string`);
  }
  if (typeof obj.ext !== "string") {
    throw new ProtocolError(`index.jsonl line ${lineNumber} ext must be a string`);
  }
  if (typeof obj.time !== "number" || !Number.isInteger(obj.time) || !Number.isSafeInteger(obj.time)) {
    throw new ProtocolError(`index.jsonl line ${lineNumber} time must be an integer`);
  }
  let icon = false;
  if (obj.icon !== undefined) {
    if (obj.icon !== true) {
      throw new ProtocolError(`index.jsonl line ${lineNumber} icon must be true or omitted`);
    }
    icon = true;
  }
  const record = {
    name: obj.name,
    md5: obj.md5,
    ext: obj.ext,
    time: obj.time,
    icon,
  };
  validatePackRecord(record, `index.jsonl line ${lineNumber}`);
  return record;
}

function validatePackDocument(records) {
  const seenMd5 = new Set();
  let iconCount = 0;
  records.forEach((record, index) => {
    validatePackRecord(record, `record ${index + 1}`);
    if (seenMd5.has(record.md5)) {
      throw new ProtocolError(`index.jsonl contains duplicate md5: ${record.md5}`);
    }
    seenMd5.add(record.md5);
    if (record.icon) iconCount += 1;
  });
  if (iconCount > 1) {
    throw new ProtocolError("index.jsonl contains more than one explicit icon");
  }
}

function validatePackRecord(record, location) {
  requireSafeSegment(record.name, `${location} name`);
  if (!MD5_PATTERN.test(record.md5)) {
    throw new ProtocolError(`${location} md5 must contain 32 lowercase hexadecimal characters`);
  }
  if (!SUPPORTED_EXTENSIONS.has(record.ext)) {
    throw new ProtocolError(`${location} ext is not supported: ${record.ext}`);
  }
  if (!record.name.toLowerCase().endsWith(`.${record.ext}`)) {
    throw new ProtocolError(`${location} name extension does not match ext`);
  }
  if (record.time < 0) {
    throw new ProtocolError(`${location} time must not be negative`);
  }
}

function resolveRootIndexConflict(relPath, baseBytes, localBytes, remoteBytes) {
  const baseRecords = baseBytes ? decodeRootIndex(baseBytes.toString("utf8")) : [];
  const localRecords = localBytes ? decodeRootIndex(localBytes.toString("utf8")) : [];
  const remoteRecords = remoteBytes ? decodeRootIndex(remoteBytes.toString("utf8")) : [];
  const baseMap = new Map(baseRecords.map((r) => [r.name, r]));
  const localMap = new Map(localRecords.map((r) => [r.name, r]));
  const remoteMap = new Map(remoteRecords.map((r) => [r.name, r]));
  const warnings = [];
  const allKeys = new Set([...baseMap.keys(), ...localMap.keys(), ...remoteMap.keys()]);
  const mergedByName = new Map();

  for (const name of allKeys) {
    const merged = mergeRootRecord(
      baseMap.get(name) ?? null,
      localMap.get(name) ?? null,
      remoteMap.get(name) ?? null,
      () => warnings.push(`${relPath}: ${name} 删除与修改冲突，保留仍存在记录并等待目录校验`),
    );
    if (merged) mergedByName.set(name, merged);
  }

  const ordered = mergeSequence(localRecords, remoteRecords, mergedByName, (r) => r.name);
  return {
    content: Buffer.from(encodeRootIndex(ordered), "utf8"),
    warnings,
  };
}

function resolvePackIndexConflict(relPath, baseBytes, localBytes, remoteBytes) {
  const baseRecords = baseBytes ? decodePackIndex(baseBytes.toString("utf8")) : [];
  const localRecords = localBytes ? decodePackIndex(localBytes.toString("utf8")) : [];
  const remoteRecords = remoteBytes ? decodePackIndex(remoteBytes.toString("utf8")) : [];
  const baseMap = new Map(baseRecords.map((r) => [r.md5, r]));
  const localMap = new Map(localRecords.map((r) => [r.md5, r]));
  const remoteMap = new Map(remoteRecords.map((r) => [r.md5, r]));
  const warnings = [];
  const allKeys = new Set([...baseMap.keys(), ...localMap.keys(), ...remoteMap.keys()]);
  const mergedByMd5 = new Map();

  for (const md5 of allKeys) {
    const merged = mergePackRecord(
      baseMap.get(md5) ?? null,
      localMap.get(md5) ?? null,
      remoteMap.get(md5) ?? null,
      () => warnings.push(`${relPath}: ${md5} 删除与修改冲突，保留修改`),
    );
    if (merged) mergedByMd5.set(md5, merged);
  }

  const ordered = mergeSequence(localRecords, remoteRecords, mergedByMd5, (r) => r.md5);
  const localIconChanges = ordered.filter(
    (record) => record.icon && localMap.get(record.md5)?.icon === true && baseMap.get(record.md5)?.icon !== true,
  );
  const chosenIcon = (localIconChanges.length > 0 ? localIconChanges : ordered.filter((r) => r.icon))[0]?.md5 ?? null;
  const normalized = ordered.map((record) => ({
    ...record,
    icon: record.md5 === chosenIcon,
  }));

  return {
    content: Buffer.from(encodePackIndex(normalized), "utf8"),
    warnings,
  };
}

function mergeRootRecord(base, local, remote, onDeleteModify) {
  if (!local && !remote) return null;
  if (!local) {
    if (sameRootRecord(remote, base)) return null;
    if (base) onDeleteModify();
    return remote;
  }
  if (!remote) {
    if (sameRootRecord(local, base)) return null;
    if (base) onDeleteModify();
    return local;
  }
  if (sameRootRecord(local, remote)) return local;
  if (sameRootRecord(local, base)) return remote;
  if (sameRootRecord(remote, base)) return local;
  return local;
}

function mergePackRecord(base, local, remote, onDeleteModify) {
  if (!local && !remote) return null;
  if (!local) {
    if (samePackRecord(remote, base)) return null;
    if (base) onDeleteModify();
    return remote;
  }
  if (!remote) {
    if (samePackRecord(local, base)) return null;
    if (base) onDeleteModify();
    return local;
  }
  if (samePackRecord(local, remote)) return local;
  if (samePackRecord(local, base)) return remote;
  if (samePackRecord(remote, base)) return local;

  return {
    name: chooseField(base?.name, local.name, remote.name),
    md5: local.md5,
    ext: chooseField(base?.ext, local.ext, remote.ext),
    time: Math.max(local.time, remote.time),
    icon: chooseField(base?.icon, local.icon, remote.icon),
  };
}

/**
 * 本地行序为基线，远端独立新增项按远端相邻锚点插入（与 Android 端一致）。
 */
function mergeSequence(local, remote, mergedByKey, keyOf) {
  const result = [];
  const seen = new Set();
  for (const item of local) {
    const key = keyOf(item);
    if (mergedByKey.has(key) && !seen.has(key)) {
      result.push(key);
      seen.add(key);
    }
  }
  const remoteKeys = [];
  const seenRemote = new Set();
  for (const item of remote) {
    const key = keyOf(item);
    if (mergedByKey.has(key) && !seenRemote.has(key)) {
      remoteKeys.push(key);
      seenRemote.add(key);
    }
  }
  for (let i = 0; i < remoteKeys.length; i += 1) {
    const key = remoteKeys[i];
    if (seen.has(key)) continue;
    let previous = null;
    for (let j = i - 1; j >= 0; j -= 1) {
      if (seen.has(remoteKeys[j])) {
        previous = remoteKeys[j];
        break;
      }
    }
    let next = null;
    for (let j = i + 1; j < remoteKeys.length; j += 1) {
      if (seen.has(remoteKeys[j])) {
        next = remoteKeys[j];
        break;
      }
    }
    if (previous !== null) {
      result.splice(result.indexOf(previous) + 1, 0, key);
    } else if (next !== null) {
      result.splice(result.indexOf(next), 0, key);
    } else {
      result.push(key);
    }
    seen.add(key);
  }
  for (const key of mergedByKey.keys()) {
    if (!seen.has(key)) {
      result.push(key);
      seen.add(key);
    }
  }
  return result.map((key) => mergedByKey.get(key));
}

function resolveImageConflict(relPath, base, local, remote) {
  if (buffersEqual(local, remote)) return { content: local, warnings: [] };
  if (buffersEqual(local, base)) return { content: remote, warnings: [] };
  if (buffersEqual(remote, base)) return { content: local, warnings: [] };
  if (!local && remote) return { content: remote, warnings: [] };
  if (!remote && local) return { content: local, warnings: [] };
  throw new ProtocolError(`同一路径图片字节不同，无法自动解决: ${relPath}`);
}

function chooseField(baseValue, localValue, remoteValue) {
  if (localValue === remoteValue) return localValue;
  if (localValue === baseValue) return remoteValue;
  return localValue;
}

function sameRootRecord(a, b) {
  if (!a || !b) return a === b;
  return a.name === b.name && a.collapsed === b.collapsed;
}

function samePackRecord(a, b) {
  if (!a || !b) return a === b;
  return a.name === b.name && a.md5 === b.md5 && a.ext === b.ext && a.time === b.time && a.icon === b.icon;
}

function buffersEqual(a, b) {
  if (a === null || a === undefined) return b === null || b === undefined;
  if (b === null || b === undefined) return false;
  return a.equals(b);
}
