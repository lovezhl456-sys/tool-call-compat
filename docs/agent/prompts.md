# Tool Call Compat · 给编程助手的提示词

在项目根目录中使用。先让助手读 [AGENTS.md](../../AGENTS.md)，再选择一项。若助手无法访问仓库，先让它列出需要的最少文件和脱敏证据。不要把未执行的检查写成通过。

## 分析一个结果

> 请先读根目录的 `AGENTS.md` 和 `docs/agent/usage.md`。读取 examples/deepseek.sse 与 examples/chat.sse，指出标记所在的数据字段和分片边界。解释两种终态及其权限差异。仅用本地样本，不访问模型。

## 诊断异常

> 请先读根目录的 `AGENTS.md` 和 `docs/agent/code-map.md`。界面已经显示了一部分正文，随后遇到 BlockedText。请找出调用方必须在哪些阶段处理异常、如何中止旧尝试、在什么条件下才能换备用响应。不能假设旧工具未执行。

## 实现并验证

> 请先读根目录的 `AGENTS.md` 和 `docs/agent/development.md`。针对已复现的跨帧标记泄漏，沿解析链路做最小修复。保留正常正文、严格模式和调用方契约，用切分、截断、重复派发三个反例验收。不要改现有样本的预期来绕过问题。

[文档目录](README.md) · [项目约定](../../AGENTS.md) · [项目首页](../../README.md)
