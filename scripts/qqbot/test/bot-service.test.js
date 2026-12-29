import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { BotService } from "../src/bot-service.js";
import { parseConfig } from "../src/config.js";
import { GitSyncManager } from "../src/git-sync.js";
import { PairingManager } from "../src/pairing.js";
import { encodeRootIndex } from "../src/protocol.js";

const SAMPLE_PNG = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x99]);

function git(args, cwd) {
  return execFileSync("git", args, { cwd, encoding: "utf8" }).trim();
}

function createTestRepo(tmp, packName = "猫猫") {
  const bareDir = path.join(tmp, "remote.git");
  const seedDir = path.join(tmp, "seed");
  fs.mkdirSync(bareDir, { recursive: true });
  git(["init", "--bare", "-b", "main"], bareDir);
  git(["clone", bareDir, seedDir], tmp);
  git(["config", "user.name", "Seed"], seedDir);
  git(["config", "user.email", "seed@example.com"], seedDir);
  fs.mkdirSync(path.join(seedDir, packName), { recursive: true });
  fs.writeFileSync(path.join(seedDir, "index.jsonl"), encodeRootIndex([{ name: packName, collapsed: false }]));
  fs.writeFileSync(path.join(seedDir, packName, "index.jsonl"), "");
  git(["add", "-A"], seedDir);
  git(["commit", "-m", "init"], seedDir);
  git(["push", "origin", "main"], seedDir);
  return bareDir;
}

test("BotService 全流程：配对码、忽略陌生人、不支持消息、收图无感防抖推送、重复提示与置空跳过", async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "qqbot-svc-"));
  const bareDir = createTestRepo(tmp, "猫猫");

  const config = parseConfig(
    {
      QQ_BOT_APP_ID: "1",
      QQ_BOT_APP_SECRET: "secret",
      GIT_REPO_URL: bareDir,
      GIT_AUTHOR_NAME: "Bot",
      GIT_AUTHOR_EMAIL: "bot@example.com",
      GIT_LOCAL_DIR: path.join(tmp, "local"),
      PAIRING_FILE: path.join(tmp, ".qqbot-paired.json"),
      DEFAULT_PACKAGE: "猫猫",
      GIT_PUSH_DEBOUNCE_SECONDS: "60",
    },
    tmp,
  );

  const pairing = new PairingManager({
    pairingFile: config.auth.pairingFile,
    codeGenerator: () => "TEST-9999",
  });

  const replies = [];
  const downloads = new Map([
    ["https://img.example/good.png", SAMPLE_PNG],
    ["https://img.example/bad.bin", Buffer.from("not an image")],
  ]);
  const apiClient = {
    async replyC2cMessage(openid, msgId, content) {
      replies.push({ openid, msgId, content });
    },
    async downloadAttachment(url) {
      return downloads.get(url);
    },
  };

  const gitSync = new GitSyncManager(config, { logger: { info() {}, warn() {}, error() {} } });
  await gitSync.initialize();

  const service = new BotService({
    config,
    pairing,
    gitSync,
    apiClient,
    logger: { info() {}, warn() {}, error() {} },
  });

  // 1. 未配对时普通消息静默忽略
  await service.handleC2cMessage({ id: "m0", author: { user_openid: "USER_A" }, content: "你好" });
  assert.equal(replies.length, 0);

  // 2. 发送正确配对码完成绑定
  await service.handleC2cMessage({ id: "m1", author: { user_openid: "USER_A" }, content: "TEST-9999" });
  assert.equal(replies.length, 1);
  assert.match(replies[0].content, /配对成功/);

  // 3. 非授权用户一律静默忽略
  await service.handleC2cMessage({ id: "m2", author: { user_openid: "STRANGER" }, content: "hi" });
  assert.equal(replies.length, 1);

  // 4. 授权用户发送纯文本 -> 回复不支持
  await service.handleC2cMessage({ id: "m3", author: { user_openid: "USER_A" }, content: "纯文本" });
  assert.equal(replies.length, 2);
  assert.equal(replies[1].content, config.messages.unsupported);

  // 5. 授权用户发送非图片附件 -> 回复不支持
  await service.handleC2cMessage({
    id: "m4",
    author: { user_openid: "USER_A" },
    attachments: [{ url: "https://img.example/bad.bin" }],
  });
  assert.equal(replies.length, 3);
  assert.equal(replies[2].content, config.messages.unsupported);

  // 6. 授权用户发送有效图片 -> MSG_ON_ADDED 默认置空不发，防抖无感，冲刷 Push 后发默认文案
  await service.handleC2cMessage({
    id: "m5",
    author: { user_openid: "USER_A" },
    attachments: [{ url: "https://img.example/good.png" }],
  });
  // 同一 msg_id 重投应被幂等去重
  await service.handleC2cMessage({
    id: "m5",
    author: { user_openid: "USER_A" },
    attachments: [{ url: "https://img.example/good.png" }],
  });
  assert.equal(replies.length, 3);

  await gitSync.flushNow();
  assert.equal(replies.length, 4);
  assert.equal(replies[3].content, "已添加到猫猫表情包中");

  // 7. 再次发送相同图片 -> 回复重复提示，且不触发新 push
  await service.handleC2cMessage({
    id: "m6",
    author: { user_openid: "USER_A" },
    attachments: [{ url: "https://img.example/good.png" }],
  });
  assert.equal(replies.length, 5);
  assert.equal(replies[4].content, "该表情已存在于猫猫表情包中");

  // 8. 将 MSG_ON_PUSHED 置空时跳过 push 阶段回复
  config.messages.onPushed = "";
  const anotherPng = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x88]);
  downloads.set("https://img.example/good2.png", anotherPng);
  await service.handleC2cMessage({
    id: "m7",
    author: { user_openid: "USER_A" },
    attachments: [{ url: "https://img.example/good2.png" }],
  });
  await gitSync.flushNow();
  assert.equal(replies.length, 5);

  fs.rmSync(tmp, { recursive: true, force: true });
});
