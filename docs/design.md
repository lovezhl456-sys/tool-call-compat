# 多模型工具调用的兼容设计与异常清单

核对日期为 2026-12-17。设计对象是 Java SSE 消费模块，协议只覆盖函数工具。以下将官方约定、上游实现、用户报障与本项目对策分别列出。社区报告可以证明有人观察到对应现象，不能确定故障归属或平均发生率。

## 严格模式的阻断时机

2026-12-19 新增。默认构造器沿用下节的兼容流程。`ToolCallStream.guarded` 复用协议解帧、正文缓冲和终态校验，只改变正文的处理策略。原生工具参数和推理字段不走正文检测。

1. [ContentFilter](../src/main/java/dev/toolcall/compat/ContentFilter.java) 在未决字符处继续扫描。已知强标记一旦成立就停止，不等整段闭合。严格模式也检查代码、示例、空工具集和 JSON 捕获区。GLM 的 `<arg_key>`、`<arg_value>` 及对应结束标签可独立触发阻断。不会尝试为残片补造工具名或参数。
2. [GuardedJson](../src/main/java/dev/toolcall/compat/GuardedJson.java) 对非空对象和以对象开头的数组使用已有的平衡检查，收齐后递归检查对象键与值。含 `tool_calls`、`tool_call`、`function_call` 或同时含 `name` 和 `arguments` 的对象会阻断。解码后的字符串还要复查已知标记。普通 JSON 保留原文。非完整协议、结构错误和资源超限仍可能先触发 `Failure`。
3. 三个入口在阻断后均关闭本次解析。已经向外提交的前缀不受影响。需要低延迟时，调用方可以只提前播报已审核的等待语。需要保证整段未经确认的正文都不外发时，使用空回调。
4. [离线示例](../examples/GuardedFallback.java)在调用方捕获阻断，以独立实例读取一次备用响应。组件没有重试次数、备用列表或模型绑定。需要保留镜像去重或独立复核的应用应继续使用兼容模式。

严格模式有意保守。例如单独的 `<` 留在句尾会被判为残片，工具名出现在函数教学中也可能命中。普通自然语言、任意转义层数和未覆盖的供应商格式不在保证范围内。

### 纯文字技术讲解中的代码示例

2026-12-20 增补。仅在宿主事先限定为纯文字讲解时，可在输入首个事件前调用 `ToolCallStream.guarded(...).allowFencedExamples()`。该选项面向允许显示示例原文的场景。应关闭实际工具与语音播报，且不能根据用户提示或模型自行输出的围栏临时开启。传入的工具名仍用于识别围栏外的具名调用，无法从未知名称推断调用意图。

[FencedExamples](../src/main/java/dev/toolcall/compat/FencedExamples.java) 只允许下列受限形式。宿主授予的是展示权限。即使内容看起来像真实指令，也禁止执行、转为候选或直接传给下个自动执行器。

- 工具示例需要前一非空行有带文字且以 `:` 或 `：` 结尾的引导语。行首可缩进至多三个空格。开头需要 3 至 32 个连续反引号或波浪号，结束行用同一种字符，数量不少于开始行。围栏后面可以继续写正常解释，任何围栏外的工具标记仍受严格检查。
- 每段工具示例只允许一份完整的 JSON 对象，仅含合法工具名 `name` 与对象型 `arguments`，可包一层 `<tool_call>…</tool_call>`。嵌套调用、重复键、截断结构和混合原生调用均不能作为示例通过。代码、公式和行内占位片段允许使用非 JSON 的语法，仍检查调用键、工具标记和已登记名称。
- 全轮结束且终态有效后，才把非空正文一次性交给回调。示例随正文保留，结果只能是 `TEXT`。校验失败时不会先输出示例或前缀。等待时间增加，仍受整轮字节上限与单个示例长度限制。默认严格模式继续在命中时立即停止。

以下展示内容在明确开启该选项时可以通过。去掉说明行后，仅有围栏的调用仍会被拦截。

~~~~text
查询示例：
```json
{"name":"lookup","arguments":{"city":"北京"}}
```
~~~~

## 兼容模式下一次请求的生命周期

~~~mermaid
flowchart LR
    A[本轮工具白名单] --> B[创建 ToolCallStream]
    C[HTTP 字节流] --> D[SSE 分帧]
    D --> B
    E[已有 SSE 客户端的 data] --> B
    B --> F[Chat 或 Responses 事件]
    F --> G[原生调用分组]
    F --> H[正文增量识别]
    H --> I[可展示的正文]
    H --> J[隔离的正文候选]
    G --> K[终态校验与对照]
    J --> K
    K --> L[原生调用或纯文本]
    K --> M[仅候选，待复核]
    K --> N[异常，停止派发]
    M --> O[可选独立复核一次]
    O --> P[名称和参数逐项一致]
    P --> Q[业务授权及整批参数校验]
    L -->|原生调用| Q
    Q --> R[调用工具并按原生 ID 回填]
~~~

1. 用户模块负责请求、身份、取消、超时、下游积压和执行。组件只消费本轮响应，入口见 [ToolCallStream](../src/main/java/dev/toolcall/compat/ToolCallStream.java)。同一个实例不处理多个请求，不跨轮复用。
2. [Sse](../src/main/java/dev/toolcall/compat/Sse.java) 按 [WHATWG SSE 规范](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation) 处理 UTF-8 与事件边界。网络字节块可能切断字符，data 行也可以有多条。正文扫描发生在外层 JSON 解码之后。已有 SSE 库可跳过这层。
3. [ChatFrames](../src/main/java/dev/toolcall/compat/ChatFrames.java) 只接受第 0 个选择，按 `tool_calls[].index` 聚合名称、调用 ID 和参数。兼容后续空 ID，非空 ID 矛盾时拒绝。索引缺失时仅在 ID 可定位或唯一的第 0 项无歧义时接受。没有完整 ID 或名称不派发。`finish_reason` 与 `[DONE]` 都须出现。`stop` 携带完整原生调用时会规范化并记录 `STOP_WITH_CALLS`。
4. [ResponseFrames](../src/main/java/dev/toolcall/compat/ResponseFrames.java) 按 `output_index` 路由事件，由 [ResponseItem](../src/main/java/dev/toolcall/compat/ResponseItem.java) 交叉核对 `item_id`、`call_id`、输出项、参数和消息快照。`done` 只核对完整值，不把它当作额外增量拼接。一次调用完成不代表整轮成功，只有 `response.completed` 且最终状态正常才提交。保留原始 reasoning 项用于续传。
5. [ContentFilter](../src/main/java/dev/toolcall/compat/ContentFilter.java) 同时扫描整个正文。遇到标记前缀，先放行它前面的连续文本。失败后向前推进一个字符，保留新起点可能组成的标记。例如 `<<to` 中第一个小于号可放行，第二个不能丢。匹配成功后分别交给 [XmlCapture](../src/main/java/dev/toolcall/compat/XmlCapture.java) 或 [Capture](../src/main/java/dev/toolcall/compat/Capture.java)。同片的剩余内容继续扫描。
6. 通过协议终态后，正文候选与原生调用一一核对。能对应的镜像只保留原生派发路径。额外或不一致的候选阻断整轮。没有原生调用时，只返回 `REVIEW`。异常标记和未闭合结构不会变成一次成功的空答复。
7. 宿主先检查整批参数再调用任何业务服务。[ArgumentChecks](../src/main/java/dev/toolcall/compat/ArgumentChecks.java) 提供常见结构约束。实际执行必须再核对用户权限、工具作用域、完整参数规则、业务幂等和操作结果。一个合法 JSON 对象可能是示例、历史回显或未获授权的操作。

### Chat 工具名的重复片段

0.4.2 起，[ChatToolName](../src/main/java/dev/toolcall/compat/ChatToolName.java) 按每个调用序号独立拼接名称。空片段不改变名称。完整工具名可以原样重发，如果两次连起来也恰好是另一个已登记工具，则报 `CONFLICT`。完整名称后禁止追加其他片段换名。

名称尚未完整时，相同片段可能是合法增量，也可能是重发。先保留增量，同时记录较短的重发解释，最后核对它是否也命中已登记名称。若只有删除片段才能得到已登记工具，不能据此缩短名称。任何冲突都会停止本次尝试。

| 名称片段 | 本轮工具 | 结果 |
|---|---|---|
| `re` + `re` + `ad` | `reread` | `NATIVE`，名称为 `reread` |
| `re` + `re` + `ad` | `read`、`reread` | `CONFLICT`，两种解释均合法 |
| `re` + `re` + `ad` | `read` | `CONFLICT`，增量拼接已无法命中 |
| `read` + `read` | `read`、`reread` | 完整名重发，保留一笔 `read` |

## 读代码时先看三个边界

- `ToolCallStream` 管理 `NEW → STREAMING → CLOSED`。直接传入完整 JSON 时从 `NEW` 进入 `CLOSED`。协议结束和流读取失败都会关闭实例，下一轮重新创建。
- `ContentFilter` 的 `cursor` 是原文里下一个待检查的位置，`pendingStart` 是还没有决定去留的区间起点。`emitted` 只在清理后的正文中计数。某一片以 `你好<to` 结束时，先回调“你好”，只把 `<to` 留给下一片判断。
- `ChatFrames` 按原生工具索引组装调用，`ResponseItem` 把同一输出项的声明、增量和快照放在一起核对。正文解析只会产生候选，最终由 `ToolCallStream.classify` 决定是否有冲突或镜像。

## 豆包与 Seed 的异常和证据

见[两种协议、Seed XML 与来源](doubao.md)。[ChatContent](../src/main/java/dev/toolcall/compat/ChatContent.java)分离正文、推理和密文。Responses 按同一输出项核对密文快照，不能跨项拼接。Seed XML 复用既有扫描与捕获流程，不使用独立的正文正则替换。

## Qwen、DeepSeek 和 OpenAI 的异常和证据

| 来源与证据层次 | 可以确认的现象 | 本项目处理 |
|---|---|---|
| [百炼 Function Calling 文档](https://help.aliyun.com/zh/model-studio/qwen-function-calling)，[OpenMausBot #4947](https://github.com/milind-soni/OpenMausBot/issues/4947)，2026-11-08，阿里云 Token Plan 兼容入口用户报障 | 并行工具可能分片返回，部分续片带空字符串 ID | 按索引分组。空串不覆盖已见 ID，空 ID 不能凭空补造 |
| [Qwen Code #8037](https://github.com/QwenLM/qwen-code/pull/8037)，2026-07-31 合并，[#13437](https://github.com/QwenLM/qwen-code/pull/13437)，2026-10-06 合并 | 客户端增加了 `invoke` 与 `function=` 两种 XML 的正文恢复逻辑 | 支持两种参数语法、裸标签和外层包装，恢复为待审核候选 |
| [Qwen Code #10692](https://github.com/QwenLM/qwen-code/issues/10692)，受控本机服务复现，[Harnessix #40](https://github.com/carrie1988/Harnessix/issues/40)，百炼用户报告 | 旧解析器遗漏另一种 XML，业务可能把请求提前标为完成 | 流式阶段隔离，正常结尾也检查正文。未确认的候选不能计作业务完成 |
| [Qwen Code #8207](https://github.com/QwenLM/qwen-code/issues/8207)，应用报告 | 只输出参数数组，没有可信的外层函数身份 | 支持显式 `name + arguments` 的对象或数组，不猜测缺失的父工具。没有调用形状的业务 JSON 保留为正文 |
| [DeepSeek 官方 Tool Calls](https://api-docs.deepseek.com/guides/tool_calls/) 和 [Thinking Mode](https://api-docs.deepseek.com/guides/thinking_mode/) | 带工具多轮请求需要保留适用的 `reasoning_content` | 独立拼接，在终态中留给宿主续传，不发给正文回调 |
| [DeepSeek-V3 #1244](https://github.com/deepseek-ai/DeepSeek-V3/issues/1244)，2026-04-24，提交者自述直连官方 API | `finish_reason=stop` 且正文后附函数名和 JSON | 识别登记过的名称紧邻对象或对象圆括号形式，不把普通英文函数提及当成调用 |
| [Command Code #909](https://github.com/CommandCodeAI/command-code/issues/909)，第三方兼容入口，[vLLM #73872](https://github.com/vllm-project/vllm/issues/73872)，自部署 | DSML 单竖线、双竖线、残缺参数和孤立结束标签，可能与原生调用并存 | 支持列出的 DSML 形式及字符串类型标记。无法还原完整调用时拒绝，不能由这些样本推断官方 API 故障率 |
| [OpenAI Chat 流事件](https://developers.openai.com/api/reference/resources/chat/subresources/completions/streaming-events/) | 计费末帧可有空 choices，工具参数可能不是有效 JSON | 单独合并 usage，拒绝重复键、尾随值、非对象、截断、长度超限或非允许工具 |
| [OpenAI Function Calling](https://developers.openai.com/api/docs/guides/function-calling/) 和 [流式输出](https://developers.openai.com/api/docs/guides/streaming-responses/) | 事件项 ID 与回填调用 ID 不同，增量与快照分层 | 对照事件和终态，保留原生 `call_id`。拒绝消息、失败、中断、冲突均不能派发 |
| [openai-python #3472](https://github.com/openai/openai-python/issues/3472)，2026-07-05，SDK 用户报障 | 推送的参数 done 事件可缺少 SDK 预期的 `name` | 复用此前声明并核对最终名称，不依赖该事件单独提供名字 |

### 从 Qwen Code 借鉴了哪些做法

核对了 [固定提交的 XML 解析器](https://github.com/QwenLM/qwen-code/blob/2ee56ab41b23b7f52d4753c8c4578aae79b93cba/packages/core/src/core/xml-tool-call-fallback.ts) 和两次合并记录。上游的做法包括保护代码围栏和示例，精确删除已匹配区间，区分结构化参数和普通标量，保留缩进，并且优先采用原生调用。这里用 Java 独立实现，没有复制上游 TypeScript。

本组件在流结束前就拦截疑似结构。它不把正文直接转换成可执行调用。支持行内反引号、行首反引号或波浪线围栏、`<example ...>` 示例。没有实现完整 Markdown 和 XML 规范。特意未启用通用 XML 解析、外部实体展开或参数表达式执行。

### 正文格式举例

~~~text
<tool_call>{"name":"lookup","arguments":{"id":"0007"}}</tool_call>
<tool_call><function=lookup><parameter=id>0007</parameter></function></tool_call>
<invoke name="lookup"><parameter name="id">0007</parameter></invoke>
<｜DSML｜ calls><｜DSML｜ invoke name="lookup"><｜DSML｜ parameter name="id" string="true">0007</｜DSML｜ parameter></｜DSML｜ invoke></｜DSML｜ calls>
lookup{"id":"0007"}
lookup({"id":"0007"})
[{"name":"lookup","arguments":{"id":"0007"}}]
~~~

## 失败行为与已知边界

| 情形 | 返回或行为 |
|---|---|
| 只有完整正文候选 | `REVIEW`，不能伪造原生 ID。可另行请求一次原生复核 |
| 参数不完整、重复键、非对象 | `BAD_ARGUMENTS` 或 `PARTIAL_MARKUP`，整轮不派发 |
| 流结束过早、缺少原生终态、HTTP 失败 | `INCOMPLETE`、`UPSTREAM` 或底层 I/O 异常，丢弃实例。业务结果未知时不自动重发 |
| 同轮同 ID 重复、ID 矛盾、终态改写 | `BAD_ID` 或 `CONFLICT`，不从两个矛盾值中任选一个 |
| 同名同参数、不同原生 ID | 保留两个声明。业务层按操作身份判断是否为重复意图 |
| 内容截断、拒绝或过大 | `FINISH_REASON`、`REFUSAL` 或 `LIMIT` |
| 参数和代码示例 | JSON 中的字面结束标签不会提前结束收集。XML 参数中出现同名结束字面量时，需上游按协议转义 |
| 上游没有可区分的标签，如只有自然语言指令 | 不能可靠还原。无法从文本单独证明工具调用意图，不作语义猜测 |

单轮缓冲受 `Limits` 限制。普通中文可立即交给回调，某些普通英文开头、结构化 JSON 或与工具同名的函数写法仍可能暂存。对象/对象数组按结构收齐才决定是否属于工具候选，超过限制会报错。该设计适用于响应有限的一轮交互。流式展示始终是暂定值，只有通过终态检查后才能将结果提交到工作流。测试验证了固定样本的切分一致性，没有承诺所有厂商新语法、零额外 CPU 或零误判。

## 派发前校验的边界

`ArgumentChecks` 保留三个公开入口，基础模式负责自己的递归。增强模式先由 [SchemaDefinition](../src/main/java/dev/toolcall/compat/SchemaDefinition.java) 预检全部分支、登记引用并编译正则，再由 [DispatchSchema](../src/main/java/dev/toolcall/compat/DispatchSchema.java) 按值处理组合条件、对象、数组和数值。预检和实际匹配消耗同一次校验的预算。二者共用包内的 [ValueConstraints](../src/main/java/dev/toolcall/compat/ValueConstraints.java) 检查当前值，保持原先两种模式对嵌套数值相等性的处理。共享约束不能反向调用任一入口，增强模式也不能依赖基础入口。执行 `mvn verify` 后运行 `python3 scripts/check_regression.py --all`，用 JDK 的 `jdeps` 核对编译后的依赖。

2026-12-20 更新。默认 `ArgumentChecks.validate` 继续处理常用结构约束。需要在本地排除未知约束时，先用 [ArgumentChecks.checkDispatchSchema](../src/main/java/dev/toolcall/compat/ArgumentChecks.java) 检查工具定义，再用 `validateForDispatch` 验证本次参数。它们只对一份可信的工具定义工作，不下载外部文档，也不执行工具。

| 约束 | 增强入口的处理 |
|---|---|
| 结构与组合 | 基础类型、类型数组、布尔 Schema、必填、枚举、常量、`allOf`、`anyOf`、`oneOf`、`not`。数字按数值比较，字符串不自动转换为数字或布尔值 |
| 引用 | 支持 `#` 与以 `#/` 开始、指向当前文档中已登记子 Schema 的 JSON Pointer，含 `$defs`、`definitions`、`~0` 和 `~1`。拒绝远程引用、百分号编码的片段、未知目标和不消耗参数层级的循环 |
| 条件 | `if` 只决定同一层执行 `then` 还是 `else`。`dependentRequired` 按已出现的字段检查必填列表，`dependentSchemas` 检查整个对象。未选中的分支也必须通过定义预检。参考[条件与依赖](https://json-schema.org/draft/2020-12/json-schema-core#section-10.2.2) |
| 对象与数组 | 顶层工具参数须为对象。`propertyNames` 校验字段名。显式属性与所有匹配的 `patternProperties` 同时约束，其他字段由 `additionalProperties` 控制。支持对象和数组大小、`prefixItems`、`items`、`uniqueItems`、`contains`，可用 `minContains` 和 `maxContains` 限制匹配项总数 |
| 值域 | 数字支持上下界、开区间与正数 `multipleOf`。使用十进制精确求余，被检数值和步长的有效位数均不超过 512，小数位数的绝对值不超过 4,096。宿主解析 Schema 时也应保留数值精度。字符串按 Unicode 码点计长 |
| 正则 | 支持字面量、基本字符类、简单重复和单层选择或可选分组。未加锚点时查找匹配片段。仅对 `(?<=a)b` 这样的固定正向后顾，将两段拼接后做字面串查找。两侧均须为 1 至 32 个 ASCII 字母、数字、空格或 `_:@/-` 字符。其他后顾、任意断言及复杂表达式在预检时拒绝 |
| 注解 | `format`、示例、描述、默认值等不作为断言，也不会补值。显式 `$schema` 仅接受 2020-12 的标准 URI。参考[验证词汇](https://json-schema.org/draft/2020-12/json-schema-validation) |
| 限制 | 单次最多 4,096 个 Schema 位置、96 层、65,536 单位遍历和匹配预算。单个正则最多 128 个 UTF-16 单元，分支及可变重复受限。预检保守拒绝部分必填无限递归，不能证明任意 Schema 一定有解 |

宿主应按请求和工具定义限制输入体积。遇到不支持的规则、资源上限或参数错误，应停止派发或交由可信的完整验证器。不要把校验失败后的候选直接送往工具。对允许字面代码的输入，不应在组件中自动解码第二次转义或统一删掉控制字符。对只允许已解码文本的工具，可在该字段的 Schema 单独声明约束。

需要核对传入的业务值时，用 [DispatchChecks](../src/main/java/dev/toolcall/compat/DispatchChecks.java) 对比已通过上述校验的参数与本轮可信来源。`checkSources`、`checkObjectIds` 可先检查期望值。`checkArguments` 依 JSON Pointer 核对标量，`checkObjects` 校验整批编号一一对应，允许顺序变化。若来源本身未经确认，值一致也不能证明用户同意或拥有操作权限。

## 验证入口

- [CommunityCorpusTest](../src/test/java/dev/toolcall/compat/CommunityCorpusTest.java) 对 255 条固定样本分别回放 Chat 和 Responses，检查首次阻断事件、已回调前缀和正常正文。见[数据和判定规则](community-tests.md)。
- [BellwetherTest](../src/test/java/dev/toolcall/compat/BellwetherTest.java) 对固定的 106 条样本回放全部分片计划，同时核对两种模式及原生字段正例。
- [ChatPartsTest](../src/test/java/dev/toolcall/compat/ChatPartsTest.java) 验证显式推理分离、跨部件标记及未启用时的原有边界。
- [DispatchSchemaTest](../src/test/java/dev/toolcall/compat/DispatchSchemaTest.java) 对照基础校验、分支、循环引用、正则预算和参数类型。
- [DispatchConditionsTest](../src/test/java/dev/toolcall/compat/DispatchConditionsTest.java) 覆盖精确倍数、条件分支、字段依赖、数组匹配数与固定字面前缀。
- [DispatchChecksTest](../src/test/java/dev/toolcall/compat/DispatchChecksTest.java) 检查参数来源与批次对象。
- [FencedExamplesTest](../src/test/java/dev/toolcall/compat/FencedExamplesTest.java) 检查讲解选项、完整围栏、单切点、原生混合、失败时零回调及旧模式。
- [GuardedTest](../src/test/java/dev/toolcall/compat/GuardedTest.java) 覆盖命中事件时点、同片尾句、跨片及跨内容块标记、GLM 残片、嵌套 JSON、空工具集、流所有权和错误分类。
- [ContentTest](../src/test/java/dev/toolcall/compat/ContentTest.java) 对 12 种格式逐个位置拆成两片，另做逐 UTF-16 单元切分。还包括普通文本、重叠前缀、文档示例、闭合符字面量和残片。
- [ToolNameTest](../src/test/java/dev/toolcall/compat/chat/ToolNameTest.java) 从两个流式入口验证两种策略，覆盖相同前缀、完整重发、名称歧义、未登记工具和单一名称的全部切法。
- [ProtocolTest](../src/test/java/dev/toolcall/compat/ProtocolTest.java) 覆盖多路调用、终态、SSE 任意字节边界、严格 JSON、资源限制、并发隔离和独立复核。
- [ResponsesTest](../src/test/java/dev/toolcall/compat/ResponsesTest.java) 覆盖参数 done 缺名、快照改写、拒绝、推理项续传及回填 ID。
- [PrivacyTest](../src/test/java/dev/toolcall/compat/PrivacyTest.java) 覆盖异常堆栈、对象摘要、正文回调和续传数据之间的边界。
- 运行 `mvn test`。线上调用不在自动化测试中。[返回接入说明](../README.md)
