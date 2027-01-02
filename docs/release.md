# 构建发布与 App 内更新

- 状态：`verified`
- 更新：2027-01-02

## CI 构建渠道与固定生产签名

EmoRepo 仅维护 `dev` 与 `release` 两个构建渠道，统一应用 ID `top.e404.emorepo` 与固定生产签名证书（`SHA-256 = 95aea64497d6e79e56a29d77624f876d27e5ad1c7d0fc867932cc7f556268022`），均产出 `universal`、`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` 五个 APK：

- **`dev`（`android-dev.yml`）**：普通分支 push 或手动触发；运行 JVM 单测、构建可调试 APK、生成 `SHA256SUMS` 并上传保留 14 天的 Actions Artifact，不创建 GitHub Release。版本号 `<baseVersion>-dev.<run>.<sha>`，版本码与 `baseVersion` 一致以允许与同版本正式包互相覆盖。
- **`release`（`android-release.yml`）**：仅严格匹配 `v<major>.<minor>.<patch>` 标签（必须指向默认分支提交且与 `version.properties` 一致）触发；运行 JVM 单测、构建不可调试正式包、逐包校验 v2 签名证书、生成 `SHA256SUMS` 与 `release-index.json` 并发布 GitHub Release。版本码公式 `major * 1_000_000 + minor * 1_000 + patch`（`minor/patch < 1000`）。

### 构建基线与 Secrets

- 固定 `compileSdk=36`、`targetSdk=36`、`minSdk=24`、Compose BOM `2026.06.01`、AndroidX Core `1.17.0`。
- **APK 产物命名**：Gradle 模块归档名固定为 `EmoRepo`，本地构建直接产出 `EmoRepo-<abi>-<buildType>.apk`；CI 通过 `.github/scripts/collect-apks.sh` 整理为 `EmoRepo-<versionName>-<abi>.apk`。
- **Release R8 裁剪**：正式构建开启 `isMinifyEnabled = true` 与 `isShrinkResources = true`（配置 `-dontobfuscate` 保留类名与行号以便遥测与诊断日志排查，显式保留 LSPosed 入口、独立 DexKit 扫描器、ByteBuddy 与 `com.android.dx` 动态代理编译链、Coil 3 `ViewTarget`/GIF 解码器、JGit 文本束与传输、Gson/Kotlinx Serialization 模型与 WorkManager Worker），将 APK 体积从约 27 MB 裁剪至约 14 MB。
- **必需签名 Secrets**：`RELEASE_KEYSTORE_BASE64`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`（本地可使用被 `.gitignore` 忽略的 `local-signing.properties`）；缺失或证书指纹不匹配在 Gradle 配置期直接失败。
- **可选遥测 Secrets**：`TELEMETRY_ENDPOINT`、`TELEMETRY_INGEST_KEY`（本地对应 `local-telemetry.properties`），未配置时静默停用上报，不影响第三方源码构建。

## `release-index.json` 更新索引

每个正式 Release 附带 UTF-8 `release-index.json`，稳定匿名地址为：

```text
https://github.com/4o4E/EmoRepo/releases/latest/download/release-index.json
```

固定包含 `schemaVersion=1`、`applicationId`、`channel="release"`、`tag`、`versionName`、`versionCode`、`minimumSdk`、`commit`、`publishedAt`、`releaseUrl`、`signingCertificateSha256` 及按 `universal / arm64-v8a / armeabi-v7a / x86 / x86_64` 排序的 `artifacts[]`（每项含 `abi / fileName / size / sha256 / downloadUrl`）。

## App 内匿名更新流程

- **手动触发**：仅在「软件设置 → 软件更新」点击「检查更新」时请求 GitHub，不做后台轮询或启动弹窗。
- **完全匿名隔离**：检查最新非 draft / 非 prerelease Release 与下载 APK 全程不携带任何 Git Token 或 `Authorization` 头；手动限制重定向目标为 HTTPS，不将签名临时 URL 写入日志。
- **多重校验**：
  1. 校验索引 `schemaVersion / applicationId / channel / versionCode / signingCertificateSha256`；
  2. 按 `Build.SUPPORTED_ABIS` 顺序匹配专用 ABI，否则回退 `universal`；
  3. 流式写入 `cache/updates/*.part`（上限 256 MiB），校验精确字节数与 SHA-256 后原子改名为 `.apk`；
  4. 用 `PackageManager` 校验 APK 包名与签名证书必须等于编译期固化的生产证书摘要，且当前已安装 App 也须为同一生产签名（绝不建议用户卸载以防丢失私有仓库）；
  5. 检查 `canRequestPackageInstalls()` 后通过非导出 `FileProvider` 临时只读 URI 调起系统 `ACTION_INSTALL_PACKAGE` 确认页。

## 正式版本发布记录

| 版本 | VersionCode | 标签提交 | Release CI Run | 核心交付与验收摘要 |
|---|---:|---|---|---|
| `v0.10.5` | 10005 | `c7ab0e9` | `53291419332` | 共享表情面板改为底部无胶囊深色渐变底栏、宽扁大抓手与约 `104 dp` 超大波峰快选、图标行 1:1 物理惯性横滑（含阻尼回弹与中途刹停）、轻点切包震动、平时选中图标约 1.3 倍放大高亮居中，以及列表右侧可拖动纵向滑动条与双向联动（包内滚动不微调底栏）；新增独立开关「按常用度排序表情包」（折叠包保持置底，不改写根索引）；设置主页拆分面板设置与 QQ / 微信平台页；修复无障碍节点与线程泄漏、新增无障碍三态故障识别、忽略电池优化引导与 Android 11+ 系统进程退出原因诊断（[#3](https://github.com/4o4E/EmoRepo/issues/3)）。226 项全量 JVM 单测与 Release CI 通过，匿名更新索引与五种 ABI 公开 APK 的版本、摘要和生产签名核验通过（`arm64-v8a` 14.05 MiB）。真机复测待跟进 |
| `v0.10.4` | 10004 | `85464a5` | `53120817322` | 全屏预览中点击图下的表情名进入编辑，失焦保存，失败时保留预览和草稿。QQ LSPosed 增加默认关闭的表情名消息预览开关。215 项 JVM 单测与 Release CI 通过，匿名更新索引与五种 ABI 的公开 APK 版本、摘要和生产签名核验通过（`arm64-v8a` 14.04 MiB）。新交互和 QQ 会话列表待真机验收 |
| `v0.10.3` | 10003 | `0922f29` | `52959480165` | 共享表情面板顶部常驻搜索框，在原列表按包筛选并同步底部快选栏。收起键盘保留结果，清空恢复完整列表。204 项 JVM 测试及 Release CI 通过，匿名更新索引与五种 ABI 的公开 APK 版本、摘要和生产签名核验通过（`arm64-v8a` 14.03 MiB） |
| `v0.10.2` | 10002 | `a098cda` | `52944493277` | 恢复 QQ 聊天图片和表情预览长按抽屉的「表情仓」，入口放在操作行首位。按宿主结构识别菜单，切图后绑定当前图片。203 项 JVM 测试和 Release CI 通过，匿名更新索引与五种 ABI 的公开 APK 版本、摘要和生产签名核验通过（`arm64-v8a` 14.03 MiB） |
| `v0.10.1` | 10001 | `3f825cb` | `52927689749` | 迁移 v3 仓库残留的旧使用统计，保留已登记的同名表情包和链接；中文导入反馈区分本机保存、提交和远端同步状态，批量导入保留已完成的结果；本地提交只暂存变更文件。203 项 JVM 测试及发布 CI 通过。手机 QQ LSPosed 试用包单张导入用时 456 毫秒，本地提交 392 毫秒，远端推送成功。匿名更新索引与五个 APK 的版本、摘要及生产签名已核验（`arm64-v8a` 14.03 MiB） |
| `v0.10.0` | 10000 | `a007a16` | `52913731125` | 仓库协议 v3 将版本与使用记录迁移至 `__emorepo_` 路径，保留 v1 表情包及试用版 v2 的已有统计，以最后使用时间补齐缺失历史；新增常用度排序、表情命名与搜索、QQ 双模式输入联想及设置页跟手侧滑；表情修改与 QQ 机器人收录统一立刻本地提交、10 秒防抖推送和系统失败通知。193 项 JVM 单测、`pad` v2 覆盖升级与 QQ 常用面板验收通过；GitHub Release 的匿名更新索引和 5 个 APK 的版本、摘要与生产签名核验通过（`arm64-v8a` 14.02 MiB） |
| `v0.9.1` | 9001 | `6b23e2e` | `52804814242` | 开启 Release R8 代码与资源裁剪（保留行号不混淆，补全 LSPosed/DexKit/ByteBuddy+`com.android.dx`/Coil 3 `ViewTarget`+GIF/JGit/WorkManager/Serialization 保留规则），`arm64-v8a` 安装包由 `26.67 MiB` 压降至 `13.93 MiB`，Gradle 本地产物名统一改为 `EmoRepo`；新增无障碍聊天界面识别（QQ 节点底栏精准显隐，微信 8.0.x 屏蔽节点树时采用窗口维度零截屏方案 A）；移除旧横滑底栏与开关统一居中悬浮波浪胶囊，修复 R8 合并 `ViewTarget` 导致面板 GIF 停帧与长按预览空白；QQ 长按菜单与大图预览抽屉入口文案改为「表情仓」防截断；包内多选「移动到」弹窗支持圆角封面、折叠置底与窗内直接新建表情包移入；修复底部提示卡片长期残留、无修改点完成误触保存及文案显示剩余总数问题；全量 JVM 单测、`pad` 真机验收及匿名 `release-index.json` 五包签名校验全部通过 |
| `v0.9.0` | 9000 | `febd63a` | `52791144653` | 全面重构主页表情包列表（纯封面大圆角网格、居中白字重黑色阴影与长文本自动缩字、折叠包置底并特殊标记、右上角新建与编辑）、包内表情列表（零内边距圆角底衬、整卡波纹多选、长按主体拖动排序、长按角标连续拖选与底部操作栏）、全屏预览（同窗口顶层覆盖层零干扰底层 GIF、原位实体放大/缩小与黑底渐变、100 ms 疾速双击与单击关闭、右上角三点与大图标底部操作抽屉、导出返回 GIF 续播）；全应用切换官方 Material 3 扩展图标并改为实底侧滑导航与空栈守卫防黑屏；设置页列数与底栏快选滑动条宽度改外置拖动条、空间优化二次确认、QQ/微信非无障碍项置灰展示；平板/宽屏（≥720 dp）主页与设置页自动左右分栏、共享面板统一限宽 560 dp 居中并升级零内边距圆角底衬、16.5 sp 分组包名与纯图标底栏；全量 JVM 单测、手机与 `pad` 真机验收及匿名 `release-index.json` 五包签名校验全部通过 |
| `v0.8.2` | 8002 | `cfd74f3` | `52754436929` | 重构共享表情面板拖动快选为「居中悬浮视差波浪预览条」（开启后隐藏传统底部横滑栏，底部正中仅保留不偏惯用手的圆角悬浮胶囊，设置入口移至面板右上角线性齿轮按钮；胶囊本体固定居中不动，槽位按 `packId` 稳定复用零重建，多包几何闭环视差流过并叠加连续余弦波峰缩放、无边框上浮、相邻柔和让位、圆角裁切与折叠包灰罩；平时态支持轻点切换与列表滚动跟随，松手平滑回落保位）；修复表情包列表滚动与切包时顶部露出上一套表情底边及 72% 抽屉态可视高度/尾部补白错算问题；全量 JVM 单测、`pad` 真机、用户主力大仓库真机复测及匿名 `release-index.json` 五包签名校验全部通过 |
| `v0.8.1` | 8001 | `3c2e294` | `52736738502` | 按 Material You / FlClash 分组圆角列表重构设置页（全弹窗输入、零保存按钮自动保存、按逻辑分层为设置主页及 QQ 接入、微信接入、QQ 官方机器人收录、机器人高级设置子页）；重写共享表情面板底栏拖动选包为预分配固定槽位与纯 GPU 变换渲染以消除切换卡顿，改为单手紧凑映射区间、悬浮于表情列表上方并跟随手指 X 位置、高亮无边框更大更高、移除左右数量徽标且松手保留位置；166 项 JVM 单测、`:app:assembleRelease`、`pad` 真机界面与拖动验收及匿名 `release-index.json` 五包签名校验全部通过 |
| `v0.8.0` | 8000 | `6af7641` | `52731288346` | 新增 QQ 官方机器人私聊收录（Node 伴生脚本 `scripts/qqbot/` + Android 纯 Kotlin 内置双保活模块，关闭零开销、Keystore 加密、一次性内存配对码、无感防抖与三方冲突合并）及共享表情面板底栏拖动快选（相对位置映射、Dock 鱼眼缩放、折叠包灰罩与自动展开、触觉振动反馈、底栏手势优先截停惯性滚动）；165 项 JVM 单测、11 项 Node 单测、`pad` 真机验收与匿名 `release-index.json` 五包签名校验全部通过 |
| `v0.7.3` | 7003 | `9ba42cf` | `52544607183` | 手机微信新版底部弹层相册 `LocalMediaPickerUI` 适配与深浅色像素顶边自校准、勾选后发前防误关守卫、QQ 升级冷扫描后向已开页面幂等补绑长按入口（156 项单测与一加 `CPH2653` 整屏截图离线回归通过，手机实机待复测） |
| `v0.7.2` | 7002 | `15d12ec` | `52508759061` | QQ/微信无障碍独立「静图转 GIF 发送」开关与透明 `GIF89a` 本地缓存（`pad` 真机验收通过）、拖放锚点首帧绘制等待与重试加固、QQ `9.3.85` 符号定位修复、Manifest 包可见性补全（154 项单测通过） |
| `v0.7.1` | 7001 | `0892f60` | `52488932805` | QQ 悬浮球发送后稳定性修复、手机微信相册 `WindowInsets` 适配与像素自校准/严格终态校验、全链路脱敏遥测与 CI Secrets 注入（151 项单测通过） |
| `v0.7.0` | 7000 | `329b218` | `52470070293` | QQ/微信无障碍悬浮窗模式、共享表情面板、Google Noto Color Emoji 自定义悬浮球、四步新手引导与空库导入提示（`pad` 全流程真机验收通过） |
| `v0.6.4` | 6004 | `2d2cbef` | `45768473169` | 表情批量跨包移动草稿编辑、主页列表/平铺长按拖动排序 |
| `v0.6.3` | 6003 | `6da9a00` | `38036441407` | 表情修改 10 秒尾沿防抖与运行中同步代次合并、QQ 连续添加任务队列隔离 |
| `v0.6.0–0.6.2` | 6000–6002 | `f82efc9`..`f1677da` | `33588717961`..`33627983636` | Android 新克隆 `depth=5` 浅历史、空间阈值安全 GC、QQ 大图预览导入抽屉 |
| `v0.1.0–0.5.2` | 1000–5002 | `35eb4ba`..`0.5.2` | `33035704550`.. | 基础 Git 仓库管理、独立 QQ LSPosed 面板与导入、固定生产签名、匿名 App 内更新、无损缩略图与首帧 v3 色彩修复 |
