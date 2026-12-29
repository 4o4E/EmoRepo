import path from "node:path";
import dotenv from "dotenv";
import { requireSafePackName } from "./protocol.js";

export class ConfigError extends Error {
  constructor(message) {
    super(message);
    this.name = "ConfigError";
  }
}

export const DEFAULT_MESSAGES = Object.freeze({
  onAdded: "",
  onPushed: "已添加到<package>表情包中",
  onDuplicate: "该表情已存在于<package>表情包中",
  unsupported: "暂不支持该消息或图片类型",
  onError: "添加失败：<error>",
  pairingSuccess: "配对成功，现在可以向我发送或转发表情了",
});

/**
 * 加载指定路径的 .env 文件并按严格 fast-fail 规则校验全部配置。
 * 必填配置缺失或格式非法时立即抛出 ConfigError；推送文案区分「未提供（用默认值）」与「显式置空（跳过发送）」。
 */
export function loadConfig({ envPath, baseDir, envOverride } = {}) {
  const resolvedBaseDir = baseDir ? path.resolve(baseDir) : process.cwd();
  const rawEnv = envOverride ? { ...envOverride } : { ...process.env };

  if (!envOverride) {
    const targetEnvPath = envPath
      ? path.resolve(envPath)
      : path.resolve(resolvedBaseDir, ".env");
    const parsed = dotenv.config({ path: targetEnvPath, override: false });
    if (parsed.error && parsed.error.code !== "ENOENT") {
      throw new ConfigError(`读取配置文件失败 (${targetEnvPath}): ${parsed.error.message}`);
    }
    if (parsed.parsed) {
      for (const [key, value] of Object.entries(parsed.parsed)) {
        if (rawEnv[key] === undefined) {
          rawEnv[key] = value;
        }
      }
    }
  }

  return parseConfig(rawEnv, resolvedBaseDir);
}

export function parseConfig(rawEnv, baseDir = process.cwd()) {
  const missing = [];
  const requireNonEmpty = (key) => {
    const value = rawEnv[key];
    if (typeof value !== "string" || value.trim().length === 0) {
      missing.push(key);
      return "";
    }
    return value.trim();
  };

  const qqBotAppId = requireNonEmpty("QQ_BOT_APP_ID");
  const qqBotAppSecret = requireNonEmpty("QQ_BOT_APP_SECRET");
  const gitRepoUrl = requireNonEmpty("GIT_REPO_URL");
  const gitAuthorName = requireNonEmpty("GIT_AUTHOR_NAME");
  const gitAuthorEmail = requireNonEmpty("GIT_AUTHOR_EMAIL");
  const defaultPackage = requireNonEmpty("DEFAULT_PACKAGE");

  if (missing.length > 0) {
    throw new ConfigError(`缺少必填配置项，无法启动：${missing.join(", ")}`);
  }

  try {
    requireSafePackName(defaultPackage, "DEFAULT_PACKAGE");
  } catch (error) {
    throw new ConfigError(`DEFAULT_PACKAGE 配置非法：${error.message}`);
  }

  validateRepoUrl(gitRepoUrl);

  const qqApiBaseUrl = normalizeBaseUrl(rawEnv.QQ_API_BASE_URL, "https://api.sgroup.qq.com", "QQ_API_BASE_URL");
  const qqTokenUrl = normalizeBaseUrl(
    rawEnv.QQ_TOKEN_URL,
    "https://bots.qq.com/app/getAppAccessToken",
    "QQ_TOKEN_URL",
  );

  const allowedUserOpenids = parseCsvList(rawEnv.ALLOWED_USER_OPENIDS);
  const pairingFileRaw = optionalString(rawEnv.PAIRING_FILE, ".qqbot-paired.json");
  if (!pairingFileRaw) {
    throw new ConfigError("PAIRING_FILE 不能为空");
  }
  const pairingFile = path.resolve(baseDir, pairingFileRaw);

  const gitLocalDirRaw = optionalString(rawEnv.GIT_LOCAL_DIR, "./repo");
  if (!gitLocalDirRaw) {
    throw new ConfigError("GIT_LOCAL_DIR 不能为空");
  }
  const gitLocalDir = path.resolve(baseDir, gitLocalDirRaw);

  const gitToken = typeof rawEnv.GIT_TOKEN === "string" ? rawEnv.GIT_TOKEN.trim() : "";
  const gitUsername = optionalString(rawEnv.GIT_USERNAME, "x-access-token");
  const gitBranch = typeof rawEnv.GIT_BRANCH === "string" ? rawEnv.GIT_BRANCH.trim() : "";

  const gitCommitMessage = rawEnv.GIT_COMMIT_MESSAGE === undefined
    ? "更新表情"
    : rawEnv.GIT_COMMIT_MESSAGE.trim();
  if (!gitCommitMessage) {
    throw new ConfigError("GIT_COMMIT_MESSAGE 不能为空");
  }

  const debounceRaw = rawEnv.GIT_PUSH_DEBOUNCE_SECONDS === undefined || rawEnv.GIT_PUSH_DEBOUNCE_SECONDS.trim() === ""
    ? "5"
    : rawEnv.GIT_PUSH_DEBOUNCE_SECONDS.trim();
  if (!/^(?:0|[1-9][0-9]*)$/.test(debounceRaw)) {
    throw new ConfigError("GIT_PUSH_DEBOUNCE_SECONDS 必须为非负整数");
  }
  const gitPushDebounceSeconds = Number.parseInt(debounceRaw, 10);

  const messages = {
    onAdded: resolveOptionalMessage(rawEnv.MSG_ON_ADDED, DEFAULT_MESSAGES.onAdded),
    onPushed: resolveOptionalMessage(rawEnv.MSG_ON_PUSHED, DEFAULT_MESSAGES.onPushed),
    onDuplicate: resolveOptionalMessage(rawEnv.MSG_ON_DUPLICATE, DEFAULT_MESSAGES.onDuplicate),
    unsupported: resolveOptionalMessage(rawEnv.MSG_UNSUPPORTED, DEFAULT_MESSAGES.unsupported),
    onError: resolveOptionalMessage(rawEnv.MSG_ON_ERROR, DEFAULT_MESSAGES.onError),
    pairingSuccess: resolveOptionalMessage(rawEnv.MSG_PAIRING_SUCCESS, DEFAULT_MESSAGES.pairingSuccess),
  };

  return {
    qq: {
      appId: qqBotAppId,
      appSecret: qqBotAppSecret,
      apiBaseUrl: qqApiBaseUrl,
      tokenUrl: qqTokenUrl,
    },
    auth: {
      allowedUserOpenids,
      pairingFile,
    },
    git: {
      repoUrl: gitRepoUrl,
      token: gitToken,
      username: gitUsername,
      branch: gitBranch,
      authorName: gitAuthorName,
      authorEmail: gitAuthorEmail,
      localDir: gitLocalDir,
      commitMessage: gitCommitMessage,
      debounceSeconds: gitPushDebounceSeconds,
    },
    defaultPackage,
    messages,
    secrets: [qqBotAppSecret, gitToken].filter(Boolean),
  };
}

/**
 * 渲染文案占位符；模板为空字符串时返回空字符串，调用方据此跳过发送。
 */
export function renderTemplate(template, vars = {}) {
  if (typeof template !== "string" || template.length === 0) {
    return "";
  }
  return template.replace(/<(package|count|duplicate_count|filename|commit|error)>/g, (_, key) => {
    const value = vars[key];
    return value === undefined || value === null ? "" : String(value);
  });
}

export function sanitizeText(text, secrets = []) {
  let result = String(text ?? "");
  for (const secret of secrets) {
    if (secret && secret.length > 0) {
      result = result.split(secret).join("***");
    }
  }
  // 脱敏意外出现在 URL 中的内嵌凭据
  result = result.replace(/(https?:\/\/)([^/\s:@]+):([^/\s@]+)@/gi, "$1***:***@");
  return result;
}

function resolveOptionalMessage(rawValue, defaultValue) {
  if (rawValue === undefined) {
    return defaultValue;
  }
  // 显式置空（如 MSG_ON_PUSHED=）保留空字符串，表示跳过该阶段发送
  return rawValue.trim();
}

function optionalString(rawValue, defaultValue) {
  if (rawValue === undefined) {
    return defaultValue;
  }
  return rawValue.trim();
}

function parseCsvList(rawValue) {
  if (typeof rawValue !== "string" || rawValue.trim().length === 0) {
    return [];
  }
  return Array.from(
    new Set(
      rawValue
        .split(",")
        .map((item) => item.trim())
        .filter(Boolean),
    ),
  );
}

function normalizeBaseUrl(rawValue, defaultValue, fieldName) {
  const value = rawValue === undefined || rawValue.trim() === "" ? defaultValue : rawValue.trim();
  let parsed;
  try {
    parsed = new URL(value);
  } catch {
    throw new ConfigError(`${fieldName} 不是合法的 URL: ${value}`);
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    throw new ConfigError(`${fieldName} 必须使用 http 或 https 协议`);
  }
  return value.replace(/\/+$/, "");
}

function validateRepoUrl(repoUrl) {
  if (repoUrl.startsWith("/") || repoUrl.startsWith("./") || repoUrl.startsWith("../")) {
    return;
  }
  let parsed;
  try {
    parsed = new URL(repoUrl);
  } catch {
    throw new ConfigError("GIT_REPO_URL 不是合法的仓库地址");
  }
  if (parsed.protocol === "file:") {
    return;
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    throw new ConfigError("GIT_REPO_URL 仅支持 HTTPS 地址（测试环境支持本地路径或 file:// / http://）");
  }
  if (parsed.username || parsed.password || parsed.search) {
    throw new ConfigError("GIT_REPO_URL 不允许内嵌用户名、密码或查询参数，请通过 GIT_TOKEN 配置凭据");
  }
}
