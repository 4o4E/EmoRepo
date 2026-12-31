# 文档索引

本文档集是 EmoRepo 行为的权威来源，采用扁平单层结构（1 文件对应 1 子系统）。根 [`README.md`](../README.md) 只做项目入口，不重复协议和算法细节。

## 文档列表

1. [`architecture.md`](architecture.md)：产品范围、进程与模块边界、Android 私有存储、受控 `ContentProvider` IPC 与后台调度。
2. [`protocol.md`](protocol.md)：仓库目录、`__emorepo_version.json` 协议版本与自动升级、根目录与包内 `index.jsonl`（含单张表情 `label`）、设备最近使用 CSV 与使用明细/月度聚合统计协议。
3. [`git-sync.md`](git-sync.md)：HTTPS 认证、双锁隔离、立刻本地提交与 10 秒防抖推送、固定 commit SHA 推送、三方冲突合并、失败系统通知与本地浅历史空间维护。
4. [`app-ui.md`](app-ui.md)：Compose Material 3 页面导航、四步引导、表情管理与草稿编辑、全屏预览、无损缩略图缓存与原子持久化。
5. [`qq-lsposed.md`](qq-lsposed.md)：独立 QQ LSPosed 动态符号定位、共享表情面板渲染、原文件与首帧缓存、表情发送与反向导入。
6. [`accessibility-overlay.md`](accessibility-overlay.md)：QQ / 微信无障碍悬浮窗、悬浮球与快捷磁贴、自动发送引擎及静图转 GIF 缓存。
7. [`diagnostics.md`](diagnostics.md)：本地脱敏轮转日志、诊断 ZIP 导出与跨端统一全链路遥测事件协议。
8. [`release.md`](release.md)：`dev` / `release` CI 构建、固定生产签名、`release-index.json`、匿名 App 内更新与版本发布记录。
9. [`cross-platform-patterns.md`](cross-platform-patterns.md)：跨平台通用工程规范（宿主端口解耦、单帧透明 `GIF89a`、GUI 自动化原则、Hook 防漂移与开源发布约定）。
10. [`qq-bot.md`](qq-bot.md)：面向无障碍用户的 Android App 内置 QQ 官方机器人私聊收录模块（一次性内存配对码、双保活宿主、立刻提交与统一防抖推送）。
11. [`traceability.md`](traceability.md)：当前有效需求的文档权威与实现/验收追踪表。

## 状态含义

- `draft`：内容未完成。
- `needs-confirmation`：方案完整但含待确认行为，不可实现。
- `confirmed`：用户已确认，可以实施。
- `implemented`：代码与单元测试已完成，真机验收待补齐。
- `verified`：已通过对应单元测试与真机/线上验收。

## 当前待确认 / 待跟进

- 存在未推送提交时的卸载前提示与系统通知 UI（待实现前确认）。
- 手机微信新版 `LocalMediaPickerUI` 与 QQ 升级冷扫描补绑待手机真机复测验收。
