# 架构与运行时

- 状态：`confirmed`
- 更新：2026-12-31

## 范围与目标

EmoRepo（`top.e404.emorepo`）是一个以跨端同步为目标的 Git 表情仓库客户端，管理保持 `lite-tools` 表情目录语义的单个 Git 仓库，并提供：

- **Android App 管理端**：表情包与表情的导入、排序、折叠、跨包移动、预览、导出与 JGit 同步。
- **Android QQ 接入**：支持 `LSPosed Hook`（独立动态符号定位，长按原生表情按钮展开面板、聊天图片与大图预览“添加到 EmoRepo”）或 `无障碍悬浮窗`（切换后实时停用全部 QQ LSPosed 入口）。
- **Android 微信接入**：支持 `无障碍悬浮窗`（共享表情面板，静图拖放直发、GIF 全自动发成 `[动画表情]`，可选静图转 GIF）。

### 明确非目标

- 不支持 TIM、QQ 国际版或通用动作录制引擎。
- 不在无障碍模式下提供反向抓取宿主缓存或系统分享导入入口。
- 不读取、迁移或双写旧 `index.json`；不提供 pull-only 或 Wi-Fi-only 同步模式；首版不实现 SSH。

### 开发约束

- 业务代码与 QQ Hook 适配代码均使用 Kotlin 与 Gradle Kotlin DSL（运行时动态生成类仅用于实现 QQ 菜单抽象类）。
- 未在文档确认的用户可观察行为不得实现。

## 进程与组件边界

EmoRepo 涉及 App 主进程与 QQ 进程（仅 QQ 启用 LSPosed 模式时）：

```mermaid
flowchart LR
    subgraph AppProc["EmoRepo App 进程"]
        UI["管理 UI 与设置"]
        Repo["App 私有 Git 仓库 / JGit / JSONL / CSV"]
        PanelCore["共享表情面板核心"]
        A11y["无障碍服务 / 悬浮球 / 快捷磁贴 / 发送引擎"]
    end
    subgraph QqProc["QQ 进程（LSPosed 模式）"]
        QqHook["LSPosed 入口与 QQ 原生发送/导入适配"]
    end
    Repo --> UI
    Repo --> PanelCore
    A11y --> PanelCore
    Repo <-->|"受控 ContentProvider IPC"| QqHook
```

当前使用单个 `app` Gradle 模块，按职责分包：

- `protocol`：JSONL、CSV 和仓库约束（不依赖 Android UI、QQ 类或无障碍服务）。
- `repository`：私有仓库访问、原子读写与事务一致性。
- `git`：JGit 封装、同步编排、冲突合并与本地浅历史维护。
- `ipc`：向 QQ 进程提供受控读写、导入和模式配置。
- `panel`：QQ LSPosed 与 App 无障碍悬浮窗共享的表情面板核心（只依赖抽象数据源与发送端口）。
- `overlay`：无障碍服务、悬浮球、快捷磁贴、QQ/微信发送引擎与静图转 GIF 缓存。
- `qqbot`：默认关闭的内置 QQ 官方机器人私聊收录模块（OkHttp OpenAPI v2 + WebSocket、一次性内存配对码、双保活宿主，复用统一立刻本地提交与 10 秒防抖推送流水线）。
- `experiment`：独立 LSPosed 入口和 QQ 版本动态符号适配。
- `diagnostics`：脱敏本地轮转日志、诊断 ZIP 导出与全链路远端遥测上报。
- `ui`：Compose Material 3 管理界面与设置。

### 依赖方向

- UI 调用应用服务，不直接调用 JGit；同步编排依赖自有 Git 接口，不向上传播 JGit 类型。
- QQ 适配只通过 IPC 访问数据和 QQ 模式配置，不运行 JGit，不直接访问 App 私有路径。
- 无障碍悬浮窗运行在 App 进程内，直读私有仓库与本地缓存，不经过跨进程 IPC。

## Android 存储与进程访问

### 私有存储

- 默认仓库位于 `<filesDir>/repository/`，不申请公共存储权限；导入和导出通过系统文件选择器完成。
- 预览转发与 QQ 无障碍拖放通过只读 `FileProvider` 临时 URI 授权单个文件，不暴露仓库目录路径。
- Git 凭据存储在 Android Keystore，不进入仓库目录；私有仓库、配置和凭据全部排除在 Android 云备份和设备迁移之外。
- 卸载会删除私有仓库；存在未推送提交时的卸载前提示 UI 待确认。

### 受控 `ContentProvider` IPC（面向 QQ 进程）

- **调用方校验**：每次调用必须校验 `Binder.getCallingUid()` 对应包名，只允许 EmoRepo 自身和受支持 QQ 包，并对 QQ 包校验签名证书摘要。
- **查询（`query`）**：分页返回表情包（含只读虚拟包「常用表情」「最近添加」与可写标记）、表情元数据（含 `label` 与按排序开关计算的展示顺序）、面板列数、底栏滑动条宽度、QQ 接入模式及「输入联想表情」开关。
- **读图（`openFile`）**：只读返回原图 `ParcelFileDescriptor`。
- **受控写调用（`call`）**：
  - `record_use`：QQ 发送成功后写本设备最近使用（以及开启「记录使用明细」时写入 `__emorepo_usage/<device-id>.jsonl`）并调度同步。
  - `import_item` / `import_items`：接收最多 50 个原图文件描述符，按 64 MiB 单文件 / 256 MiB 批次逐项有界读取导入，成功后发布仓库变更通知并调度同步。
  - `get_qq_locator_cache` / `put_qq_locator_cache`：按规则版本、QQ 版本码和 APK 指纹读写符号定位缓存。
  - `append_diagnostic_log`：限流接收 QQ 进程脱敏诊断日志并由主进程统一落盘/上报。
- **非阻塞读保证**：仓库对象构造与 Provider 只读查询不获取仓库写入锁、不执行 JGit 打开或事务恢复；Git 本地写入或网络等待期间只读路径回退到最近一次有效快照，防止主线程 ANR 或 IPC 超时。

## 后台同步调度

- 立即同步与带延迟的使用记录同步使用唯一 `OneTimeWorkRequest`；独立远端轮询使用唯一 `PeriodicWorkRequest`（默认 30 分钟，可关闭，开启时不低于 Android 15 分钟下限）。
- 任务要求网络可用，不区分 Wi-Fi 与移动数据；仓库级互斥、恢复与幂等由 [`git-sync.md`](git-sync.md) 保证。
- 修改触发的防抖到期时间、修改代次与成功同步代次保存在 App 私有配置（不进入 Git），进程被杀后由后续任务与下次启动同步继续完成上传。
