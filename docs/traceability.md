# 需求追踪

- 更新：2026-12-30

状态含义见 [`README.md`](README.md)。仅保留当前有效需求。

| ID | 要求 | 权威文档 | 状态 | 代码/验证 |
|---|---|---|---|---|
| BASE-001 | 项目身份为 EmoRepo / `top.e404.emorepo`，业务代码使用 Kotlin | [`architecture.md`](architecture.md) | verified | Gradle、Manifest、全量 Kotlin 源码 |
| SCOPE-001 | 支持 Android QQ（LSPosed Hook / 无障碍悬浮窗）与 Android 微信（无障碍悬浮窗），不兼容旧 `index.json` | [`architecture.md`](architecture.md) | confirmed | — |
| DATA-001 | 保持 `lite-tools` 表情目录语义与 `index.jsonl` / 根索引 / `recent/<deviceId>.csv` 协议（行序为唯一顺序、显式折叠组、设备独立 CSV 与改名裁剪） | [`protocol.md`](protocol.md) | verified | `IndexJsonlCodec`、`RootIndexJsonlCodec`、`RecentCsvCodec`、`RecentUsageRepository`、`EmoticonRepository` 及对应 JVM 单测与真机验收 |
| GIT-001 | Android 使用 JGit、HTTPS Token 经 Keystore 保护不回显、协议三方自动解冲突 | [`git-sync.md`](git-sync.md) | verified | `JGitRepositoryService`、`KeystoreTokenStore`、`ProtocolConflictResolver` 及 bare 远端集成测试与 GitHub 真机验收 |
| GIT-002 | 新 clone 默认分支浅历史 `depth=5 --no-tags`；同步成功后按空间阈值自动/手动安全 GC，维护失败不影响读取 | [`git-sync.md`](git-sync.md) | verified | `JGitRepositoryService`、`GitMaintenanceWorker`、空间阈值测试及真机 1.55 GiB → 451 MiB 回归 |
| SYNC-001 | 表情修改 10 秒尾沿防抖、运行中同步不被取消按代次合并、网络阶段不持仓库写入锁、后台写失败不阻塞只读快照、陈旧 `.git/index.lock` 安全恢复 | [`git-sync.md`](git-sync.md)、[`architecture.md`](architecture.md) | implemented | `GitSyncScheduler`、`GitSyncWorker`、`GitSyncExecutor`、`ModificationSyncState`、`RepositoryLocks`；JVM 并发/防抖测试与真机 fetch 并发查询通过，WorkManager 进程恢复待复测 |
| RUNTIME-001 | 仓库位于 App 私有目录；仓库构造不等待写入锁避免首屏 ANR；QQ 进程经受控 `ContentProvider` IPC 读写 | [`architecture.md`](architecture.md) | implemented | `EmoRepoContentProvider`、`CallerVerifier`、`EmoticonRepository`；QQ UID 鉴权、shell 拒绝与大仓库冷启动无 ANR 已真机通过 |
| UI-001 | Compose Material 3 单层导航、四步新手引导（含可选无障碍向导与空库导入提示）、列表/四列平铺与虚拟折叠包、长按排序草稿与草稿多选编辑（含跨包移动、长按拖选） | [`app-ui.md`](app-ui.md) | verified | `EmoRepoApp`、`OnboardingScreen`、`PackListScreen`、`PackManagerScreen`、`SettingsScreen`、`AppIntegrationSection` 及真机全流程验收 |
| UI-002 | 全屏分页缩放预览（原文件导出/转发）、无损 v2 缩略图与动画缓存、单文件/暂存目录原子持久化与失败回滚 | [`app-ui.md`](app-ui.md) | verified | `FullScreenPreview`、`FilteredThumbnail`、`AtomicFileStore`、`EmoticonRepository` 及 JVM 单测与真机验收 |
| STORE-003 | 跨图片与多个 `index.jsonl` 极端强杀恢复的独立事务日志 | [`app-ui.md`](app-ui.md) | confirmed | — |
| HOOK-001 | 独立 LSPosed 动态定位 QQ 混淆符号（精确包前缀 + 唯一候选 + 宿主指纹缓存）并在 QQ 内提供单容器纵向连续面板、无损 v3 首帧/128 MiB 原图缓存与 `picSubType=7` 表情发送 | [`qq-lsposed.md`](qq-lsposed.md) | implemented | `QqSymbolLocator`、`IsolatedDexKitRunner`、`QqPanelIntegration`、`EmoRepoPanelDialog`、`QqMessageSender`；已修复 QQ `9.3.85` `chat_panel_init` 双候选冲突及升级后冷扫描竞态补绑，手机端 QQ `9.3.85` 与冷启动首进聊天待复测 |
| HOOK-002 | QQ 聊天图片消息菜单与大图预览长按抽屉“添加到 EmoRepo”（自定义明暗选择窗、首图预览、折叠置底徽标、rkey 原图下载、独立任务队列防阻塞） | [`qq-lsposed.md`](qq-lsposed.md) | implemented | `EmoRepoMessageMenuHook`、`QqPreviewImportHook`、`EmoRepoImportDialog`、`QqRkeyStore`、`QqImportTaskQueues`；单图/预览抽屉/队列隔离单测与真机验收通过，多图与未缓存 rkey 下载待真机样本 |
| OVERLAY-001 | 按应用独立配置接入模式、悬浮窗唤起方式与静图转 GIF 开关，切换即时生效；QQ 非 LSPosed 模式实时停用全部 QQ LSPosed 能力 | [`accessibility-overlay.md`](accessibility-overlay.md) | verified | `AppSettings`、`SettingsStore`、`AppIntegrationSection`、`QqLspModeGate`、`pad` 真机验收通过 |
| OVERLAY-002 | 抽离共享表情面板核心供 QQ LSPosed 与 App 无障碍悬浮窗复用，直读私有仓库并共用 3–8 列设置 | [`accessibility-overlay.md`](accessibility-overlay.md)、[`architecture.md`](architecture.md) | verified | `SharedEmoticonPanelController`、`LocalPanelBackend`、`pad` 微信/QQ 悬浮窗真机通过 |
| OVERLAY-003 | 无障碍专属浮层贴边悬浮球（默认 `😀`，支持 1–2 字/Emoji 自定义与内置 Google Noto Color Emoji，系统临时浮层过滤防发送后丢失）与控制中心快捷磁贴单次展开 | [`accessibility-overlay.md`](accessibility-overlay.md) | implemented | `EmoRepoAccessibilityService`、`FloatingBallOverlay`、`TargetWindowLocator`、`EmoRepoQuickTileService`、`OverlayCoreTest`；`pad` 悬浮球保持与 Noto 渲染已验证，手机端与磁贴点选待确认 |
| OVERLAY-004 | QQ 无障碍经 `FileProvider` 跨应用拖放原地发送静图与 GIF（零相册写入、锚点首帧绘制等待与落空自动重试） | [`accessibility-overlay.md`](accessibility-overlay.md) | verified | `DragAndDropSender`、`TargetWindowLocator`、`OverlayCoreTest`；`pad` 实测静图 `643 ms`、GIF `622 ms`、转 GIF `765 ms` 通过 |
| OVERLAY-005 | 微信无障碍静图临时媒体拖放，GIF 全自动截屏校验草稿 + 相册发送真 `[动画表情]`（兼容全屏 `AlbumPreviewUI` 与底部弹层 `LocalMediaPickerUI`、`WindowInsets` 适配、像素顶边自校准、发前防误关与严格聊天窗口终态校验、浮层错误条、延迟清理） | [`accessibility-overlay.md`](accessibility-overlay.md) | implemented | `WeChatGifAutoSender`、`WeChatVisualDetector`、`OverlayStatusBanner`、`MediaStoreStager`；`pad` 横竖屏与草稿拦截已真机通过，手机新版 `LocalMediaPickerUI` 已基于 `CPH2653` 整屏截图完成适配与单测回归，待手机实机验证 |
| OVERLAY-006 | QQ / 微信无障碍各自独立的「静图转 GIF 发送」开关（默认关闭），纯 Kotlin 单帧透明 `GIF89a` 编码与 64 MiB 本地缓存（不改仓库原图） | [`accessibility-overlay.md`](accessibility-overlay.md)、[`cross-platform-patterns.md`](cross-platform-patterns.md) | verified | `StaticGifEncoder`、`StaticGifSendCache`、`StaticGifEncoderTest`；154 项单测与 `pad` 真机微信白底 `[动画表情]` / QQ 表情预览验收通过 |
| DIAG-001 | 本地脱敏 JSONL 轮转日志、同步阶段异常与陈旧锁恢复、脱敏诊断 ZIP 导出 | [`diagnostics.md`](diagnostics.md) | verified | `DiagnosticLogger`、`DiagnosticLogStore`、`DiagnosticSanitizer`、`DiagnosticExporter` 及真机验收 |
| DIAG-002 | 跨端统一全链路脱敏遥测上报（成功与失败均上报、含完整阶段与脱敏错误/崩溃栈；异常实时 + 成功批量；本地忽略文件与 CI Secrets 注入；默认开启开关） | [`diagnostics.md`](diagnostics.md)、[`cross-platform-patterns.md`](cross-platform-patterns.md) | verified | `TelemetryCoordinator`、`TelemetryQueueStore`、`TelemetryReporter`、`TelemetryCoordinatorTest`；Cloudflare Workers + D1 与一加手机 `0.7.1` 实机成功/失败全链路入库已验证 |
| RELEASE-001 | `dev` / `release` 双渠道 CI、固定生产证书签名、五 ABI APK + `SHA256SUMS` + `release-index.json` 与匿名 App 内更新校验安装 | [`release.md`](release.md) | verified | `android-dev.yml`、`android-release.yml`、`GitHubUpdateClient`、`UpdateInstaller`；`v0.7.3` CI 流水线与匿名索引校验通过 |
| BOT-001 | Node.js QQ 官方机器人私聊收录伴生脚本（WebSocket 私聊收图、一次性内存配对码、启动配置与默认包 fast-fail、按协议入库、无感防抖、三方自动解冲突、全 `.env` 可置空占位符推送与 Commit 文案） | [`qq-bot.md`](qq-bot.md) | verified | `scripts/qqbot/`（`config.js`、`pairing.js`、`protocol.js`、`repository.js`、`git-sync.js`、`qq-api.js`、`qq-gateway.js`、`bot-service.js`、`index.js`、`.env.example`、`README.md`）；11 项 Node 单测/集成测试与 `pad` 真机 QQ 私聊「小克」+ 测试 Git 仓库全链路（一次性配对码、重启免配对、不支持消息、收图无感防抖推送、重复提示、中文包名并发三方合并）验收通过 |
