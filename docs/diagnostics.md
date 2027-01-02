# 诊断日志与全链路遥测协议

- 状态：`confirmed`
- 更新：2027-01-02

## 本地结构化日志与脱敏导出

- **覆盖范围**：App 主进程、WorkManager 同步/维护、仓库管理、ContentProvider IPC、无障碍发送引擎与 QQ Hook 写入同一套脱敏结构化日志；QQ 进程日志经受控 Provider（按时间窗限流）回传主进程统一落盘。Android 11+ 启动时额外采集并按时间戳去重记录一次上次进程的系统退出原因（`ApplicationExitInfo` 原因分类、退出状态、内存占用与脱敏描述），用于区分后台冻结/省电强杀、内存回收、ANR 或 Native 崩溃。
- **文件与轮转**：位于 App 私有目录 `files/logs/emorepo.log`（不进入 Git 仓库），UTF-8 JSONL 格式，单文件满 2 MiB 轮转，保留当前文件 + 4 个历史文件（总量 ≤ 10 MiB）；串行写入并立即刷新，文件异常回退 `logcat` 不中断主业务。
- **脱敏铁律**：严禁记录聊天内容、消息正文、联系人、群号/群名、账号/会话标识、Git Token、认证头、作者邮箱、图片字节、截屏图像或外部 URI；远端 URL 仅保留脱敏后的 HTTPS 地址，异常堆栈写入前按当前 Token 与常见凭据形式二次脱敏。
- **手动导出 ZIP**：设置页通过系统文件创建器导出 `EmoRepo-diagnostics-<时间>.zip`（含日志快照与基础设备/仓库状态 `diagnostics.json`，不含设置 XML、Token、索引、图片或最近使用）。

## 全链路自动诊断与调试上报（跨端统一协议）

所有端（Android 及未来其他客户端）共用同一套轻量 HTTPS 接收端（`POST /v1/reports`，当前部署在 Cloudflare Workers + D1），**成功与失败均上报**开发调试数据。

### 凭证隔离与配置注入

- **权限分离**：客户端仅内置只写凭证（请求头 `X-EmoRepo-Key`），不可读取历史数据；查询接口（`GET /v1/reports`）仅在服务端显式配置独立 `ADMIN_READ_KEY`（请求头 `X-Admin-Key`）时开启。
- **安全注入**：本地通过被 `.gitignore` 忽略的 `local-telemetry.properties`（模板见 `local-telemetry.properties.example`）、CI 通过仓库 Secrets（`TELEMETRY_ENDPOINT`、`TELEMETRY_INGEST_KEY`）在编译期写入 `BuildConfig`，绝不提交明文 Key；未配置时自动静默停用并隐藏设置页开关。
- **用户开关**：设置页「诊断」卡片提供「自动上报诊断与调试数据」开关，**默认开启**、切换即生效，关闭后停止新事件入队与发送，不影响本地日志与手动导出。

### 统一事件 JSON 契约

单条事件直接提交 JSON 对象；批量上报使用 `{"events": [...]}`（单批上限 50 条、总请求体上限 128 KiB）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `timestamp` | `string` | ISO-8601 UTC 客户端发生时间 |
| `installId` | `string` | 卸载即重置的随机匿名安装 ID，用于串联同一设备连续事件 |
| `category` | `string` | `overlay_send` / `qq_hook` / `git_sync` / `crash` / `app_error` |
| `outcome` | `string` | `success` / `fallback_success` / `failure` |
| `channel` | `string` | 如 `wechat_gif_gallery`、`wechat_drag`、`qq_drag`、`qq_lsposed_*`、`git_sync`、`git_clone`、`git_maintenance`、`uncaught_exception` |
| `app` | `object` | `{ versionName, versionCode, debuggable, platform? }` |
| `device` | `object` | 系统版本、厂商、型号、CPU 架构 |
| `target` | `object?` | 目标宿主包名与版本号（Manifest 声明 `<queries>` 确保 Android 11+ 可准确读取微信/QQ 版本） |
| `totalMs` | `number?` | 端到端总耗时（毫秒） |
| `stages` | `array` | 按顺序记录各阶段 `{ name, outcome, durationMs, offsetMs, detail }` |
| `context` | `map` | 脱敏调试参数（窗口边界、屏幕密度、`WindowInsets`、缓存命中、视觉坐标、自校准顶边、脱敏远端域名等） |
| `error` | `object?` | `{ code, type, message, causeChain[], stackTrace }`（脱敏后保留完整 cause 链与最多 16,000 字符堆栈） |

### 分层上报与队列容错

- **异常实时 + 成功批量**：
  - `outcome = failure`、`category = crash` 或触发兜底校准的 `fallback_success` 入队后**立即触发上报**；
  - 普通 `success` 事件写入持久化本地队列 `files/logs/telemetry_queue.jsonl`（上限 200 条、单条上限 96 KiB，超限堆栈自动裁短不静默丢弃；队列满时优先淘汰最旧的普通成功事件保全失败/崩溃现场），满足「满 20 条」「距上次成功满 10 分钟」「App 切入后台」或「被实时异常事件顺带刷盘」任一条件时打包发送。
- **崩溃可靠补发**：未捕获异常发生瞬间同步落盘本地队列（毫秒级不阻塞崩溃进程），下次 App 启动或无障碍服务重启时立刻补发。
- **网络与毒丸容错**：并发刷盘收尾若有新高优事件入队自动补排一次；`400`/`413` 丢弃毒丸批次避免阻塞，`5xx`/断网退避 30 秒重试。
