# QQ 官方机器人表情收录

- Node.js 伴生脚本状态：`verified`
- Android App 内置版状态：`implemented`
- 更新：2026-12-30

面向无障碍模式（无 QQ LSPosed 反向导入能力）的 QQ 官方机器人表情收录能力，提供两种形态并共用同一套 QQ OpenAPI v2 协议、一次性内存配对码、消息回执模板与 EmoRepo 数据协议：

1. **独立 Node.js 伴生脚本**（目录 `scripts/qqbot/`）：适合 NAS、VPS、电脑或备用机 24 小时自托管。
2. **EmoRepo Android App 内置模块**（包 `top.e404.emorepo.qqbot`，纯 Kotlin 实现，不在 App 内运行 Node）：适合主力手机直接使用，复用 App 私有仓库与 Keystore，默认关闭且关闭时零运行时开销。

---

## 一、独立 Node.js 伴生脚本（`scripts/qqbot/`）

面向外部主机的独立 Node.js 20+ 服务脚本（不参与 Android App 构建）。用户私聊转发或发送表情给 QQ 官方机器人后，脚本自动下载、校验格式、按 [`protocol.md`](protocol.md) 写入本地表情仓库并同步推送到远端 Git 仓库。

## 1. 接入通道、启动校验与事件边界

- **接入方式**：QQ 开放平台 OpenAPI v2 + WebSocket Gateway（`POST https://bots.qq.com/app/getAppAccessToken` 获取并自动缓存刷新凭证，经 `GET https://api.sgroup.qq.com/gateway` 获取网关地址，订阅 `GROUP_AND_C2C_EVENT` 意图，支持心跳与断线重连/Resume）。
- **单聊隔离**：仅处理私聊事件 `C2C_MESSAGE_CREATE`，明确忽略群聊、频道及其他事件。
- **幂等去重**：内存中维护有界 `msg_id` 去重集合，防止 QQ 平台重投导致同一条消息被重复入库或重复回复。
- **消息回执通道**：全部回执均走单聊**被动回复**（`POST https://api.sgroup.qq.com/v2/users/{user_openid}/messages`，携带触发消息的 `msg_id` 并按消息维度递增 `msg_seq` 防平台去重），不依赖用户开启“允许主动发消息”。
- **配置与仓库前置校验（fast-fail）**：
  - 启动阶段严格校验所有必填环境变量（`QQ_BOT_APP_ID`、`QQ_BOT_APP_SECRET`、`GIT_REPO_URL`、`GIT_AUTHOR_NAME`、`GIT_AUTHOR_EMAIL`、`DEFAULT_PACKAGE`）以及数值/路径格式；任意必填项缺失或非法时直接报错并退出进程。
  - 初始化本地 Git 仓库后立即严格校验仓库协议（根目录 `index.jsonl` 与实际目录一致、`DEFAULT_PACKAGE` 必须已存在且其 `index.jsonl` 合法）；目标表情包不存在或协议损坏时直接启动失败退出，**绝不自动新建表情包**。

## 2. 身份授权与一次性配对机制

QQ 开放平台单聊事件只提供机器人维度隔离的 `user_openid`（非 QQ 号）。授权按以下顺序生效：

1. **环境变量显式指定**：若 `.env` 中 `ALLOWED_USER_OPENIDS` 非空（支持逗号分隔多个 `user_openid`），直接作为授权白名单，启动时**不生成**配对码。
2. **本地配对文件已存在**：若 `ALLOWED_USER_OPENIDS` 为空且配对文件（默认 `.qqbot-paired.json`，由 `PAIRING_FILE` 指定）已保存有效 `user_openid`，直接加载该用户，启动时**不生成**配对码。
3. **未配对状态（一次性内存配对码）**：
   - 既未在 `.env` 配置、又无有效配对文件时，进程启动在**内存**中随机生成一个一次性配对码（仅打印到启动日志，不写入磁盘；未完成配对前每次重启均重新生成不同的配对码）。
   - 任意用户私聊发送完全匹配（去首尾空白）该配对码的纯文本消息后，脚本将该发送者的 `user_openid` 原子持久化到配对文件、立即销毁内存中的配对码，并回复 `MSG_PAIRING_SUCCESS`（若非空）。
   - 配对完成前的其他消息与配对完成后的非授权用户消息一律**静默忽略**，不发送任何回复。
   - 如需重新配对或更换账号，删除配对文件（并保持 `ALLOWED_USER_OPENIDS` 为空）后重启脚本即可；该机制在 `scripts/qqbot/README.md` 完整说明。

## 3. 消息处理、格式校验与仓库写入

本版仅写入 `.env` 指定的 `DEFAULT_PACKAGE`，不提供私聊切包命令。收到已授权用户的 `C2C_MESSAGE_CREATE` 事件后：

1. **不支持消息判定**：
   - 若消息不包含任何附件（例如纯文本、系统小黄脸、QQ 商城大表情、合并转发卡片等），直接被动回复 `MSG_UNSUPPORTED`（非空时发送）。
2. **附件下载与内容识别**：
   - 立即通过附件临时 URL 下载二进制数据（单文件上限 `64 MiB`），避免签名链接过期。
   - 按文件头魔数识别真实图片类型，仅允许 `png` / `jpg` / `gif` / `webp`（与 Android 端 `ImageContentInspector` 一致）；无法识别为受支持图片格式时直接回复 `MSG_UNSUPPORTED`。
   - 计算完整字节的 32 位小写十六进制 MD5，规范文件名为 `<md5>.<ext>`。
3. **协议入库（串行锁保护）**：
   - 确认 `DEFAULT_PACKAGE` 仍存在于仓库且其 `<package>/index.jsonl` 合法；缺失或损坏时立即报错停止，不自动建包也不静默覆盖。
   - **重复检测**：若目标包已存在相同 `md5`：
     - 图片文件缺失时补写原图；若磁盘已有文件且字节不同则报错停止（协议损坏）；
     - 不改写 `index.jsonl`，不触发提交，被动回复重复提示 `MSG_ON_DUPLICATE`（非空时发送）。
   - **新增入库**：
     - 原子写入 `<package>/<md5>.<ext>`；
     - 构造 `{"name":"<md5>.<ext>","md5":"<md5>","ext":"<ext>","time":<unix_ms>}` 插入 `<package>/index.jsonl` **首行**（UTF-8 无 BOM、LF 换行、末尾保留换行、字段顺序固定 `name, md5, ext, time`、临时文件原子替换）；
     - 触发“收到添加”阶段消息推送（`MSG_ON_ADDED`，默认置空跳过；配置非空时立即发送），并将本次新增登记入 Git 防抖批次。

## 4. 无感尾沿防抖、Git 同步与协议级冲突合并

- **仓库配置**：通过 `.env` 配置远端地址 `GIT_REPO_URL`、访问令牌 `GIT_TOKEN`（通过临时 `http.extraHeader` 凭据参数传递，绝不写入 `.git/config` 或日志）、分支 `GIT_BRANCH`（留空自动跟随远端默认分支）、作者名 `GIT_AUTHOR_NAME`、作者邮箱 `GIT_AUTHOR_EMAIL`、本地工作目录 `GIT_LOCAL_DIR` 及提交文案 `GIT_COMMIT_MESSAGE`（默认 `更新表情`，支持占位符）。
- **启动初始化**：本地工作目录不存在时自动克隆远端仓库；已存在时校验远端一致并拉取同步，随后校验仓库协议与 `DEFAULT_PACKAGE` 存在性。
- **无感尾沿防抖**：由 `GIT_PUSH_DEBOUNCE_SECONDS` 控制（默认 `5` 秒；设为 `0` 立即提交推送）。防抖过程对用户完全无感，不发任何“等待/排队”通知。防抖窗口内连续发来的多张表情均立即完成下载与本地入库，待窗口静止后合并为一次 `commit + push`。同步运行期间新到的修改不取消当前推送，自动排队进入下一轮。
- **同步与策略 1 自动解冲突流水线**：
  ```mermaid
  flowchart LR
      A["串行加锁：检查本地变更"] --> B["git add & commit<br/>（使用配置提交文案）"]
      B --> C["git fetch 远端分支"]
      C --> D{"远端是否领先？"}
      D -- "否" --> G["git push"]
      D -- "是" --> E["git rebase 远端分支"]
      E --> F{"仅 index.jsonl 冲突？"}
      F -- "无冲突" --> G
      F -- "是" --> H["按 protocol.md 三方合并<br/>校验后 rebase --continue"]
      H --> G
      F -- "非协议冲突/损坏" --> X["rebase --abort<br/>推送错误通知并停止"]
      G --> I{"被并发 push 抢先？"}
      I -- "是（最多重试 3 次）" --> C
      I -- "成功" --> J["按最新触发 msg_id<br/>推送 Git Push 文案"]
  ```
- **三方协议合并规则**（与 [`git-sync.md`](git-sync.md) 一致）：
  - **根目录 `index.jsonl`（主键 `name`）**：双边新增取并集，单侧删且另一侧未改则删，并发改序保留远端顺序并按锚点/尾部插入本地新增包，校验与实际目录一一对应。
  - **包内 `index.jsonl`（主键 `md5`）**：双边新增取并集（去重 `md5`），单侧删另一侧未改则删，不同字段合并、`time` 取较大值，新增表情置前、单包至多一条 `icon: true`。
  - 遇到同路径图片字节不同、JSONL 无法解析或其他非协议文件冲突时，立即中止并回滚 rebase、记录脱敏日志并向用户推送失败消息。

## 5. `.env` 环境变量与推送文案规范

仓库内提交 `scripts/qqbot/.env.example`，**每一项配置均附带清晰中文注释**；实际运行使用的 `.env`、配对文件及本地克隆工作目录纳入 `.gitignore`。

所有推送文案项均**支持置空以跳过对应阶段发送**，并支持以下占位符：

| 占位符 | 含义 | 适用位置 |
|---|---|---|
| `<package>` | 目标表情包名 | 全部文案与 Commit 文案 |
| `<count>` | 本次新增表情张数（Push 阶段为本批累计新增数） | 添加 / Push / Commit 文案 |
| `<duplicate_count>` | 本次重复跳过张数 | 添加 / 重复文案 |
| `<filename>` | 保存后的文件名（多张时以逗号分隔） | 添加 / 重复 / Push 文案 |
| `<commit>` | 推送成功后的 7 位短 Commit Hash | Push 文案 |
| `<error>` | 脱敏后的失败原因 | 失败文案 |

默认文案配置：

- `MSG_ON_ADDED`：默认空字符串（置空跳过，避免连发刷屏；填值则在本地入库完成即发送）
- `MSG_ON_PUSHED`：默认 `已添加到<package>表情包中`（Git Push 完成后发送，置空跳过）
- `MSG_ON_DUPLICATE`：默认 `该表情已存在于<package>表情包中`（重复时提示，置空跳过）
- `MSG_UNSUPPORTED`：默认 `暂不支持该消息或图片类型`（不支持的消息或图片格式时提示，置空跳过）
- `MSG_ON_ERROR`：默认 `添加失败：<error>`（下载、协议或推送异常时提示，置空跳过）
- `MSG_PAIRING_SUCCESS`：默认 `配对成功，现在可以向我发送或转发表情了`（一次性配对成功时提示，置空跳过）
- `GIT_COMMIT_MESSAGE`：默认 `更新表情`（Git 提交说明，支持 `<package>`、`<count>` 占位符）

## 6. 安全与运维约束

- 严禁在日志、错误消息或 `.git/config` 中记录 `QQ_BOT_SECRET`、`access_token`、`GIT_TOKEN`。
- `scripts/qqbot/README.md` 提供完整的 QQ 开放平台配置、一次性配对码说明、`.env` 参数表及后台常驻启动说明。

---

## 二、EmoRepo Android App 内置版（纯 Kotlin，`implemented`）

在 EmoRepo Android App 内以纯 Kotlin 模块 `top.e404.emorepo.qqbot` 提供同一套 QQ 官方机器人私聊收图能力，**不依赖也不在 App 内运行 Node.js**，并与 `scripts/qqbot/` 保持一致的用户可观察交互语义。

### 1. 关闭零开销与按需运行原则

- 总开关默认**关闭**；关闭状态下不初始化 OkHttp/WebSocket、不发起网络请求、不启动前台服务、不申请通知权限、不触碰仓库锁或 JGit。
- 开启总开关前执行严格前置校验（fast-fail）：必须已完成仓库初始化、已填写 `AppID`、Keystore 中已保存 `AppSecret`、已选择 `DEFAULT_PACKAGE` 且该表情包当前存在于仓库中（绝不自动建包）；任一条件不满足则拒绝开启并明确报错。
- 若用户选择「随无障碍服务运行」但 EmoRepo 无障碍服务未开启，提示并引导开启无障碍，不静默回退到前台服务。

### 2. 双保活模式（用户自选）与开机恢复

用户可在内置机器人设置页自由切换以下两种保活模式（默认选中「随无障碍服务运行」）：

1. **随无障碍服务模式（`ACCESSIBILITY_SERVICE`，默认）**：
   - 将机器人网关生命周期绑定到 `EmoRepoAccessibilityService`（`onServiceConnected` 时按开关启动，`onDestroy` 时断开），无需通知权限，状态栏无常驻通知。
2. **前台服务模式（`FOREGROUND_SERVICE`）**：
   - 启动 `QqBotForegroundService`（`foregroundServiceType="remoteMessaging"`，避开 Android 15+ `dataSync` 的 6 小时运行时长上限），显示低打扰可静音常驻通知，点击通知返回机器人设置页。
   - Android 13+ 仅在用户开启该模式时按需申请 `POST_NOTIFICATIONS` 权限；不依赖无障碍服务是否开启。
   - 提供独立的「开机自动启动」开关（默认关闭）；仅当总开关开启、处于前台服务模式且开启开机自启时，`QqBotBootReceiver` 才在 `ACTION_BOOT_COMPLETED` 后自动拉起前台服务。

切换模式、切换开机自启或关闭总开关即时生效，立刻停止旧宿主并按新配置重新衔接。

### 3. Kotlin 协议、入库与同步链路

- **网络与网关**：使用 OkHttp 实现 `QqBotApiClient`（`POST https://bots.qq.com/app/getAppAccessToken` 缓存刷新、`GET https://api.sgroup.qq.com/gateway`、`POST /v2/users/{user_openid}/messages` 被动回复递增 `msg_seq`、64 MiB 有界附件下载）与 `QqBotGatewayClient`（WebSocket `GROUP_AND_C2C_EVENT` 订阅、心跳、断线重连/Resume）。
- **异步启动与防 ANR**：Keystore 解密、仓库扫描校验与网关建连全部在后台 IO 协程执行并带启动代次防竞态；前台服务仅在 App 进入前台、设置页主动开启或开机广播时合法拉起，配置校验失败（如默认表情包被删/改名）自动停止残留前台服务。
- **凭据安全**：`AppSecret` 与 Git Token 复用共用 Android Keystore `AES/GCM/NoPadding` 存储基座加密保存，永不回显，不进入仓库与备份，日志与错误消息严格脱敏。
- **一次性内存配对码**：
  - 支持可选手动填写 `ALLOWED_USER_OPENIDS`（逗号分隔）；留空且无已保存 `pairedUserOpenid` 时，每次启动服务仅在内存中生成一次性随机配对码（兼容手机中文输入法全角连字符 `－`），在设置页展示并提供一键复制。
  - 配对成功后立即持久化 `pairedUserOpenid` 到私有配置、销毁内存配对码并回复 `MSG_PAIRING_SUCCESS`；此后重启不再生成配对码。设置页提供「解除绑定」按钮以便重新配对。
- **本地入库与独立无感防抖同步**：
  - 收到授权用户私聊图片附件后，立即下载并通过既有 `ImageContentInspector` 魔数校验（`png` / `jpg` / `gif` / `webp`），调用既有 `EmoticonRepository.import(defaultPackage, ...)` 原子写入私有仓库首行并通知 UI/悬浮窗刷新（**本机立即可用**）。
  - 重复项回复 `MSG_ON_DUPLICATE`，非图片/无附件回复 `MSG_UNSUPPORTED`；新增项若 `MSG_ON_ADDED` 非空则立即回复，并登记入 Bot 专属无感尾沿防抖批次（默认 `5` 秒，可设为 `0` 立即同步）。
  - 防抖到期后由独立 Kotlin 同步协程调用既有 `GitSyncExecutor`（共享同一 `RepositoryLocks` 同步互斥锁、JGit HTTPS 认证与 `ProtocolConflictResolver` 三方自动解冲突），使用 Bot 配置的 `commitMessage`（默认 `更新表情`，支持 `<package>`、`<count>` 占位符）完成提交、变基与推送。
  - 推送成功后取最新 7 位短提交哈希与本批最新 `msg_id` 被动回复 `MSG_ON_PUSHED`（默认 `已添加到<package>表情包中`，置空跳过）；推送失败回复脱敏后的 `MSG_ON_ERROR`，并同步调度既有 `GitSyncScheduler` 后台重试兜底，确保已落盘本机的表情在网络恢复后自动补推。

### 4. 设置页入口与文案配置

- 主设置页在「扩展」分组提供单行入口「QQ 官方机器人收录」（展示当前运行状态），点击进入独立页面 `QqBotSettingsScreen`。
- `QqBotSettingsScreen` 采用与主设置页一致的分层圆角分组列表，无内联输入框与保存按钮：
  - **运行状态**：总开关与实时状态/错误提示；随无障碍模式下若无障碍未开，直接展示跳转系统无障碍设置条目。
  - **基本配置**：前往 QQ 开放平台（直达 `https://q.qq.com/qqbot/dashboard/`）、`AppID`（弹窗输入）、`AppSecret`（加密弹窗更新或清除）、默认收录表情包（弹窗内平铺标签选择）、私聊配对（`?` 说明弹窗；未绑定时点击复制配对码，已绑定时弹窗确认解除绑定）。
  - **更多**：点击「高级设置」进入二级子页 `QqBotAdvancedSettingsScreen`，按「后台保活」「同步与授权」「消息回复模板」三组提供单选与文本弹窗编辑，关键项旁附 `?` Tooltip 说明。全部设置修改确认后即时自动保存。
