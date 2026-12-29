# Tool Call Compat

给 **JDK 21** 的 SSE 客户端加一层工具调用解析。支持 Qwen 百炼兼容接口、DeepSeek、OpenAI 和火山方舟豆包的函数工具，按 Chat Completions 或 Responses 协议解析。库只消费响应，网络请求、密钥、授权和工具执行都由宿主负责。

[Agent 文档](docs/agent/README.md) · [项目约定](AGENTS.md) · [可直接使用的提示词](docs/agent/prompts.md)

在编程工具中打开项目根目录，使用 DeepSeek Flash 等模型时，先让助手读取 `AGENTS.md`。用仓内 DeepSeek 合成响应学习解析，再用原生调用对照派发边界。

**0.5.0 增加[豆包与 Seed 兼容](docs/doubao.md)。** 支持方舟推理密文续传、两种 Seed XML 工具块和可选的 Seed 推理前缀分离。正文候选必须复核。

**0.4.2 修复 Chat 原生工具名分片误合并。** 例如收到 `re`、`re`、`ad`，只登记 `reread` 时保留完整名称。同时登记 `read` 和 `reread` 时，两种解释都有可能，整轮返回 `Failure(CONFLICT)`。兼容与严格模式共用此规则，公开 API 保持不变。升级验证见[旧调用方回归](#旧调用方回归)。

**0.4.0 可按可信来源核对参数和整批对象，增加条件校验和纯文字讲解选项。** 原构造器继续使用兼容模式。需要中止异常正文时，改用 `ToolCallStream.guarded(...)`。备用模型由调用方选择，组件不会发起请求或自动重试。

同一份 [Qwen 合成输入](examples/qwen.sse) 在两种模式下的表现如下。

| 收到的正文增量 | 兼容模式 | 严格模式 |
|---|---|---|
| `开始查询。<to` | 回调“开始查询。” | 回调“开始查询。” |
| `ol_call><function=lookup><parameter=id>0007</parameter>` | 暂存候选 | 识别出 `<tool_call>` 后立即抛出 `BlockedText` |
| `</function></tool_call>请稍候。` | 回调“请稍候。” | 实例已关闭，丢弃后续事件 |
| 结束 | `REVIEW`，有一个待核对的 `lookup` 候选 | 不产生结果或候选 |

要完整核对候选或保留代码示例，选兼容模式。要在检测到工具语法时尽早停止外发，选[严格模式](#严格模式与备用模型)。两种模式下，已交付的前缀都无法由组件撤回。

[设计与异常证据](docs/design.md) · [接入类](src/main/java/dev/toolcall/compat/ToolCallStream.java) · [离线示例](examples/ReadStream.java) · [敏感数据与日志](SECURITY.md)

## 先运行合成样例

需要 JDK 21 和 Maven 3.9。下面的命令适用于 macOS 和 Linux。首次构建需要下载依赖，测试和四份回放均不连接模型服务。

~~~sh
git clone https://github.com/lovezhl456-sys/tool-call-compat.git
cd tool-call-compat
mvn clean install
mvn org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
CP="target/tool-call-compat-0.5.0.jar:$(cat target/classpath.txt)"
java --class-path "$CP" examples/ReadStream.java chat < examples/chat.sse
java --class-path "$CP" examples/ReadStream.java chat --show-text < examples/qwen.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/deepseek.sse
java --class-path "$CP" examples/ReadStream.java responses < examples/responses.sse
~~~

结果依次为 `NATIVE`、`REVIEW`、`REVIEW`、`NATIVE`，数量均为 1。只有第二条命令开启了 `--show-text`，会额外打印“开始查询。请稍候。”。默认仅显示类别和数量，避免把业务正文写入终端日志。

下面用[调用方示例](examples/GuardedFallback.java)演示严格模式。第一条由调用方换到返回原生工具请求的备用响应，第二条的两个响应都被阻断。示例只读合成文件，不执行工具。

~~~sh
java --class-path "$CP" examples/GuardedFallback.java examples/qwen.sse examples/chat.sse
java --class-path "$CP" examples/GuardedFallback.java examples/qwen.sse examples/glm.sse
~~~

## 接到自己的 SSE 模块

[下载 0.5.0 制品](https://github.com/lovezhl456-sys/tool-call-compat/releases/tag/v0.5.0)。把 JAR、同名 POM 和 `SHA256SUMS` 放在同一个目录，校验后安装到本地 Maven 仓库。POM 用于解析 Jackson Databind 及其传递依赖。

~~~sh
shasum -a 256 -c SHA256SUMS
mvn org.apache.maven.plugins:maven-install-plugin:3.2.0:install-file \
  -Dfile=tool-call-compat-0.5.0.jar -DpomFile=tool-call-compat-0.5.0.pom
~~~

也可以从源码运行 `mvn clean install`。本版本未发布到 Maven Central。业务项目的 POM 加入以下依赖。

~~~xml
<dependency>
  <groupId>dev.toolcall</groupId>
  <artifactId>tool-call-compat</artifactId>
  <version>0.5.0</version>
</dependency>
~~~

一次模型生成创建一个实例，按接收顺序在同一线程调用。工具名集合来自**本轮**允许的工具，含别名。下面的 `onText` 用于增量展示，已经有 SSE 回调的客户端可以直接接入。

~~~java
import dev.toolcall.compat.ToolCallStream;

import java.util.Set;
import java.util.function.Consumer;

public final class ChatTurn {
    private final ToolCallStream stream;

    public ChatTurn(Set<String> allowedTools, Consumer<String> onText) {
        stream = new ToolCallStream(ToolCallStream.Protocol.CHAT, allowedTools, onText);
    }

    public void onData(String data) {
        // 传入一条完整事件的 data 值。去掉 data: 前缀，保留 [DONE]。
        stream.acceptData(data);
    }

    public ToolCallStream.Result onComplete() {
        // 仅在上游正常结束时调用一次。断流或取消时直接丢弃本轮。
        return stream.finish();
    }
}
~~~

也可以从以下入口中任选一个。

| 已有输入 | 本轮调用 |
|---|---|
| 已解帧的 SSE 事件 | 逐条 `acceptData(data)`，最后 `finish()` |
| HTTP 响应体 `InputStream` | `readSse(inputStream)`，负责 UTF-8、BOM、CR/LF、心跳、多行 data 和协议终态 |
| 一份非流式响应 | `readJson(responseBody)` |

`readSse` 和 `readJson` 直接返回结果，无需再调用 `finish()`。调用方负责 HTTP 状态检查、整轮超时、取消和关闭底层流。使用 Responses 时换成 `Protocol.RESPONSES`。

### 显式分离 Chat 的推理和正文

默认只接收字符串或空内容。确认服务商的返回形状后，在输入首个事件之前按需开启以下选项。两者均可用于兼容或严格模式，仅适用于 Chat。

- `stream.allowChatParts()` 接受由 `{"type":"text","text":"…"}` 和 `{"type":"think","think":"…"}` 组成的数组。只有 text 部件进入同一正文检测器。未知部件、拒答和冲突推理会使本轮失败。
- `stream.separateLeadingThink()` 处理确定使用 `<think>…</think>` 或 `<seed:think>…</seed:think>` 前缀的接口。仅拆分绝对开头的第一段，支持跨事件闭合。未闭合的推理段不能完成，普通正文中的同形示例仍按正文处理。若服务商已经单独返回推理，请保持此选项关闭。

分离出的内容只在 `responseJson()` 中以 `reasoning_content` 保留。回调收不到这部分，仍须限制续传记录、日志和错误报告的访问。

### 严格模式与备用模型

三个输入入口都支持严格模式。可以省略最后的限制参数。以下示例使用空回调，等待完整结果再决定能否播出。调用方捕获 `ToolCallStream.BlockedText` 时，可以读取 `reason()`，无需接触原文。

~~~java
import dev.toolcall.compat.ToolCallStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

final class GuardedTurn {
    static ToolCallStream.Result read(InputStream body, Set<String> allowedTools)
            throws IOException {
        try (body) {
            return ToolCallStream.guarded(ToolCallStream.Protocol.CHAT, allowedTools,
                    ignored -> {}, ToolCallStream.Limits.DEFAULT).readSse(body);
        }
    }
}
~~~

| `BlockedText.reason()` | 触发条件 |
|---|---|
| `TOOL_MARKUP` | 已知 XML、DSML、DeepSeek V3/V3.1、GLM、Kimi、MiniMax 的已知标记及部分工具路由头，含支持的 HTML 实体写法。即使处于代码或示例中也检查 |
| `NAMED_CALL` | 本轮登记的工具名后出现 `(` 或 `{`，中间允许空白。像 `lookup(id=7)` 这样的写法也会触发 |
| `TOOL_JSON` | 正文中的 JSON 对象或对象数组含调用结构。先收齐结构再判断，普通业务 JSON 原样保留 |
| `PARTIAL_MARKUP` | 协议正常结束，但正文仍有可疑标签前缀或正在捕获的 JSON 残片。该原因表示不确定 |

命中时会同步抛出异常并关闭解析实例。该片余下的正文和后续事件都不会再回调。已解帧的客户端要在 `acceptData` 和 `finish` 外层都处理阻断。底层输入仍由调用方关闭。普通协议错误、超限、拒绝和 I/O 错误仍走原有异常路径。

1. 调用方停止旧尝试，取消上游并丢弃未提交的草稿。对已播放的前缀单独记录进度。涉及成功承诺的回复应等业务回执再播。
2. 检查用户意图、业务操作是否已派发和时间预算。状态未知先查证。允许切换时，用已确认的上下文和新的解析实例请求备用模型。避免把异常正文加入历史。
3. 严格模式会在看到完整镜像前中止，因此没有候选供 `matches` 复核。备用模型的原生调用仍须独立检查。若需要对照两次请求，使用兼容模式和下方的独立复核流程。

### 纯文字讲解中的代码示例

仅在宿主事先选择了技术讲解、没有业务工具且无需语音播报时，使用 `ToolCallStream.guarded(protocol, Set.of(), sink).allowFencedExamples()`。在“示例：”这样的独立说明行后，用完整的 Markdown 围栏包住一个 `{"name":"lookup","arguments":{"id":"sample"}}` 对象。示例保留在正文里。围栏以外的工具指令、未闭合的示例以及混入的原生调用仍会中止本轮。通过终态检查后才一次性交付文本，放弃逐段展示。不要因为收到模型自行生成的围栏就开启该选项。

### 根据终态处理

| `result.kind()` | 可读取的内容 | 调用方的处理 |
|---|---|---|
| `TEXT` | `text()` | 提交完整正文。增量已显示的文字无需再次追加 |
| `NATIVE` | `calls()`、`text()`、`notices()` | 整批核对权限、参数和幂等性。只派发原生调用，不能重复派发镜像候选 |
| `REVIEW` | `candidates()`、`text()` | 查看异常，转人工或独立复核。不要标记为工具已完成 |

解析失败时捕获 `ToolCallStream.Failure`，用 `code()` 分类。断流、取消或失败时丢弃该实例。已展示的正文是暂定结果，不能将半个工具调用写入历史。操作结果未知时先查业务状态，避免重发有副作用的请求。

`responseJson()` 保留同协议终态，供 SDK 适配器续传。Chat 续传要保留 assistant 消息、适用的 `reasoning_content` 和每个 `tool_call_id`。Responses 续传使用 `output` 数组和 `function_call_output.call_id`，区分输出项自身的 `id`。这些内容可能含私密数据。

检查 `result.notices()`。同一个 Chat 增量内重复使用调用序号会标记 `DUPLICATE_DELTA_INDEX`，跨事件正常续写不会触发。兼容模式中，XML 参数值内出现下一个参数起始标签会标记 `AMBIGUOUS_PARAMETER`，保留原文候选且不猜测缺失的闭合位置。对要求明确调用的工作流，出现这两种提示应在复核和派发前停止。

### 如何复核只出现在正文里的工具请求

1. 确认 `kind() == REVIEW`，本轮尚未执行任何工具。逐条核对候选名称、参数和本次请求的允许范围。
2. 若产品允许额外费用，使用初始业务请求和协议约束，另发一次独立请求。不要把上次生成的工具正文拼进提示词，也不要虚构工具结果。
3. 确认新实例的 `kind() == NATIVE`，再用 `ToolCallStream.matches(first.candidates(), second.calls())` 核对数量、顺序、名称和解析后的参数值。任何差异都应停止。
4. 只处理第二轮的原生调用。两轮模型输出一致仍需经过业务授权和幂等检查。

[ArgumentChecks.validate(arguments, schemaNode)](src/main/java/dev/toolcall/compat/ArgumentChecks.java) 返回通过常用结构检查的 `ObjectNode`。支持类型、必填、枚举、常量、常见长度、数值上下界、嵌套对象和数组。它只实现部分 JSON Schema 规则，`$ref`、`oneOf`、正则等复杂约束需由业务验证器执行。

### 派发前的增强检查

选择增强检查时，在请求前对每个已授权工具执行 `ArgumentChecks.checkDispatchSchema(schemaNode)`。模型返回后，按调用名称查找相应的**已登记** Schema，对整批原生调用逐一执行 `ArgumentChecks.validateForDispatch(call.arguments(), schemaNode)`，全部通过后再派发。

增强入口支持文档内指针、组合分支、否定、简单正则、按属性名匹配、数组前缀和唯一性等约束。0.4.0 增加十进制 `multipleOf`、`if/then/else`、字段依赖、`propertyNames`、`contains` 及匹配数量限制。只接收明确支持的子集。外部引用、未知约束和不支持的正则返回 `UNSUPPORTED_SCHEMA`，校验超出预算返回 `LIMIT`，参数不匹配返回 `BAD_ARGUMENTS`。此时不要自动降级到基础检查。详细范围和限制见[设计说明](docs/design.md#派发前校验的边界)。

### 核对来源与批量对象

[DispatchChecks](src/main/java/dev/toolcall/compat/DispatchChecks.java) 只比较调用方提供的值。先从本轮经过核实的订单、工单或人工确认记录取值，避免使用同一个模型新生成的内容自证。下面的 `expected` 是参数路径到期望标量的映射，`orderIds` 是本批必须覆盖的不同订单编号数组。

~~~java
// 请求前，先排除空白、缺值、重复编号等无效依据。
DispatchChecks.checkSources(expected);
DispatchChecks.checkObjectIds(orderIds);
// 收到原生工具调用后，先核对工具授权和各自的 Schema，再做以下检查。
for (JsonNode args : validatedArguments) {
    DispatchChecks.checkArguments(args, expected);
}
DispatchChecks.checkObjects(validatedArguments, "/order/id", orderIds);
// 全部通过之后，宿主才能开始业务派发。
~~~

例如 `expected` 可将 `/amountCents` 绑定到订单已确认的金额（整数分）。单次最多 64 个来源字段，JSON Pointer 最长 256 个 UTF-16 单元。比较文本、布尔值和数字，拒绝自动改型。编号只接受非空文本或整数，最多 128 个，不限顺序，必须逐一对应。调用上限还受宿主和当前流限制。来源与参数都应保留原始精度，拿到已舍入的值后无法恢复丢失的位数。参见[正反例](src/test/java/dev/toolcall/compat/DispatchChecksTest.java)。

组件不负责强制工具选择、跨轮调用总量、业务状态或备用模型。宿主应在整批校验前核对调用要求，在派发后按调用编号回填结果。工具执行失败或状态未知时，先核实外部状态再决定是否重试。需要保证复述正确时，将最终答复与可信回执字段直接比对。

## 适用范围

- 单轮只接收一个选择（`n=1`），可以交错返回多个函数调用。多个 choice、平台内置工具、旧版无调用 ID 的 `function_call` 不在本版范围内。
- `ToolCallStream.Limits` 默认限制每轮 1 MiB、单段工具内容 65,536 个 UTF-16 单元、32 个调用。组件保留有界的正文和终态，回调同步执行。
- 普通文本可在当前回调交付。标签、裸 JSON、工具名前缀和代码围栏可能等到下一片才能判断。`Set.of()` 表示本轮无可用工具。兼容模式原样保留正文，严格模式仍检查已知标签和工具 JSON。两种模式都不会允许未登记的原生调用。
- GLM 支持限于识别正文中的已知标记。严格模式可能阻断引用工具语法的正常说明，也无法识别所有变体或判断业务承诺是否真实。
- `mvn test` 默认运行切分、异常、协议冲突、隐私测试和 [424 条固定回归，含原有 361 条和 Seed-OSS 63 条](docs/community-tests.md)。单跑社区用例可用 `mvn -Dtest=CommunityCorpusTest,BellwetherTest,SeedCorpusTest test`。样本保存在测试资源目录，不需要模型密钥，也不进入运行 JAR。
- [持续回归](.github/workflows/regression.yml)执行 `mvn verify` 和 `python3 scripts/check_regression.py --all`，按完整类名核对含子包的测试套件与三组语料，检查协议和参数校验的依赖方向。用 `python3 -B -m unittest discover -s tests -v` 单独验证检查脚本。用例之间不互相导入，共用的事件与终态消息放在测试包内的 [StreamFixtures](src/test/java/dev/toolcall/compat/StreamFixtures.java)。每周一或手动运行时还会只读比对两个上游的选定文件，更新方法见[样本维护说明](docs/community-tests.md#持续回归)。

## 可选的 DeepSeek 双轮示例

[DeepSeekRoundTrip.java](examples/DeepSeekRoundTrip.java) 默认不联网。仅在已配置环境变量 `DEEPSEEK_API_KEY` 且接受费用时，用 `java --class-path "$CP" examples/DeepSeekRoundTrip.java --live` 运行。它最多向 DeepSeek 官方端点发出两次合成请求。首轮原生调用通过校验后，本地工具生成一段随机校验值，第二轮核对模型是否原样返回。不要把真实密钥作为命令行参数。

## 旧调用方回归

在 JDK 21 上使用含 0.4.0 和 0.4.1 历史的 Git 检出目录。先分别构建固定基线、当前版本和各自的运行时类路径，再执行[兼容检查](scripts/check_upgrade.py)。

~~~sh
classpath=org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath
mvn -B -ntp verify "$classpath" -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
python3 scripts/check_regression.py --all
python3 -B -m unittest discover -s tests -v
for revision in afad2dc1b7240726b1515e2b247b3f18d8931efe 67f3ec81bb0df18e91b9052fd97a18b8cc89ecca; do
  previous=$(mktemp -d)
  git archive "$revision" | tar -x -C "$previous"
  mvn -B -ntp -f "$previous/pom.xml" package -DskipTests "$classpath" -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
  python3 scripts/check_upgrade.py "$previous"
done
~~~

每个基线各编译一次旧版 ReadStream、GuardedFallback 和派发示例。两个独立 JVM 类路径分别执行原生调用、需复核候选、备用模型阻断与严格参数校验，包括编号前导零、小数精度和异常序列化标识。全程使用固定样本，未连接模型。[持续集成](.github/workflows/regression.yml)同时运行测试套件和上述兼容检查。
