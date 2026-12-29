import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { parseConfig } from "../src/config.js";
import { GitSyncManager } from "../src/git-sync.js";
import { decodePackIndex, encodeRootIndex } from "../src/protocol.js";
import { EmoticonRepository } from "../src/repository.js";

const PNG_1 = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x11]);
const PNG_2 = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x22]);
const GIF_3 = Buffer.from("GIF89a\x02\x00\x02\x00\x00\x00\x00;", "binary");

function git(args, cwd) {
  return execFileSync("git", args, { cwd, encoding: "utf8" }).trim();
}

function setupBareRepoWithPack(rootTmp, packName = "inbox") {
  const bareDir = path.join(rootTmp, "remote.git");
  const seedDir = path.join(rootTmp, "seed");
  fs.mkdirSync(bareDir, { recursive: true });
  git(["init", "--bare", "-b", "main"], bareDir);
  git(["clone", bareDir, seedDir], rootTmp);
  git(["config", "user.name", "Seed"], seedDir);
  git(["config", "user.email", "seed@example.com"], seedDir);

  fs.mkdirSync(path.join(seedDir, packName), { recursive: true });
  fs.writeFileSync(path.join(seedDir, "index.jsonl"), encodeRootIndex([{ name: packName, collapsed: false }]));
  fs.writeFileSync(path.join(seedDir, packName, "index.jsonl"), "");
  git(["add", "-A"], seedDir);
  git(["commit", "-m", "init"], seedDir);
  git(["push", "origin", "main"], seedDir);
  return { bareDir, seedDir };
}

test("GitSyncManager 在默认包缺失时启动 fast-fail，不自动建包", async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "qqbot-git-missing-"));
  const { bareDir } = setupBareRepoWithPack(tmp, "existing");
  const config = parseConfig(
    {
      QQ_BOT_APP_ID: "1",
      QQ_BOT_APP_SECRET: "s",
      GIT_REPO_URL: bareDir,
      GIT_AUTHOR_NAME: "Bot",
      GIT_AUTHOR_EMAIL: "bot@example.com",
      GIT_LOCAL_DIR: path.join(tmp, "bot-repo"),
      DEFAULT_PACKAGE: "nonexistent",
      GIT_PUSH_DEBOUNCE_SECONDS: "0",
    },
    tmp,
  );
  const manager = new GitSyncManager(config, { logger: { info() {}, warn() {}, error() {} } });
  await assert.rejects(() => manager.initialize(), /默认表情包不存在/);
  fs.rmSync(tmp, { recursive: true, force: true });
});

test("GitSyncManager 合并防抖推送并自动解决中文表情包同文件并发 index.jsonl 冲突", async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "qqbot-git-sync-"));
  const { bareDir, seedDir } = setupBareRepoWithPack(tmp, "收件箱");
  const botLocalDir = path.join(tmp, "bot-repo");

  const config = parseConfig(
    {
      QQ_BOT_APP_ID: "1",
      QQ_BOT_APP_SECRET: "s",
      GIT_REPO_URL: bareDir,
      GIT_AUTHOR_NAME: "EmoBot",
      GIT_AUTHOR_EMAIL: "bot@example.com",
      GIT_LOCAL_DIR: botLocalDir,
      DEFAULT_PACKAGE: "收件箱",
      GIT_PUSH_DEBOUNCE_SECONDS: "60",
    },
    tmp,
  );

  const pushedBatches = [];
  const manager = new GitSyncManager(config, {
    logger: { info() {}, warn() {}, error() {} },
    onPushSuccess: async (batch) => {
      pushedBatches.push(batch);
    },
  });
  await manager.initialize();

  // 1. 连续写入两张表情，防抖合并为一次提交
  const res1 = manager.repository.importImages("收件箱", [PNG_1]);
  manager.schedulePush({
    packageName: "收件箱",
    filenames: [res1[0].record.name],
    replyTarget: { openid: "U1", msgId: "M1" },
  });
  const res2 = manager.repository.importImages("收件箱", [PNG_2]);
  manager.schedulePush({
    packageName: "收件箱",
    filenames: [res2[0].record.name],
    replyTarget: { openid: "U1", msgId: "M2" },
  });

  // 2. 在 Bot push 之前，另一端（seedDir）先往同一个包插入 GIF_3 并 push 到远端制造同文件并发冲突
  const otherRepo = new EmoticonRepository(seedDir);
  const remoteRes = otherRepo.importImages("收件箱", [GIF_3]);
  git(["add", "-A"], seedDir);
  git(["commit", "-m", "remote add gif"], seedDir);
  git(["push", "origin", "main"], seedDir);

  // 3. 冲刷 Bot 防抖批次：应自动 rebase + 三方协议合并 index.jsonl 并推送成功
  await manager.flushNow();

  assert.equal(pushedBatches.length, 1);
  assert.equal(pushedBatches[0].count, 2);
  assert.equal(pushedBatches[0].replyTarget.msgId, "M2");

  // 4. 从远端重新拉取验证三张表情全部保留且 commit message 为默认“更新表情”
  git(["pull", "--rebase", "origin", "main"], seedDir);
  const finalRecords = decodePackIndex(fs.readFileSync(path.join(seedDir, "收件箱", "index.jsonl"), "utf8"));
  assert.equal(finalRecords.length, 3);
  const md5s = new Set(finalRecords.map((r) => r.md5));
  assert.equal(md5s.has(res1[0].record.md5), true);
  assert.equal(md5s.has(res2[0].record.md5), true);
  assert.equal(md5s.has(remoteRes[0].record.md5), true);
  assert.equal(git(["log", "-1", "--pretty=%s"], seedDir), "更新表情");

  fs.rmSync(tmp, { recursive: true, force: true });
});
