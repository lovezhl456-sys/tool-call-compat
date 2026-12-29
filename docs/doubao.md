# 豆包与 Seed 的函数调用

0.5.0 · 2026-12-29 · 只处理响应，不发送请求。下列结论来自协议、公开代码和离线回放。没有逐个直连豆包商业型号。

## 方舟托管模型

优先使用[方舟 Function Calling](https://docs.volcengine.com/docs/ark/function-calling?lang=zh) 的原生字段。按所用接口选择协议，解析器无需配置具体模型 ID。

| 输入 | 如何处理 |
|---|---|
| Chat Completions | 选择 `Protocol.CHAT`。按调用序号合并参数增量，要求完成原因和流终态，回填使用 `tool_calls[].id`。非流式直接用 `readJson`。 |
| Responses | 选择 `Protocol.RESPONSES`。按 `output_index` 和输出项身份核对快照，等到整轮 `response.completed`，回填使用 `call_id`。 |
| 续传 | 只在受控的本轮上下文中读取 `responseJson()`。保留原生工具数组和推理字段。宿主负责组装下一轮请求和工具回执。 |
| 正文混入工具标记 | 用于播报时优先选 `guarded`，命中即丢弃本次尝试。已发出的普通前缀不能撤回。需要保留候选时使用兼容构造器并登记本轮允许的工具。 |

[方舟 Chat 文档](https://docs.volcengine.com/docs/ark/chat-api?lang=zh)给出了单独返回完整密文的方式。[火山引擎 Java SDK](https://github.com/volcengine/ark-runtime-java/blob/78cebc14fcd44c55a4db814f90cc72e8187bcf1d/src/main/java/com/volcengine/ark/runtime/models/chat/ChatCompletionStreamResponseDelta.java#L46-L56)分别定义推理、密文和原生工具调用。[Eino 的 Ark v2 用例](https://github.com/cloudwego/eino-ext/blob/03db0f5c5bdf69f798db7ca6418fa499cf86a228/components/model/ark/v2/chat_model_test.go#L228-L286)还覆盖密文增量。[ChatContent](../src/main/java/dev/toolcall/compat/ChatContent.java)按到达顺序拼接非空增量。不要将累计快照当成增量重复传入。

[方舟推理续传规则](https://docs.volcengine.com/docs/ark/agent-model-invocation-practice?lang=zh)说明了摘要与密文的区别。Responses 中的密文属于单个 reasoning 项。[Eino 的四种下发时机](https://github.com/cloudwego/eino-ext/blob/03db0f5c5bdf69f798db7ca6418fa499cf86a228/components/model/ark/v2/responses_stream_test.go#L436-L523)对应 [ResponseItem](../src/main/java/dev/toolcall/compat/ResponseItem.java) 的快照检查。相同值只保留一次，不一致的非空快照报 `CONFLICT`，向终态补值时要求输出项 ID 一致。密文不解码、不展示、不进入异常信息。

## 两种正文格式

[PicoClaw #3153](https://github.com/sipeed/picoclaw/issues/3153) 的报告来自一个使用豆包 Seed 2.0 Pro 的应用。该端点也能正常返回原生调用，不能据此判定故障来自模型或推断所有版本的表现。[相关改动 #3165](https://github.com/sipeed/picoclaw/pull/3165)已关闭且未合并。这里仅使用其示例验证格式，不将正文转换为带 ID 的可执行调用。

~~~xml
<seed:tool_call>
  <function name="lookup">
    <parameter name="id" string="true">0007</parameter>
  </function>
</seed:tool_call>
~~~

[ByteDance Seed-OSS 官方模板](https://huggingface.co/ByteDance-Seed/Seed-OSS-36B-Instruct/raw/main/chat_template.jinja)使用另一种写法。[字节开源示例](https://github.com/ByteDance-Seed/seed-oss/blob/98e12be7c784c46ea98a4f816babb09965899ae0/inference/vllm_output_parser.py)展示原生字段的读取方式。[vLLM 的 Seed 解析器](https://github.com/vllm-project/vllm/blob/76c1b658fd48bfc76ebb2e4e9919658d7173d52e/vllm/parser/seed_oss.py)也区分 Seed 专属外层标记与内部函数语法。

~~~xml
<seed:tool_call>
<function=lookup>
<parameter=id>0007</parameter>
</function>
</seed:tool_call>
~~~

- 一个 Seed 块对应一个函数，多个调用使用相邻的完整块。兼容模式返回 `seed-xml` 候选。只有正文候选时结果为 `REVIEW`，不得自行生成调用 ID。原生与正文冲突、缺闭合、未登记名称或重复字段都不能派发。
- Seed-OSS 的未标型值原样保留为字符串，包含换行、前导零和形似数组的文本。无 Schema 时不能确定参数原类型，不能把 Python 表示法当表达式执行。具名参数显式声明 `string="false"` 时要求合法 JSON。依赖精确类型时使用原生调用和整批 Schema 校验。参见 [数组类型问题](https://github.com/vllm-project/vllm/issues/32352)和[换行问题](https://github.com/vllm-project/vllm/issues/77296)。
- 只有上游明确把推理前缀放入 Chat 正文时，才在首帧前调用 `separateLeadingThink()`。可识别绝对开头的 `<seed:think>…</seed:think>` 或 `<think>…</think>`。已有专门推理字段时不要开启。Responses 的推理应放在独立输出项。
- [截断报障](https://github.com/NousResearch/hermes-agent/issues/69442)提示应核对终态与参数完整性。本库拒绝不完整的 JSON，不以空对象替代。平台内置工具、Messages API、实时语音回调和实际业务执行不在本组件处理范围。

## 本地验证

按[项目首页](../README.md#先运行合成样例)准备类路径。两个文件都是合成输入，只打印终态和数量。

~~~sh
java --class-path "$CP" examples/ReadStream.java chat < examples/doubao.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/seed-xml.sse
java --class-path "$CP" examples/GuardedFallback.java examples/seed-xml.sse examples/doubao.sse
~~~

依次得到 `NATIVE count=1`、`REVIEW count=1`、主响应 `BLOCKED TOOL_MARKUP` 后备用响应 `NATIVE`。备用选择完全由示例调用方处理。

[方舟事件测试](../src/test/java/dev/toolcall/compat/ArkStreamTest.java) · [XML 边界测试](../src/test/java/dev/toolcall/compat/SeedXmlTest.java) · [语料回放](../src/test/java/dev/toolcall/compat/SeedCorpusTest.java) · [语料来源与许可](../src/test/resources/seed/README.md)
