# QQ 官方机器人表情收录

- 状态：`implemented`
- 更新：2026-12-31

面向无障碍模式（无 QQ LSPosed 反向导入能力）的 EmoRepo Android App 内置 QQ 官方机器人私聊收录模块（包 `top.e404.emorepo.qqbot`，纯 Kotlin 实现），直接复用 App 私有仓库、Keystore 与统一 Git 同步流水线，默认关闭且关闭时零运行时开销。

## 1. 关闭零开销与前置校验

- 总开关默认**关闭**；关闭状态下不初始化 OkHttp/WebSocket、不发起网络请求、不启动前台服务、不申请通知权限、不触碰仓库锁或 JGit。
- 开启总开关前执行严格前置校验（fast-fail）：必须已完成仓库初始化、已填写 `AppID`、Keystore 中已保存 `AppSecret`、已选择默认目标表情包且该表情包当前存在于仓库中（绝不自动建包）；任一条件不满足则拒绝开启并明确报错。
- 若用户选择「随无障碍服务运行」但 EmoRepo 无障碍服务未开启，提示并引导开启无障碍，不静默回退到前台服务。

## 2. 双保活模式（用户自选）与开机恢复

用户可在内置机器人设置页自由切换以下两种保活模式（默认选中「随无障碍服务运行」）：

1. **随无障碍服务模式（`ACCESSIBILITY_SERVICE`，默认）**：
   - 将机器人网关生命周期绑定到 `EmoRepoAccessibilityService`（`onServiceConnected` 时按开关启动，`onDestroy` 时断开），无需前台常驻通知。
2. **独立前台服务模式（`FOREGROUND_SERVICE`）**：
   - 启动 `QqBotForegroundService`（`foregroundServiceType="remoteMessaging"`，避开 Android 15+ `dataSync` 的 6 小时运行时长上限），显示低打扰静音常驻通知，点击通知返回 App。
   - Android 13+ 开启该模式时按需申请 `POST_NOTIFICATIONS` 权限；不依赖无障碍服务是否开启。
   - 提供独立的「开机自动启动」开关（默认关闭）；仅当总开关开启、处于前台服务模式且开启开机自启时，`QqBotBootReceiver` 才在 `ACTION_BOOT_COMPLETED` 后自动拉起前台服务。

切换模式、切换开机自启或关闭总开关即时生效，立刻停止旧宿主并按新配置重新衔接。

## 3. 接入协议、身份配对与入库同步链路

- **网络与网关**：使用 OkHttp 实现 `QqBotApiClient`（`POST https://bots.qq.com/app/getAppAccessToken` 缓存刷新、`GET https://api.sgroup.qq.com/gateway`、`POST /v2/users/{user_openid}/messages` 被动回复递增 `msg_seq`、64 MiB 有界附件下载）与 `QqBotGatewayClient`（WebSocket `GROUP_AND_C2C_EVENT` 订阅、心跳、断线重连/Resume）。仅处理私聊事件 `C2C_MESSAGE_CREATE`，内存有界 `msg_id` 去重。
- **异步启动与防 ANR**：Keystore 解密、仓库扫描校验与网关建连全部在后台 IO 协程执行并带启动代次防竞态；前台服务仅在 App 进入前台、设置页主动开启或开机广播时合法拉起，配置校验失败（如默认表情包被删/改名）自动停止残留前台服务。
- **凭据安全**：`AppSecret` 与 Git Token 复用共用 Android Keystore `AES/GCM/NoPadding` 存储基座加密保存，永不回显，不进入仓库与备份，日志与错误消息严格脱敏。
- **一次性内存配对码**：
  - 支持可选手动填写 `allowedUserOpenids`（逗号分隔）；留空且无已保存 `pairedUserOpenid` 时，每次启动服务仅在内存中生成一次性随机配对码（兼容手机中文输入法全角连字符 `－`），在设置页展示并提供一键复制。
  - 配对成功后立即持久化 `pairedUserOpenid` 到私有配置、销毁内存配对码并回复配对成功文案；此后重启不再生成配对码。配对完成前及配对后的非授权消息一律静默忽略。设置页提供「解除绑定」按钮以便重新配对。
- **统一立刻提交与防抖推送链路**（与 App 手动添加、QQ LSPosed 导入共用同一路径）：
  - 收到授权用户私聊图片附件后，立即下载并通过既有 `ImageContentInspector` 魔数校验（`png` / `jpg` / `gif` / `webp`），调用既有 `EmoticonRepository.import(defaultPackage, ...)` 原子写入私有仓库首行。
  - 新增项立刻调用统一的本地提交入口（仅持仓库写入锁，不等待后台 `fetch`/`push`，使用 Bot 配置的 `commitMessage`），提交完成后立即刷新 UI/悬浮窗快照、立刻被动回复「添加成功回复」（默认 `已添加到<package>表情包中`，支持 `<package>`、`<count>`、`<duplicate_count>`、`<filename>`、`<commit>` 占位符），并登记入统一的 `GitSyncScheduler` 10 秒尾沿防抖推送队列（含三方协议自动解冲突、固定 commit SHA 推送与断网指数退避重试）。
  - 重复项回复重复提示，非图片/无附件回复不支持提示，下载/入库/立刻提交失败回复失败提示（本地提交失败同时发出 Android 系统通知）。后台防抖推送成功对 QQ 侧完全无感；后台推送失败统一发出 Android 系统通知并记录于设置页与自动重试队列，不在 QQ 侧延迟追发。
  - 旧版本已持久化的回复模板在读取配置时自动升级：若旧 `msg_on_added` 留空而旧 `msg_on_pushed` 非空，自动将旧文案迁入 `msg_on_added` 并清理废弃的 `msg_on_pushed` 与独立防抖秒数键。

## 4. 设置页入口与默认回复模板

- 「设置 → 平台 → QQ」提供入口「QQ 官方机器人收录」（展示当前运行状态），点击进入独立页面 `QqBotSettingsScreen`。
- `QqBotSettingsScreen` 采用与主设置页一致的分层圆角分组列表，无内联输入框与保存按钮：
  - **运行状态**：总开关与实时状态/错误提示；随无障碍模式下若无障碍未开，直接展示跳转系统无障碍设置条目。
  - **基本配置**：前往 QQ 开放平台（直达 `https://q.qq.com/qqbot/dashboard/`）、`AppID`（弹窗输入）、`AppSecret`（加密弹窗更新或清除）、默认收录表情包（弹窗内平铺标签选择）、私聊配对（`?` 说明弹窗；未绑定时点击复制配对码，已绑定时弹窗确认解除绑定）。
  - **更多**：点击「高级设置」进入二级子页 `QqBotAdvancedSettingsScreen`，按「后台保活」「同步与授权」「消息回复模板」三组提供单选与文本弹窗编辑，关键项旁附 `?` Tooltip 说明。全部设置修改确认后即时自动保存。

默认回复模板（任意模板置空即跳过发送）：

- **添加成功回复**：`已添加到<package>表情包中`
- **重复表情提示**：`该表情已存在于<package>表情包中`
- **不支持消息提示**：`暂不支持该消息或图片类型`
- **失败提示**：`添加失败：<error>`
- **配对成功回复**：`配对成功，现在可以向我发送或转发表情了`
- **Git 提交说明**：`更新表情`
