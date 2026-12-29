import path from "node:path";
import { fileURLToPath } from "node:url";
import { BotService } from "./bot-service.js";
import { loadConfig, sanitizeText } from "./config.js";
import { GitSyncManager } from "./git-sync.js";
import { PairingManager } from "./pairing.js";
import { QqApiClient } from "./qq-api.js";
import { QqGatewayClient } from "./qq-gateway.js";

const scriptDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

async function main() {
  const envPath = process.env.EMOREPO_BOT_ENV
    ? path.resolve(process.env.EMOREPO_BOT_ENV)
    : path.resolve(scriptDir, ".env");

  const config = loadConfig({ envPath, baseDir: scriptDir });

  const pairing = new PairingManager({
    allowedUserOpenids: config.auth.allowedUserOpenids,
    pairingFile: config.auth.pairingFile,
  });

  const gitSync = new GitSyncManager(config, { logger: console });
  console.info(`[startup] 正在初始化并校验 Git 表情仓库（默认包：${config.defaultPackage}）...`);
  await gitSync.initialize();
  console.info(`[startup] 仓库初始化与协议校验通过（分支：${gitSync.branch}）`);

  const apiClient = new QqApiClient(config);
  const botService = new BotService({
    config,
    pairing,
    gitSync,
    apiClient,
    logger: console,
  });

  const gateway = new QqGatewayClient(apiClient, {
    onC2cMessage: (event) => botService.handleC2cMessage(event),
    logger: console,
    secrets: config.secrets,
  });

  if (pairing.mode === "pending-pairing") {
    console.info("============================================================");
    console.info(`[pairing] 尚未绑定用户，请私聊向机器人发送以下一次性配对码完成绑定：`);
    console.info(`[pairing] 配对码：${pairing.getPendingCode()}`);
    console.info(`[pairing] 配对成功后将写入：${config.auth.pairingFile}`);
    console.info("============================================================");
  } else if (pairing.mode === "env") {
    console.info(`[pairing] 已从 .env 加载 ${config.auth.allowedUserOpenids.length} 个授权 user_openid，不生成配对码`);
  } else {
    console.info(`[pairing] 已从配对文件加载绑定用户 (${config.auth.pairingFile})，不生成配对码`);
  }

  await gateway.start();

  let shuttingDown = false;
  const shutdown = async (signal) => {
    if (shuttingDown) return;
    shuttingDown = true;
    console.info(`[shutdown] 收到 ${signal}，正在停止网关并冲刷待推送变更...`);
    await gateway.stop();
    await gitSync.close();
    process.exit(0);
  };

  process.on("SIGINT", () => void shutdown("SIGINT"));
  process.on("SIGTERM", () => void shutdown("SIGTERM"));
}

main().catch((error) => {
  const message = sanitizeText(error?.message || String(error), [
    process.env.QQ_BOT_APP_SECRET,
    process.env.GIT_TOKEN,
  ]);
  console.error(`[fatal] 启动失败：${message}`);
  process.exit(1);
});
