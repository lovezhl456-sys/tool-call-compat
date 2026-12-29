# Tool Call Compat · 源码地图

**先确定调用方给的输入。** 原始 SSE 字节流用 `readSse`。上游已经按事件分帧时，对每个数据段调用 `acceptData`，最后 `finish`。非流式响应才用 `readJson`。同一次尝试不要混用接口。

收到 `TEXT` 时已显示的增量无需重复追加。收到 `REVIEW` 时查看候选及异常提示。收到 `NATIVE` 才进入宿主的授权和参数检查。保留 Chat 调用 ID 和 Responses 的 `call_id` 区别，避免把输出项 ID 当作工具回执 ID。

## 从问题定位文件

| 现象 | 先读实现 | 核对用例 |
| --- | --- | --- |
| 半帧、断流、终态不完整 | [Sse](../../src/main/java/dev/toolcall/compat/Sse.java) → [ToolCallStream](../../src/main/java/dev/toolcall/compat/ToolCallStream.java) | [ProtocolTest](../../src/test/java/dev/toolcall/compat/ProtocolTest.java) |
| 方舟推理密文缺失、Seed XML 混入正文 | [ChatContent](../../src/main/java/dev/toolcall/compat/ChatContent.java)、[ResponseItem](../../src/main/java/dev/toolcall/compat/ResponseItem.java)、[XmlCapture](../../src/main/java/dev/toolcall/compat/XmlCapture.java) | [方舟事件](../../src/test/java/dev/toolcall/compat/ArkStreamTest.java) · [Seed XML](../../src/test/java/dev/toolcall/compat/SeedXmlTest.java) · [语料回放](../../src/test/java/dev/toolcall/compat/SeedCorpusTest.java) |
| Chat 名称片段重复、合并后工具名错误 | [ChatToolName](../../src/main/java/dev/toolcall/compat/ChatToolName.java) → [CallContext](../../src/main/java/dev/toolcall/compat/CallContext.java) | [ToolNameTest](../../src/test/java/dev/toolcall/compat/chat/ToolNameTest.java) |
| 调用序号或 ID 对不上 | [ChatFrames](../../src/main/java/dev/toolcall/compat/ChatFrames.java) 与 [ResponseFrames](../../src/main/java/dev/toolcall/compat/ResponseFrames.java) 分协议读 | [ResponsesTest](../../src/test/java/dev/toolcall/compat/ResponsesTest.java) · [ChatPartsTest](../../src/test/java/dev/toolcall/compat/ChatPartsTest.java) |
| 标记穿透到正文，或示例被误拦 | [ToolMarkers](../../src/main/java/dev/toolcall/compat/ToolMarkers.java) → [ContentFilter](../../src/main/java/dev/toolcall/compat/ContentFilter.java) → [XmlCapture](../../src/main/java/dev/toolcall/compat/XmlCapture.java) | [ContentTest](../../src/test/java/dev/toolcall/compat/ContentTest.java) · [GuardedTest](../../src/test/java/dev/toolcall/compat/GuardedTest.java) |
| 参数定义被拒、条件不满足或预算耗尽 | [SchemaDefinition](../../src/main/java/dev/toolcall/compat/SchemaDefinition.java) → [DispatchSchema](../../src/main/java/dev/toolcall/compat/DispatchSchema.java) | [DispatchSchemaTest](../../src/test/java/dev/toolcall/compat/DispatchSchemaTest.java) · [DispatchConditionsTest](../../src/test/java/dev/toolcall/compat/DispatchConditionsTest.java) |
| 工具参数合法但业务对象不符 | [ArgumentChecks](../../src/main/java/dev/toolcall/compat/ArgumentChecks.java) → [DispatchChecks](../../src/main/java/dev/toolcall/compat/DispatchChecks.java) | [派发测试](../../src/test/java/dev/toolcall/compat/DispatchChecksTest.java) |

一次尝试只使用一个解析器。正文中识别出的候选不得自动执行，原生调用仍须整批校验授权、参数、对象和幂等性。不要输出原始推理、敏感工具参数或密钥。

[上手示例](usage.md) · [开发与验证](development.md)

[文档目录](README.md) · [项目约定](../../AGENTS.md) · [项目首页](../../README.md)
