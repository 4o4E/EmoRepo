import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { ConfigError, parseConfig, renderTemplate, sanitizeText } from "../src/config.js";
import { PairingManager } from "../src/pairing.js";

function baseEnv(overrides = {}) {
  return {
    QQ_BOT_APP_ID: "123456789",
    QQ_BOT_APP_SECRET: "super-secret-value",
    GIT_REPO_URL: "https://example.com/user/emorepo.git",
    GIT_TOKEN: "ghp_secret_token_123",
    GIT_AUTHOR_NAME: "EmoBot",
    GIT_AUTHOR_EMAIL: "bot@example.com",
    DEFAULT_PACKAGE: "inbox",
    ...overrides,
  };
}

test("parseConfig 在缺少必填配置时 fast-fail", () => {
  assert.throws(
    () => parseConfig(baseEnv({ QQ_BOT_APP_SECRET: "", DEFAULT_PACKAGE: "" })),
    (err) => err instanceof ConfigError && err.message.includes("QQ_BOT_APP_SECRET") && err.message.includes("DEFAULT_PACKAGE"),
  );
});

test("parseConfig 校验非法 DEFAULT_PACKAGE、防抖值与含凭据的仓库 URL", () => {
  assert.throws(() => parseConfig(baseEnv({ DEFAULT_PACKAGE: "recent" })), ConfigError);
  assert.throws(() => parseConfig(baseEnv({ DEFAULT_PACKAGE: "../escape" })), ConfigError);
  assert.throws(() => parseConfig(baseEnv({ GIT_PUSH_DEBOUNCE_SECONDS: "-1" })), ConfigError);
  assert.throws(() => parseConfig(baseEnv({ GIT_REPO_URL: "https://u:p@example.com/repo.git" })), ConfigError);
});

test("parseConfig 严格区分未配置默认值与显式置空跳过", () => {
  const defaults = parseConfig(baseEnv());
  assert.equal(defaults.messages.onAdded, "");
  assert.equal(defaults.messages.onPushed, "已添加到<package>表情包中");
  assert.equal(defaults.git.commitMessage, "更新表情");
  assert.equal(defaults.git.debounceSeconds, 5);

  const cleared = parseConfig(
    baseEnv({
      MSG_ON_ADDED: "收到<count>张",
      MSG_ON_PUSHED: "",
      MSG_ON_DUPLICATE: "   ",
      GIT_COMMIT_MESSAGE: "chore: 添加<count>张到<package>",
    }),
  );
  assert.equal(cleared.messages.onAdded, "收到<count>张");
  assert.equal(cleared.messages.onPushed, "");
  assert.equal(cleared.messages.onDuplicate, "");
  assert.equal(cleared.git.commitMessage, "chore: 添加<count>张到<package>");
});

test("renderTemplate 与 sanitizeText 正确替换占位符并脱敏凭据", () => {
  assert.equal(
    renderTemplate("已添加到<package>表情包中（<count>张，<commit>）", {
      package: "猫猫",
      count: 2,
      commit: "abc1234",
    }),
    "已添加到猫猫表情包中（2张，abc1234）",
  );
  assert.equal(renderTemplate("", { package: "猫猫" }), "");
  assert.equal(
    sanitizeText("err with super-secret-value and https://a:b@example.com/x", ["super-secret-value"]),
    "err with *** and https://***:***@example.com/x",
  );
});

test("PairingManager 未配对时每次启动生成不同内存配对码，绑定后持久化且不再生成", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "qqbot-pair-"));
  const pairingFile = path.join(dir, ".qqbot-paired.json");

  const firstRun = new PairingManager({ pairingFile });
  assert.equal(firstRun.mode, "pending-pairing");
  assert.equal(firstRun.isPaired(), false);
  const code1 = firstRun.getPendingCode();
  assert.ok(code1 && code1.length >= 8);
  assert.equal(fs.existsSync(pairingFile), false);

  const secondRun = new PairingManager({ pairingFile });
  const code2 = secondRun.getPendingCode();
  assert.notEqual(code1, code2);

  // 错误配对码被拒绝
  assert.equal(secondRun.tryPair("OPENID_1", "WRONG-CODE"), false);
  assert.equal(secondRun.isPaired(), false);

  // 正确配对码（含空格、小写、全角连字符）完成绑定并持久化，同时销毁内存码
  assert.equal(secondRun.tryPair("OPENID_1", `  ${code2.toLowerCase().replace("-", "－")}  `), true);
  assert.equal(secondRun.isPaired(), true);
  assert.equal(secondRun.getPendingCode(), null);
  assert.equal(secondRun.isAuthorized("OPENID_1"), true);
  assert.equal(secondRun.isAuthorized("OPENID_2"), false);
  assert.equal(fs.existsSync(pairingFile), true);

  // 再次启动直接加载配对文件，不生成配对码
  const thirdRun = new PairingManager({ pairingFile });
  assert.equal(thirdRun.mode, "paired-file");
  assert.equal(thirdRun.getPendingCode(), null);
  assert.equal(thirdRun.isAuthorized("OPENID_1"), true);

  // 显式白名单优先且不生成配对码
  const envRun = new PairingManager({ allowedUserOpenids: ["ENV_OPENID"], pairingFile: path.join(dir, "unused.json") });
  assert.equal(envRun.mode, "env");
  assert.equal(envRun.getPendingCode(), null);
  assert.equal(envRun.isAuthorized("ENV_OPENID"), true);

  fs.rmSync(dir, { recursive: true, force: true });
});
