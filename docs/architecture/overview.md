# 架构

- 状态：`confirmed`
- 更新：2026-12-28

## 进程

EmoRepo 涉及 EmoRepo App 进程和 QQ 进程（仅 QQ 启用 LSPosed Hook 时）：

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

- QQ 进程在 LSPosed 模式下运行在 QQ UID 下，必须通过 Android 受控 `ContentProvider` IPC 从 EmoRepo App 查询和修改仓库。
- 无障碍与悬浮窗模式运行在 EmoRepo App 自己进程内，直接读取私有仓库与本地缩略图缓存，不经跨进程 IPC，也不复制原文件缓存。

## 组件边界

使用单个 `app` Gradle 模块，代码按职责分包：

```text
top.e404.emorepo
├── protocol     # JSONL、CSV 和仓库约束
├── repository   # 私有仓库访问
├── git          # JGit 封装和同步编排
├── ipc          # 向 QQ 进程提供受控读写和模式配置
├── panel        # QQ LSPosed 与 App 无障碍悬浮窗共享的表情面板核心
├── overlay      # 无障碍服务、悬浮球、快捷磁贴与 QQ/微信自动发送引擎
├── experiment   # 独立 LSPosed 入口和 QQ 版本适配
└── ui           # App 管理界面与设置
```

只有出现独立发布、不同平台依赖或明显构建收益时，才把包拆为 Gradle 模块；拆分前需要更新本文档。

## 依赖方向

- UI 调用应用服务，不直接调用 JGit。
- 同步编排依赖项目自己的 Git 接口，JGit 只存在于实现层。
- 共享面板核心只依赖抽象的数据源和发送端口，不耦合 QQ 内部类或无障碍服务实现。
- QQ 适配只通过 IPC 访问数据和 QQ 模式配置，不运行 JGit，不直接访问 App 私有路径。
- 协议解析不依赖 Android UI、QQ 类或无障碍服务。

## IPC

使用导出的受控 `ContentProvider`：`query` 返回面板配置（含列数与 QQ 接入模式）和分页元数据，`openFile` 返回图片文件描述符，`call` 提交导入和使用记录；Provider 必须校验调用 UID 对应受支持 QQ 包及签名。成功修改先完成本地仓库事务，再由 App 调度 Git 同步。
