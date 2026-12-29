# QQ 官方机器人表情收录脚本

- 状态：`verified`
- 更新：2026-12-30

面向无障碍模式（无 QQ LSPosed 反向导入能力）的独立伴生脚本，运行于 Node.js 20+（目录 `scripts/qqbot/`，不参与 Android App 构建）。用户私聊转发或发送表情给 QQ 官方机器人后，脚本自动下载、校验格式、按 [`protocol.md`](protocol.md) 写入本地表情仓库并同步推送到远端 Git 仓库。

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
