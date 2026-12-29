# EmoRepo QQ 官方机器人表情收录脚本

本脚本面向 **Android 无障碍模式**（无法通过 QQ LSPosed 菜单直接收藏表情）的使用场景，基于 Node.js 对接腾讯 QQ 开放平台官方机器人（WebSocket 通道，无需公网 IP 或域名）。

在 QQ 私聊中把表情（静图 / GIF / WebP）直接发送或单条转发给你的 QQ 官方机器人，脚本会自动下载、按文件头识别真实格式、按 [EmoRepo 数据协议](../../docs/protocol.md) 写入目标表情包，并在无感防抖后自动提交并推送到你的 Git 表情仓库。

## 功能特点

- **仅私聊启用**：只处理单聊事件 `C2C_MESSAGE_CREATE`，自动忽略群聊和频道消息。
- **一次性内存配对码**：无需手动抓包查 `user_openid`，首次启动自动在终端生成一次性配对码，私聊发给机器人即完成绑定。
- **严格启动校验（fast-fail）**：必填配置缺失、仓库协议损坏或 `DEFAULT_PACKAGE` 不存在时启动直接报错退出，绝不静默建包或破坏仓库。
- **无感尾沿防抖 + 协议级自动解冲突**：连续发送多张表情自动合并为一次 `git commit + push`；若手机 App 同时修改了同一个 `index.jsonl`，脚本自动按 EmoRepo 三方协议规则合并，不产生人工文本冲突。
- **全文案可配置与可置空**：收到添加、Git Push 完成、重复、不支持、失败、配对成功及 Git Commit 文案全部在 `.env` 中配置，支持占位符，任意阶段文案置空即跳过发送。

## 准备条件

1. **运行环境**：一台安装了 **Node.js 20+** 与 **`git`** 的设备（本地电脑、NAS、树莓派或 VPS 均可，无需公网域名）。
2. **QQ 官方机器人**（在 [QQ 开放平台](https://q.qq.com/) 准备）：
   - 创建一个 QQ 机器人，记录后台「开发管理」中的 **`AppID`** 和 **`AppSecret`**；
   - 在「开发设置」中配置 **IP 白名单**（填入运行本脚本机器的公网出口 IP，否则 QQ 开放平台会拒绝请求）；
   - 开启**单聊消息**能力，事件接入方式选择 **WebSocket**；
   - 使用你自己的 QQ 扫码/搜索将机器人添加到好友列表（个人测试/沙箱机器人直接在后台扫测试二维码添加自己为好友即可私聊）。
3. **EmoRepo Git 表情仓库**：
   - 已有可写权限的 HTTPS 仓库地址与 Token（与 EmoRepo App 使用同一仓库）；
   - **目标表情包必须已存在**：请先在 EmoRepo App 中建好你打算用来收图的默认表情包（例如 `收件箱`）并同步到远端，否则脚本启动时会按严格校验直接报错退出。

## 快速开始

### 1. 安装依赖

```bash
cd scripts/qqbot
npm install
```

### 2. 配置 `.env`

复制配置模板并按每行中文注释填写：

```bash
cp .env.example .env
```

必填项一览（缺失任意一项将直接启动失败）：

| 配置项 | 说明 |
|---|---|
| `QQ_BOT_APP_ID` | QQ 开放平台机器人的 AppID |
| `QQ_BOT_APP_SECRET` | QQ 开放平台机器人的 AppSecret |
| `GIT_REPO_URL` | EmoRepo 表情仓库的 HTTPS 地址 |
| `GIT_TOKEN` | 仓库读写访问令牌（私有或可写仓库必填） |
| `GIT_AUTHOR_NAME` | Git 提交作者名 |
| `GIT_AUTHOR_EMAIL` | Git 提交作者邮箱 |
| `DEFAULT_PACKAGE` | 目标表情包目录名（必须已存在于仓库中） |

> 默认读取当前目录下的 `.env`，如需从其他路径加载，可在启动时通过环境变量 `EMOREPO_BOT_ENV=/path/to/your.env` 指定。

### 3. 启动脚本并完成首次配对

```bash
npm start
```

首次启动且未在 `.env` 指定 `ALLOWED_USER_OPENIDS` 时，终端会打印一次性配对码，在 QQ 私聊中把该配对码发给机器人即可完成绑定（详细机制见下一节）。

### 4. 日常使用方式

1. 在手机 QQ 聊天中遇到想收藏的静图或动图表情，长按选择 **转发** 给你的机器人（或在私聊窗口直接发送图片/收藏表情）。
2. 可以连续发送多张表情；脚本会自动按 `GIT_PUSH_DEBOUNCE_SECONDS`（默认 5 秒）无感防抖合并为一次提交并推送，推送完成后机器人会私聊回复 `已添加到<package>表情包中`（可在 `.env` 自定义或置空关闭）。
3. 打开手机上的 **EmoRepo App**（等待后台自动同步或手动点一次同步），新表情即会出现在你的默认表情包顶部，可直接使用或跨包整理。

## 一次性配对码机制（重要）

QQ 开放平台出于隐私保护，在私聊事件中不会返回真实 QQ 号，而是返回机器人维度隔离的 `user_openid`。本脚本通过以下规则完成身份授权：

1. **显式白名单优先**：如果你已经在 `.env` 中填写了 `ALLOWED_USER_OPENIDS`（支持英文逗号分隔多个 `user_openid`），启动时直接启用该白名单，**不会生成配对码**。
2. **首次无白名单启动（生成内存配对码）**：当 `ALLOWED_USER_OPENIDS` 为空且配对文件（默认 `.qqbot-paired.json`，由 `PAIRING_FILE` 指定）不存在时，脚本在**内存**中随机生成一个一次性配对码并打印到终端日志，例如：
   ```text
   [pairing] 尚未绑定用户，请私聊向机器人发送以下一次性配对码完成绑定：
   [pairing] 配对码：ABCD-EFGH
   ```
   - 配对码**仅保存在内存中**，不写入磁盘；在完成配对前，**每次重启都会生成全新的配对码**。
   - 在配对完成前，除该配对码以外的任何私聊消息都会被静默忽略，不会泄露机器人响应。
3. **完成配对并持久化**：使用你的 QQ 号在私聊中把上述配对码发送给机器人（不区分大小写，兼容手机中文输入法全角连字符），机器人校验通过后会：
   - 将你的 `user_openid` 原子写入 `PAIRING_FILE`（默认 `.qqbot-paired.json`）；
   - 立即从内存中销毁该配对码（不可复用）；
   - 回复 `MSG_PAIRING_SUCCESS`（若未置空）。
4. **后续重启**：检测到配对文件已存在且有效时，直接加载已绑定的 `user_openid`，**不再生成配对码**。所有非授权用户的私聊一律静默忽略。
5. **如何重新配对 / 更换账号**：停止脚本，确认 `.env` 中 `ALLOWED_USER_OPENIDS` 为空，删除 `.qqbot-paired.json`（或你自定义的 `PAIRING_FILE`），再重新启动即可生成新的配对码。

## 推送文案与占位符

以下配置项均在 `.env` 中逐行注释说明；**将等号后留空即可跳过对应阶段的消息发送**：

| 配置项 | 触发时机 | 默认值 |
|---|---|---|
| `MSG_ON_ADDED` | 表情下载校验并写入本地仓库后 | *(空，默认跳过)* |
| `MSG_ON_PUSHED` | 防抖合并后 Git Push 成功时 | `已添加到<package>表情包中` |
| `MSG_ON_DUPLICATE` | 目标包已存在相同 MD5 的表情时 | `该表情已存在于<package>表情包中` |
| `MSG_UNSUPPORTED` | 收到纯文本、商城大表情或非支持图片格式时 | `暂不支持该消息或图片类型` |
| `MSG_ON_ERROR` | 下载、协议校验或 Git 同步失败时 | `添加失败：<error>` |
| `MSG_PAIRING_SUCCESS` | 一次性配对码验证通过时 | `配对成功，现在可以向我发送或转发表情了` |
| `GIT_COMMIT_MESSAGE` | Git 提交说明 | `更新表情` |

支持的占位符：`<package>`、`<count>`、`<duplicate_count>`、`<filename>`、`<commit>`、`<error>`。

> 说明：连续发送或转发多张表情时，脚本会在后台按 `GIT_PUSH_DEBOUNCE_SECONDS` 无感合并为一次提交并推送，不会向聊天窗口发送多余的“排队中/等待防抖”提示。

## 后台常驻运行示例

- **使用 `pm2`（推荐）**：
  ```bash
  cd scripts/qqbot
  pm2 start src/index.js --name emorepo-qqbot
  pm2 logs emorepo-qqbot   # 首次未配对时从日志查看一次性配对码
  ```
- **使用 `nohup`**：
  ```bash
  cd scripts/qqbot
  nohup npm start > qqbot.log 2>&1 &
  tail -f qqbot.log
  ```

`.env`、`.qqbot-paired.json`、`repo/` 与 `node_modules/` 均已加入项目 `.gitignore`，不会误提交敏感凭据。

## 常见问题

- **为什么启动时直接报错退出？**
  脚本采用严格启动校验（fast-fail）：请核对 `.env` 必填项是否完整、`GIT_REPO_URL` 与 `GIT_TOKEN` 是否有读写权限，以及 `DEFAULT_PACKAGE` 是否已存在于仓库根目录（脚本不会自动新建表情包）。
- **哪些表情支持收录？**
  支持私聊直接发送或单条转发的静图与动图（按文件头识别 `png`、`jpg`、`gif`、`webp`，单文件上限 64 MiB）。QQ 系统小黄脸、官方商城大表情及合并转发记录在官方机器人协议中不携带原图附件，机器人会按 `MSG_UNSUPPORTED` 回复不支持。
- **获取 AccessToken 报错或被拒绝？**
  请检查 QQ 开放平台「开发设置 → IP 白名单」是否已添加当前运行机器的公网出口 IP，并核对 `QQ_BOT_APP_ID` 与 `QQ_BOT_APP_SECRET` 是否匹配。
