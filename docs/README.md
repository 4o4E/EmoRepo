# 文档索引

本文档集是 EmoRepo 行为的权威来源。根 `README.md` 只做项目入口，不重复协议和算法。

## 阅读顺序

1. [`scope.md`](scope.md)：范围和非目标。
2. [`architecture/overview.md`](architecture/overview.md)：组件边界和进程关系。
3. [`protocol/repository.md`](protocol/repository.md)：仓库目录。
4. [`protocol/root-index-jsonl.md`](protocol/root-index-jsonl.md)：表情包顺序。
5. [`protocol/index-jsonl.md`](protocol/index-jsonl.md)：表情索引。
6. [`protocol/recent-csv.md`](protocol/recent-csv.md)：最近使用记录。
7. [`git/sync.md`](git/sync.md)：触发器和同步流水线。
8. [`git/conflicts.md`](git/conflicts.md)：自动冲突处理。
9. [`architecture/qaux-integration.md`](architecture/qaux-integration.md)：QAux 加载和 Provider 边界。
10. [`android/runtime.md`](android/runtime.md)：私有存储、IPC 和后台任务。
11. [`ui/app.md`](ui/app.md)：App 页面和状态。
12. [`management/emoticons.md`](management/emoticons.md)：表情管理操作。
13. [`management/persistence.md`](management/persistence.md)：管理写入和中断恢复。
14. [`release/ci-and-updates.md`](release/ci-and-updates.md)：CI 渠道、签名、标签发布和更新索引。
15. [`traceability.md`](traceability.md)：确认和实现状态。
16. [`experiments/standalone-lsposed.md`](experiments/standalone-lsposed.md)：独立 Hook QQ 的隔离能力验证。
17. [`decisions/0005-standalone-lsposed.md`](decisions/0005-standalone-lsposed.md)：独立 LSPosed QQ 适配决策。
18. [`architecture/qq-panel.md`](architecture/qq-panel.md)：QQ 长按入口、EmoRepo 面板、发送和导入闭环。
19. [`diagnostics/logging.md`](diagnostics/logging.md)：文件日志、脱敏、轮转、同步恢复和导出诊断包。
20. [`release/in-app-updates.md`](release/in-app-updates.md)：App 内检查、下载、校验和安装 GitHub Release。
21. [`git/storage-maintenance.md`](git/storage-maintenance.md)：Android 本地浅克隆、空间阈值和安全 GC。
22. [`architecture/accessibility-overlay.md`](architecture/accessibility-overlay.md)：QQ 与微信无障碍悬浮窗、按应用模式、控制中心磁贴与全自动发送。
23. [`architecture/cross-platform-patterns.md`](architecture/cross-platform-patterns.md)：跨平台通用工程规范（共享面板解耦、单帧透明 GIF89a 表情转换、GUI 自动化投递、Hook 防漂移、统一遥测协议与开源发布约定）。

## 状态

- `draft`：内容未完成。
- `needs-confirmation`：方案完整，但含待用户确认的行为；不可实现。
- `confirmed`：用户已确认，可以实现。
- `implemented`：已有实现，验证尚未完成。
- `verified`：对应验收已通过。

## 当前需要确认

核心协议、单仓库、Git 认证、同步、冲突、IPC 和 App UI 基线已确认。尚未确认的内容只阻塞对应功能：

- 系统通知和卸载前警告的具体 UI。
