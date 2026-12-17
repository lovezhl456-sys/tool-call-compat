# Tool Call Compat

JDK 21 的工具调用兼容库。给已有 SSE 消费者传入每个事件的 `data`，也可以直接读取 HTTP 响应流或一份完整 JSON。支持 Qwen 百炼兼容接口、DeepSeek、OpenAI Chat Completions 与 OpenAI Responses 的函数工具。库不持有凭据，不发请求，不执行工具。

[兼容设计与异常证据](docs/design.md) · [公开入口](src/main/java/dev/toolcall/compat/ToolCallStream.java) · [离线示例](examples/ReadStream.java) · [可选双轮实测](examples/DeepSeekRoundTrip.java)

## 从自己的 SSE 模块使用

JDK 21、Maven 3.9。在本仓库执行 `mvn clean install`。它会运行离线测试并将组件安装到当前 Maven 本地仓库。首次构建需要下载依赖。业务项目的 POM 添加下列坐标，主依赖只有 Jackson Databind 2.x 及其传递依赖。当前版本没有上传 Maven Central。

~~~xml
<dependency>
  <groupId>dev.toolcall</groupId>
  <artifactId>tool-call-compat</artifactId>
  <version>0.1.0</version>
</dependency>
~~~

每次模型生成创建一个实例。`Set.of("lookup")` 来自本次请求实际允许的工具名，含别名。调用多个工具后再次请求模型时，新建下一轮实例。

~~~java
import dev.toolcall.compat.ToolCallStream;
import java.util.Set;

var turn = new ToolCallStream(
    ToolCallStream.Protocol.CHAT, Set.of("lookup"), System.out::print);

// 在现有 SSE 回调中，每次传入一条完整 data 的值，不要带 "data:"。
turn.acceptData(data);

// 事件源正常结束后调用一次。Chat 模式须把 [DONE] 也传给 acceptData。
ToolCallStream.Result result = turn.finish();
~~~

如果模块只提供字节流，改用 `var result = turn.readSse(inputStream)`。此入口处理 UTF-8、BOM、CR/LF、注释心跳、同一事件多行 data 和协议终态，不用再调用 `finish()`。调用者负责设置整轮截止时间、取消和关闭底层流。普通响应使用 `turn.readJson(responseBody)`。在 Responses 接口上将协议换为 `Protocol.RESPONSES`。

处理每轮的三个分支。

| `result.kind()` | 可以取得 | 调用方应做的事 |
|---|---|---|
| `TEXT` | `text()` | 提交完整正文。增量回调已经展示的文字无需再追加一次 |
| `NATIVE` | `calls()`、`text()`、`notices()` | 整批检查工具授权、参数约束及幂等性，然后才允许派发。镜像候选不能再派发 |
| `REVIEW` | `candidates()`、清理后的 `text()` | 检查异常，转人工，或从原请求独立复核。候选不包含原生调用 ID，不能把这次响应标为工具已完成 |

`ToolCallStream.Failure` 提供稳定的 `code()`。失败、断流、取消后丢弃本轮实例。不要将未提交的文本或半个工具写入历史。发生调用结果未知时先查业务状态，不能凭协议错误重发有副作用的请求。

`responseJson()` 保留同协议的规范化终态，供已有 SDK 适配器继续处理。Chat 续传时保留 assistant 消息、DeepSeek 需要的 `reasoning_content` 及每个 `tool_call_id`。Responses 续传用 `output` 数组与 `function_call_output.call_id`，不能用输出项自身的 `id`。这些字段可能含私密内容，不要写入通用日志。

### 如何安全恢复一条只出现在正文里的工具请求

1. 确认 `kind()==REVIEW`，没有执行过本轮工具。逐条核对候选名称、参数及当前请求的允许范围。
2. 如产品明确允许额外计费，用初始业务请求加一条协议约束再次发起模型请求。不要把模型先前生成的工具正文拼进提示词，也不要虚构工具结果。
3. 对新实例要求 `kind()==NATIVE`，再调用 `ToolCallStream.matches(first.candidates(), second.calls())`。核对数量、顺序、工具名称、解析后的参数值。任何差异都应停止。
4. 只派发第二轮原生调用。模型再次作出相同选择也不构成业务授权。付款、修改记录等操作仍走原有确认和幂等流程。

`ArgumentChecks.validate(arguments, schemaNode)` 返回经过常用结构检查的 `ObjectNode`。检查 JSON 类型、必填字段、枚举、常量、常见长度、数值上下界、嵌套对象和数组。没有实现完整 JSON Schema 规范。`$ref`、`oneOf`、正则等复杂约束需由业务验证器执行。

## 可直接运行的四个例子

下面使用 macOS / Linux 命令，输入都是仓库内合成数据，不需要账号。

~~~sh
mvn package org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
CP="target/tool-call-compat-0.1.0.jar:$(cat target/classpath.txt)"
java --class-path "$CP" examples/ReadStream.java chat < examples/chat.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/qwen.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/deepseek.sse
java --class-path "$CP" examples/ReadStream.java responses < examples/responses.sse
~~~

预期依次得到一条 `NATIVE`、一条 `REVIEW`、一条 `REVIEW`、一条 `NATIVE`。其中 Qwen 样例的可见文字为“开始查询。请稍候。”，省略的工具块只进入候选区。

[双轮示例](examples/DeepSeekRoundTrip.java)默认不联网。仅在已准备好环境变量 `DEEPSEEK_API_KEY` 并接受费用时使用 `java --class-path "$CP" examples/DeepSeekRoundTrip.java --live`。它最多向 DeepSeek 官方端点发送两次合成请求。在首轮的原生调用通过检查后，本机生成一个随机校验码，第二轮核对模型是否原样返回该值。不要把真实密钥作为命令行参数。

## 边界

- 对应一次选择 `n=1`。一轮内可以交错返回多个函数调用。多个 choice、平台内置工具、旧版无调用 ID 的 `function_call` 不在本版范围。
- 默认为每轮 1 MiB、单段 65,536 个 UTF-16 单元、32 个调用。按需传入 `ToolCallStream.Limits`。输入和结构深度有上限，回调同步执行，不自建线程池。
- 可确认的普通文本在当前回调内交付。像工具标签、裸 JSON、工具名或代码围栏的前缀可能等到后续分片。组件保留有界的终态和对照文本，不能用于无限长的一条生成。
- `Set.of()` 表示这次没有可用工具，原样保留正文。回调是可替换的展示结果，终态校验只能阻止提交，无法撤销调用者已经展示的文字。
