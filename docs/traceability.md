# 需求追踪

- 更新：2026-11-26

状态含义见 [`README.md`](README.md)。代码列为空表示尚未实现。

| ID | 要求 | 权威文档 | 状态 | 代码/测试 |
|---|---|---|---|---|
| BASE-001 | 项目身份为 EmoRepo / `top.e404.emorepo` | `decisions/0001-foundation.md` | implemented | Gradle、Manifest |
| BASE-002 | 业务代码使用 Kotlin | `decisions/0001-foundation.md` | implemented | App 骨架 |
| SCOPE-001 | 支持 Android QQ（LSPosed Hook / 无障碍悬浮窗）与 Android 微信（无障碍悬浮窗） | `scope.md` | confirmed | — |
| QAUX-001 | 不直接 Hook QQ，依赖通用 QAux Provider | `architecture/qaux-integration.md` | superseded | 已由独立 LSPosed 方案取代，历史实验分支保留 |
| QAUX-002 | QAux 本地和 Provider 的 GIF 按原始时间轴播放并支持最高 100 FPS，发送仍使用原文件 | `architecture/qaux-integration.md` | verified | QAux `GifFrameTiming`、`GifLoopController`、`ExactTimingGifDecoder`、`StickerGifDrawable`；6 项 JVM 测试、Debug APK 构建、537 帧双循环时长、100 条最近记录/20 个封面可见性、有限循环与快速关闭真机验收 |
| EXP-001 | 独立 LSPosed 模块验证 QQ 原生表情面板、EmoRepo IPC 和图片菜单接点 | `experiments/standalone-lsposed.md` | verified | QAux 禁用时，LSPosed 独立加载、原生面板 Hook、QQ UID 读取 34 个表情包、自定义图片菜单及 `PicElement` 提取均已真机通过 |
| HOOK-001 | QQ 图片消息菜单增加“添加到 EmoRepo”并导入表情仓库 | `decisions/0005-standalone-lsposed.md` | verified | `EmoRepoMessageMenuHook`、受控导入 IPC；QQ 缓存原图、PFD 导入、MD5/索引落盘和 App 界面均已真机验收 |
| COMPAT-001 | 参考 QAux 已验证的目标特征和结构判断，由 EmoRepo 独立动态定位 QQ 混淆符号并按宿主指纹缓存 | `decisions/0005-standalone-lsposed.md` | verified | `QqSymbolLocator`、`IsolatedDexKitRunner`、定位缓存 IPC、`UniqueCandidateSelectorTest`；QQ 9.1.70 冷扫描、异版本 DexKit 隔离、重启缓存和图片菜单真机验收 |
| HOOK-002 | 长按 QQ 表情按钮打开 EmoRepo 面板，按仓库顺序浏览、预览并通过当前 QQ 会话发送原文件 | `architecture/qq-panel.md` | implemented | `QqPanelIntegration`、`QqSessionTracker`、`EmoRepoPanelDialog`、`QqPanelFileCache`、`QqPanelFirstFrameCache`、`QqMessageSender`；静态图解码 LRU、24 MiB 首帧内存/96 MiB WebP 磁盘缓存、当前包全量预览预加载、GIF 离屏释放、同步占位、任务取消和文件租约已实现；预加载/长包回滚需用户验收，多窗口/私聊/群频道/失败/淘汰待验收 |
| HOOK-003 | QQ 图片消息单图和多图经带封面的自定义目标选择、二次确认和带 rkey 的原图读取后批量导入 EmoRepo | `architecture/qq-panel.md` | implemented | `EmoRepoMessageMenuHook`、`EmoRepoImportDialog`、`QqRkeyStore`、`import_items` IPC、`BoundedImportReaderTest`；QQ 9.1.70 自定义明暗色选择窗、静态/GIF 封面、确认/返回/取消已真机验收，虚拟包过滤、50 张/64 MiB 单文件/256 MiB 批次边界和逐项读取已实现，实际多图和未缓存 `/download` rkey 下载待验收 |
| DATA-001 | 保持当前表情目录语义 | `protocol/repository.md` | confirmed | — |
| DATA-002 | `index.jsonl` 严格编解码和记录校验 | `protocol/index-jsonl.md` | verified | `IndexJsonlCodec`、`IndexJsonlCodecTest` |
| DATA-003 | 根索引和包内索引都以 JSONL 行序作为唯一最终顺序，不保存 `order` | `protocol/index-jsonl.md`、`protocol/root-index-jsonl.md` | verified | `IndexJsonlCodec`、`RootIndexJsonlCodec`、`LegacyOrderMigration`、`EmoticonRepository`；JVM 测试、`face` 31 文件迁移核对及 App/QQ 真机顺序验收 |
| DATA-004 | 最近使用 CSV 编解码、去重和稳定排序 | `protocol/recent-csv.md` | verified | `RecentCsvCodec`、`RecentCsvCodecTest` |
| DATA-005 | 不兼容旧 `index.json` | `scope.md` | confirmed | — |
| DATA-006 | 最近使用按设备文件保存、按安全路径段自由命名、改名和限制数量 | `protocol/recent-csv.md` | verified | `RecentUsageRepository`、`RecentUsageRepositoryTest` |
| DATA-007 | 根目录 `index.jsonl` 控制 App 和 QAux 的表情包顺序 | `protocol/root-index-jsonl.md` | verified | `RootIndexJsonlCodec`、`EmoticonRepository`、`ProtocolConflictResolver`；编解码/仓库/JGit 冲突测试和 QAux 真机顺序验收 |
| DATA-008 | 根索引可由用户显式标记默认折叠包，普通组和折叠组分别保持行序 | `protocol/root-index-jsonl.md` | verified | `PackIndexRecord`、`RootIndexJsonlCodec`、`EmoticonRepository`、`ProtocolConflictResolver`；编解码、仓库持久化和三方合并 JVM 测试，KTS 保留字段测试及 App 真机写入验收 |
| GIT-001 | Android 使用 JGit | `decisions/0003-git-and-storage.md` | verified | `JGitRepositoryService`、`JGitRepositoryServiceTest`；JVM bare 远端集成测试及 GitHub 真机 clone/push/二次 clone 验收 |
| AUTH-001 | HTTPS Token 使用 Android Keystore 保护且不回显 | `git/authentication.md` | verified | `KeystoreTokenStore`；Android 真机密文写入/清除验收 |
| SYNC-001 | 表情修改触发同步 | `git/sync.md` | implemented | `GitSyncScheduler`、`EmoRepoState.manage`；Android 网络任务待验证 |
| SYNC-002 | 使用记录默认最多等待 30 分钟 | `git/sync.md` | confirmed | — |
| SYNC-003 | 每次同步检查远端并按需 rebase | `git/sync.md` | implemented | `JGitRepositoryService`、本地 bare Git 端到端测试；Android HTTPS 待验证 |
| SYNC-004 | 使用记录同步延迟为 0 时每次使用后立即同步 | `git/sync.md` | confirmed | — |
| MERGE-001 | 协议冲突优先自动处理 | `git/conflicts.md` | verified | `ProtocolConflictResolver`、`ProtocolConflictResolverTest`、JGit rebase 冲突测试 |
| STORE-001 | 仓库默认位于 App 私有目录 | `android/runtime.md` | confirmed | — |
| IPC-001 | QQ 进程通过受控 IPC 读取私有仓库 | `android/runtime.md` | implemented | `EmoRepoContentProvider`、`CallerVerifier`；QQ UID 读取和 shell UID 拒绝已真机验证，最近使用回写待验收 |
| UI-001 | App 使用 Compose Material 3，提供仓库和表情管理界面 | `ui/app.md` | verified | `MainActivity`、`EmoRepoTheme` |
| UI-002 | App 展示 Git 配置和同步状态 | `ui/app.md` | implemented | `SettingsScreen`、`SyncStatus`；Android 网络状态待验证 |
| UI-003 | 底部提供表情列表、添加表情、软件设置三个可返回路由 | `ui/app.md` | superseded | 已由 UI-022 的单层导航取代 |
| UI-004 | 表情包列表支持列表/平铺切换，两种布局均显示封面 | `ui/app.md` | verified | `PackScreens`、`PackCoverSelectionTest`；Android 真机列表/平铺验收 |
| UI-005 | 表情项只显示图片且无常驻容器背景，GIF 封面和预览自动播放 | `ui/app.md` | verified | `EmoticonPreview`；Android 真机封面/网格/大图双帧和透明表情项验收 |
| UI-006 | 多选模式显式进入后才显示多选框，关闭时清空选择 | `ui/app.md` | verified | `PackManagerScreen`、`SelectionTest`；Android 真机选择模式验收 |
| UI-007 | 列表/平铺使用仅含图标的 Material 3 单选分段按钮组 | `ui/app.md` | verified | `PackLayoutSelector`；Android 真机切换验收 |
| UI-008 | 表情包内固定四列并提供可分页、缩放和拖动的全屏预览 | `ui/app.md` | implemented | `FullScreenPreview`；Android 四列/分页/双击缩放/拖动/GIF 验收，双指待用户确认 |
| UI-009 | 首次使用通过四步引导完成仓库、身份设备、克隆与可选应用接入/无障碍配置，并提供 Git 仓库准备说明与空库导入提示 | `ui/app.md`、`architecture/accessibility-overlay.md` | implemented | `OnboardingScreen`、`AppIntegrationSection`、`PackListScreen`、`PackManagerScreen`、`SettingsScreen`；仓库/身份校验、接入即改即存与空态引导已实现，真机全流程待验收 |
| UI-010 | 设置页只展示并修改已经接入实际行为的配置 | `ui/app.md` | implemented | `SettingsScreen`、`SettingsStore`；Android 保存和 Token 验收，网络同步待验证 |
| UI-011 | 图片导入支持多选并在写入前二次确认目标和数量 | `ui/app.md` | verified | `ImportConfirmationDialog`；Android 双文件选择/取消不写入验收 |
| UI-012 | 主页布局切换位于内容首行，卡片使用紧凑封面和底部信息条 | `ui/app.md` | verified | `PackLayoutSelector`、`PackGridLayout`；Android 列表/平铺验收 |
| UI-013 | 新建表情包入口位于添加表情页面 | `ui/app.md` | superseded | 已由 UI-022 的主页首项取代 |
| UI-014 | 顶级页面移除 TopAppBar，底部路由仅以图标和文字颜色表达选中状态 | `ui/app.md` | superseded | 底部导航已由 UI-022 移除 |
| UI-015 | 表情包平铺固定四列，首行显示表情包数和表情总数 | `ui/app.md` | verified | `PackGridLayout`；Android 四列和统计行验收 |
| UI-016 | 全屏预览长按支持原文件导出和临时授权转发 | `ui/app.md` | verified | `FullScreenPreview`、`FileProvider`；Android 保存选择器和 Sharesheet URI 授权验收 |
| UI-017 | 软件设置底部路由使用矢量齿轮图标 | `ui/app.md` | superseded | 已由 UI-022 的主页左上角三横线入口取代 |
| UI-018 | 主页编辑模式下，列表和平铺普通滑动滚动，每次长按后才能拖动排序，“完成”才保存 | `ui/app.md` | verified | `PackCollection`；Pad 上列表连续两次拖动、平铺跨列与跨行拖动、普通滚动、完成前根索引不变、取消/系统返回恢复及完成后冷启动持久化通过 |
| UI-019 | 添加页复用表情包列表/四列平铺和布局切换 | `ui/app.md` | superseded | 独立添加页已由 UI-022 移除 |
| UI-020 | 软件设置可选择 QQ 面板每行 3–8 个表情并在下次打开面板时生效 | `ui/app.md` | verified | `AppSettings`、`SettingsStore`、`SettingsScreen`、`EmoRepoContentProvider`；边界 JVM 测试，App 保存 6 列及 QQ 真机首行 6 个验收 |
| UI-021 | App 表情包列表使用单一折叠区，只有编辑操作能改变折叠状态 | `ui/app.md` | verified | `PackCollection`、`PackListScreen`、`EmoRepoState.updatePackArrangement`；默认收起、展开、编辑切换、完成后 JSONL 仅写目标字段真机验收 |
| UI-022 | App 使用单层导航，主页提供新建包和长按管理，包内容以加号导入并通过草稿编辑完成保存 | `ui/app.md`、`management/emoticons.md` | verified | `EmoRepoApp`、`PackListScreen`、`PackManagerScreen`；Android 主页/设置返回、新建弹窗、长按菜单、系统文件选择器、编辑进入、返回放弃和完成保存真机验收 |
| MANAGE-004 | 表情包重命名、删除及包内删除/置顶草稿具备一致性检查和失败回滚 | `management/emoticons.md`、`management/persistence.md` | verified | `EmoticonRepository`、`RecentUsageRepository`、`EmoticonRepositoryTest`、`PackEditDraftTest`；重命名/删除/草稿顺序/最近使用、提交前恢复及提交后清理 JVM 测试 |
| MANAGE-005 | 包内多选“移动到”其他表情包，目标选择只修改草稿，完成时与删除及排序一起提交 | `ui/app.md`、`management/emoticons.md` | verified | `PackManagerScreen`、`EmoticonRepository`；独立 JVM 仓库测试 26 项通过，含跨目标失败回滚；Pad 上目标取消保留勾选、返回不落盘、普通和折叠双目标提交、批次顺序、重复项、原图与本机最近使用通过 |
| HOOK-004 | QQ 面板通过折叠入口选择低频包，设置入口按普通方式打开 App | `architecture/qq-panel.md` | verified | `CollapsedPackAdapter`、`PackTabAdapter`、普通 `ACTION_MAIN` 启动；折叠入口、选择层、选择目标包及 App 添加/列表路由切换真机验收 |
| IMAGE-002 | 缩略图使用有界内存/磁盘缓存、并发去重和平台动画解码器加速 | `management/emoticons.md` | verified | `ThumbnailCache`、Coil 3.4；图片路径解析不等待 Git 同步仓库锁；Android 冷/热打开、滚动内存和 GIF 双帧验收 |
| MANAGE-001 | 管理领域层支持单个和批量导入、删除、移动表情 | `management/emoticons.md` | verified | `EmoticonRepository`、`EmoticonRepositoryTest` |
| MANAGE-002 | 删除和移动同步更新本设备最近使用记录 | `management/emoticons.md` | implemented | `EmoRepoState.deleteEmoticons`、`moveEmoticons` |
| MANAGE-003 | 从多选框长按后拖动，按视觉顺序连续选择起点到终点 | `management/emoticons.md` | implemented | `PackManagerScreen` 使用 `detectDragGesturesAfterLongPress`、`RangeSelectionTest`；滚动与长按拖选真机验收待完成 |
| IMAGE-001 | 缩略图使用插值过滤，禁止最近邻缩放 | `management/emoticons.md` | verified | `FilteredThumbnail` |
| STORE-002 | 单文件刷新、替换和中断恢复 | `management/persistence.md` | verified | `AtomicFileStore`、`AtomicFileStoreTest` |
| STORE-003 | 图片和多个索引之间使用可恢复事务日志 | `management/persistence.md` | confirmed | — |
| RELEASE-001 | 普通提交构建可调试 dev 渠道并只上传 Actions Artifact | `release/ci-and-updates.md` | verified | `android-dev.yml`、`collect-apks.sh`；run `33034944943` 的五 APK Artifact、SHA-256、dev 包名/版本/调试状态和持久签名验收 |
| RELEASE-002 | `v*` 标签构建签名 ABI/universal APK 并发布 GitHub Release | `release/ci-and-updates.md` | verified | `android-release.yml`；`v0.6.3` run `38036441407` 完整 JVM 测试、五包生产签名构建及 GitHub Release 独立下载验收 |
| RELEASE-003 | Release 附带含版本、下载地址和 SHA-256 的更新索引 | `release/ci-and-updates.md` | verified | `v0.6.3` 的索引 tag/commit/6003 版本码/五 ABI/尺寸/摘要/证书/URL 全部匹配；匿名 latest 更新索引返回 0.6.3 |
| DIAG-001 | App、同步和 QQ Hook 生成脱敏轮转文件日志，并可导出诊断 ZIP | `diagnostics/logging.md` | verified | `DiagnosticLogger`、`DiagnosticLogStore`、`QqDiagnosticBridge`、`DiagnosticExporter`；102 项 JVM 测试，0.3.1 真机 App/QQ 文件日志、系统导出和 ZIP 隐私检查通过 |
| SYNC-005 | 同步按阶段记录完整异常，并安全恢复陈旧 Git 索引锁 | `diagnostics/logging.md` | verified | `GitSyncExecutor`、`JGitRepositoryService`；陈旧锁恢复/损坏索引保留 JVM 测试，0.3.1 真机恢复 23.7 小时旧锁并完成 add/fetch/rebase/校验/push |
| HOOK-005 | QQ 面板将折叠包连续置于分页末尾并在同一包栏内展开；横向分页首尾循环且恢复各包网格滚动位置 | `architecture/qq-panel.md` | superseded | 已由 HOOK-008 的单一纵向连续容器取代，历史真机结果保留在专题文档 |
| HOOK-006 | QQ“添加到 EmoRepo”目标列表上方显示等比居中的消息首图预览 | `architecture/qq-panel.md` | verified | `EmoRepoImportDialog`、`EmoRepoMessageMenuHook`；CPH2609 在“洛”中首图等比居中预览、取消不导入且无错误日志真机验收 |
| UI-023 | 表情包长按可切换折叠，主页隐藏数量并完整显示名称，详情显示数量，新建框自动聚焦且成功提示缩短 | `ui/app.md` | implemented | `PackListScreen`、`PackListCard`、`PackGridCard`、`PackNameDialog`、`PackManagerScreen`、`EmoRepoState`；真机待验证 |
| UI-024 | App 和 QQ 将折叠区显示为带归档图标的虚拟“折叠”表情包，并在 QQ 导入成功后刷新 App 仓库内容 | `ui/app.md`、`architecture/qq-panel.md` | verified | `PackCollection`、`ArchiveIconDrawable`、`EmoRepoContentProvider`、`EmoRepoState`；App 列表/平铺折叠入口、QQ 同栏展开及同进程导入后 1→2 张即时刷新真机通过 |
| HOOK-007 | QQ“添加到 EmoRepo”的目标列表和确认摘要标记已折叠表情包 | `architecture/qq-panel.md` | verified | `EmoRepoImportDialog`；“测试折叠”目标行和确认摘要“已折叠”徽标真机通过，取消未导入 |
| SYNC-006 | Git 网络阶段不占用仓库内容锁，网络失败或等待不阻塞 App/QQ 只读访问 | `git/sync.md`、`android/runtime.md` | verified | `RepositoryLocks`、`JGitRepositoryService`、`JGitRepositoryServiceTest`；fetch 并发写入补提交 JVM 测试及真机 fetch 等待中 Provider 约 7 ms 查询通过 |
| HOOK-008 | QQ 增加只读“最近添加”虚拟分组，并将所有分组连续拼接在单一纵向容器中浏览 | `architecture/qq-panel.md`、`android/runtime.md` | verified | `VirtualPanelItems`、`EmoRepoContentProvider`、`PanelContentAdapter`、`PanelNavigationTest`、`VirtualPanelItemsTest`；112 项 JVM 测试及“洛”中连续滚动、包栏自动跟随、滚动自动展开折叠、入口定位、横滑不切包、折叠末包直达、长按预览真机通过 |
| UPDATE-001 | App 匿名检查 public GitHub Release，按设备 ABI 下载、校验并进入系统安装确认 | `release/in-app-updates.md`、`ui/app.md` | implemented | `GitHubUpdateClient`、`UpdateInstaller`、`AppUpdateModelsTest`、`GitHubUpdateClientTest`；历史 private `v0.4.0` 真机检查通过，public 匿名检查及真实下载/系统安装页待生产签名 Debug 验收 |
| HOOK-009 | EmoRepo 静态图和 GIF 均以 QQ 表情图片语义发送和预览 | `architecture/qq-panel.md` | verified | `QqMessageSender`、`QqMessageSenderTest`；“洛”中 PNG/GIF 均由原始 subtype 0 调整为 7，表情气泡和静态表情预览真机通过，群频道待验收 |
| RELEASE-004 | 本地和 CI 的 Debug/Release 均强制使用固定生产证书签名 | `release/ci-and-updates.md` | verified | Gradle `production` signingConfig、证书 SHA-256 配置期校验、`local-signing.properties.example`；Dev run `33506149344` 五包构建通过，独立下载 arm64 APK 的 v2 签名及固定生产证书摘要匹配 |
| HOOK-010 | QQ 纵向滚动每进入一个新分组都将对应包入口强制居中 | `architecture/qq-panel.md` | implemented | `EmoRepoPanelDialog.centerPackTab`；生产签名 Debug 构建和真机验收待完成 |
| HOOK-011 | QQ“添加到 EmoRepo”将折叠目标稳定置于未折叠目标之后 | `architecture/qq-panel.md` | verified | `importTargetPacks`、`ImportTargetsTest`；“洛”中目标列表末尾“测试折叠”及取消无写入真机验收 |
| IMAGE-003 | App 缩略图无损缓存不得造成偏色或透明边缘污染 | `management/emoticons.md` | verified | `FilteredThumbnail` v2 无损缓存；120 项 JVM 测试、透明 PNG 的 v1 白块与 v2 透明背景真机对比 |
| RUNTIME-001 | 仓库对象构造不等待写入锁，首屏不得因同步本地阶段触发 ANR | `android/runtime.md` | verified | `EmoticonRepository.withContentLock`、并发构造测试；系统 ANR 栈根因及 CPH2609 保留 1.5 GiB 仓库冷启动回归 |
| SYNC-007 | 所有 JGit 操作后台执行，Git 本地写入和失败不阻塞或破坏 App/QQ 读取 | `git/sync.md`、`android/runtime.md` | verified | `EmoRepoState` 后台校验、`RepositoryLocks` 写入代次、表情/最近使用有效快照；124 项 JVM 测试及 CPH2609 完整同步期间主页读取回归 |
| IMAGE-004 | QQ 面板首帧、网格动画和长按预览不得因解码器、有损缓存、动画降采样或帧合成而异常 | `architecture/qq-panel.md` | verified | `QqPanelFirstFrameCache` v3 `ImageDecoder+sRGB`、网格/动态封面原尺寸解码、长按 1024 px 解码、`preserveImageColors`；131 项 JVM 测试、Lint/Debug 构建，“薯条”网格双帧、长按双帧和松手关闭真机回归 |
| GIT-002 | Android 新 clone 仅保留默认分支最近 5 个提交且不拉标签，远端历史不变 | `git/storage-maintenance.md` | implemented | `JGitRepositoryService.resolveRemoteDefaultBranch`、depth/no-tags clone；JVM bare 远端集成测试通过，Android 新 clone 待真机验收 |
| STORE-004 | 同步成功后按空间阈值自动滚动浅边界并安全 GC，维护失败不影响读取 | `git/storage-maintenance.md`、`git/sync.md` | verified | `GitMaintenanceWorker`、JGit 文件 GC、空间阈值测试；CPH2609 失败保护、1.55 GiB→451 MiB、下一轮同步及 QQ 读取真机回归 |
| UI-025 | 设置页显示仓库空间/历史模式并提供后台立即优化入口 | `git/storage-maintenance.md`、`ui/app.md` | verified | `SettingsScreen`、`EmoRepoState`、维护状态持久化；CPH2609 完整/浅历史、失败/成功状态和手动入口真机验收 |
| HOOK-012 | QQ 聊天图片和表情的大图预览长按抽屉增加“添加到 EmoRepo”，只导入当前显示原图并复用既有确认流程 | `architecture/qq-panel.md` | verified | `QqPreviewImportHook`、`EmoRepoMessageMenuHook`；QQ 9.1.70“洛”中新版图片操作行、旧式表情操作行、图标、原图解析、目标窗、取消无写入及无崩溃真机通过 |
| SYNC-008 | 表情修改采用 10 秒尾沿防抖，运行中同步不被新修改取消，后续修改按代次合并且不被旧轮完成标记清除 | `git/sync.md`、`android/runtime.md` | implemented | `GitSyncScheduler`、`GitSyncWorker`、`ModificationSyncState`、`ModificationSyncStore`；3 项状态/边界 JVM 测试及源码类型检查通过；0.6.3 Dev/Release CI 完整 JVM 测试和生产签名构建通过；Android WorkManager 调度及进程恢复待真机验收 |
| HOOK-013 | QQ 连续添加时目标准备不排在预览下载、导入 IPC 或 Git 写入锁等待之后 | `architecture/qq-panel.md`、`git/sync.md` | implemented | `QqImportTaskQueues`、`EmoRepoMessageMenuHook`、`QqImportTaskQueuesTest`；2 项队列并发测试，连同既有仓库测试共 29 项 JVM 测试通过；真实 JGit STAGE 暂停期间查询约 1 ms，补提交/push 和独立克隆原图字节通过；0.6.3 APK 已签名发布并校验，QQ 真机待验收 |
| OVERLAY-001 | 按应用独立配置接入模式（QQ 关闭/LSPosed/无障碍，微信 关闭/无障碍）及悬浮窗唤起方式（常驻悬浮球/下拉控制中心单次展开），设置页即改即存且首次引导含可选接入向导，QQ 非 LSPosed 模式停用全部 QQ LSPosed 能力 | `architecture/accessibility-overlay.md`、`ui/app.md` | implemented | `AppSettings`、`SettingsStore`、`EmoRepoContentProvider`、`QqLspModeGate`、`AppIntegrationSection`、`OnboardingScreen`、`SettingsScreen`、`AppSettingsTest`；全量 JVM 测试与生产签名构建通过，`pad` 设置页 UI 与 QQ 切无障碍后长按不弹 LSPosed 面板已真机验证，首次向导第 4 步与 QQ 切回 LSPosed 恢复待验证 |
| OVERLAY-002 | 抽离共享表情面板核心供 QQ LSPosed 与 App 无障碍悬浮窗复用，App 进程直读私有仓库与本地缩略图缓存并共用 3–8 列设置 | `architecture/accessibility-overlay.md`、`architecture/overview.md` | verified | `SharedEmoticonPanelController`、`PanelModels`、`PanelFirstFrameCache`、`LocalPanelBackend`、`EmoRepoPanelDialog`；全量 JVM 测试通过，`pad` 微信/QQ 悬浮窗直读 41 包、首帧预加载、薯条 GIF 颜色与最近使用实时更新真机验收通过 |
| OVERLAY-003 | 使用无障碍专属浮层实现仅在目标应用前台显示的贴边悬浮球（默认显示 `😀`，支持自定义 1–2 个文字或 Emoji，内置 Google Noto Color Emoji 统一渲染）与下拉控制中心快捷磁贴单次展开，发送/关闭后按模式收起 | `architecture/accessibility-overlay.md` | implemented | `EmoRepoAccessibilityService`、`FloatingBallOverlay`、`TargetWindowLocator`、`EmoRepoApplication`、`EmoRepoQuickTileService`、`ShadeCollapseActivity`、`AppIntegrationSection`、`AppSettingsTest`、`OverlayCoreTest`；已加固系统临时窗口过滤与顶层应用窗口复核避免发送后悬浮球丢失，JVM 单测已回归，真机（含发送后悬浮球保持与系统下拉磁贴点选）待确认 |
| OVERLAY-004 | QQ 无障碍通过 `FileProvider` 跨应用拖放原地发送静图与 GIF（零相册写入），成功后写 `recent/<deviceId>.csv` 并同步 | `architecture/accessibility-overlay.md` | verified | `DragAndDropSender`、`TargetWindowLocator`、`OverlayCoreTest`；`pad` QQ `9.3.80` `test` 群静图 `643 ms`、GIF `622 ms` 原地发出（GIF 自动播放、零相册写入）并写最近使用触发同步真机通过 |
| OVERLAY-005 | 微信无障碍静态图走临时图片跨应用拖放，GIF 走优化版无障碍截屏校验草稿 + 相册全自动发送真 `[动画表情]`（跳过相册首帧比对、按系统栏 `WindowInsets` 适配平板与挖孔屏手机并支持兜底截屏像素自校准、严格要求回到聊天窗口才判成功、无障碍浮层状态提示条、有草稿即拦截提示），成功后写 `recent/<deviceId>.csv` 并延迟清理临时图 | `architecture/accessibility-overlay.md` | implemented | `WeChatGifAutoSender`、`WeChatVisualDetector`、`OverlayStatusBanner`、`MediaStoreStager`、`DragAndDropSender`、`OverlayCoreTest`；已补充挖孔屏手机系统栏 `WindowInsets` 适配、相册网格顶边像素自校准及严格聊天窗口成功判定；`pad` 既有横竖屏回归已通过，手机真机端到端待验证 |
| DIAG-002 | 全链路自动诊断与调试上报（成功与失败均上报、含完整阶段时间线与完整脱敏错误/崩溃栈；异常实时单条 + 成功批量聚合；编译期通过本地忽略文件与 CI Secrets 注入凭证；设置页默认开启可随时关闭） | `diagnostics/logging.md`、`ui/app.md` | implemented | `TelemetryModels`、`TelemetryQueueStore`、`TelemetryTransport`、`TelemetryCoordinator`、`TelemetryReporter`、`TelemetryCoordinatorTest`、`WeChatGifAutoSender`、`DragAndDropSender`、`EmoRepoAccessibilityService`、`GitSyncExecutor`、`GitMaintenanceWorker`、`EmoRepoContentProvider`、`DiagnosticLogger`、`SettingsScreen`；已配置 GitHub Actions Secrets 与本地忽略配置文件，Cloudflare Workers + D1 实测鉴权/单条/批量入库通过，全量 JVM 单测与生产签名构建通过，手机真机端到端待验证 |
| OVERLAY-006 | QQ 无障碍与微信无障碍各自提供独立的「静图转 GIF 发送」开关（默认关闭），发送前按内容哈希将静态图转为保留透明通道的 `GIF89a` 并本地缓存（不修改仓库原图），让目标应用以表情渲染 | `architecture/accessibility-overlay.md`、`ui/app.md` | verified | `StaticGifEncoder`、`StaticGifSendCache`、`StaticGifEncoderTest`、`AppSettings`、`SettingsStore`、`AppIntegrationSection`、`EmoRepoAccessibilityService`；透明通道与 LZW `GIF89a` 编码/解码 JVM 单测（154 项全绿）通过；`pad` 真机验收：单帧 `GIF89a`（47 KB，首次编码 113 ms、缓存命中 7 ms）在微信群发成 `[动画表情]` 且浅色模式打开为白底表情页、在 QQ 群原地拖放 765 ms 发出且与真多帧 GIF 打开界面完全一致 |
