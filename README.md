# Tool Call Compat

给 **JDK 21** 的 SSE 客户端加一层工具调用解析。支持 Qwen 百炼兼容接口、DeepSeek、OpenAI Chat Completions 和 OpenAI Responses 的函数工具。库只消费响应，网络请求、密钥、授权和工具执行都由宿主负责。

例如上游分三次把工具标签混入正文，已确定的普通文本会当片交付。只有可能属于工具的部分需要继续判断。

| 收到的正文增量 | 本次正文回调 |
|---|---|
| `开始查询。<to` | `开始查询。` |
| `ol_call><function=lookup><parameter=id>0007</parameter>` | 无 |
| `</function></tool_call>请稍候。` | `请稍候。` |

终态为 `REVIEW`，拿到一个 `lookup` 候选，参数是 `{"id":"0007"}`。缺少原生调用 ID，不能直接执行。完整输入见 [qwen.sse](examples/qwen.sse)。

[设计与异常证据](docs/design.md) · [接入类](src/main/java/dev/toolcall/compat/ToolCallStream.java) · [离线示例](examples/ReadStream.java) · [敏感数据与日志](SECURITY.md)

## 先运行合成样例

需要 JDK 21 和 Maven 3.9。下面的命令适用于 macOS 和 Linux。首次构建需要下载依赖，测试和四份回放均不连接模型服务。

~~~sh
git clone https://github.com/lovezhl456-sys/tool-call-compat.git
cd tool-call-compat
mvn clean install
mvn org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
CP="target/tool-call-compat-0.1.1.jar:$(cat target/classpath.txt)"
java --class-path "$CP" examples/ReadStream.java chat < examples/chat.sse
java --class-path "$CP" examples/ReadStream.java chat --show-text < examples/qwen.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/deepseek.sse
java --class-path "$CP" examples/ReadStream.java responses < examples/responses.sse
~~~

结果依次为 `NATIVE`、`REVIEW`、`REVIEW`、`NATIVE`，数量均为 1。只有第二条命令开启了 `--show-text`，会额外打印“开始查询。请稍候。”。默认仅显示类别和数量，避免把业务正文写入终端日志。

## 接到自己的 SSE 模块

`mvn clean install` 将组件安装到当前 Maven 本地仓库。它依赖 Jackson Databind 2.x 及其传递依赖，尚未发布到 Maven Central。业务项目的 POM 加入以下依赖。

~~~xml
<dependency>
  <groupId>dev.toolcall</groupId>
  <artifactId>tool-call-compat</artifactId>
  <version>0.1.1</version>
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

### 根据终态处理

| `result.kind()` | 可读取的内容 | 调用方的处理 |
|---|---|---|
| `TEXT` | `text()` | 提交完整正文。增量已显示的文字无需再次追加 |
| `NATIVE` | `calls()`、`text()`、`notices()` | 整批核对权限、参数和幂等性。只派发原生调用，不能重复派发镜像候选 |
| `REVIEW` | `candidates()`、`text()` | 查看异常，转人工或独立复核。不要标记为工具已完成 |

解析失败时捕获 `ToolCallStream.Failure`，用 `code()` 分类。断流、取消或失败时丢弃该实例。已展示的正文是暂定结果，不能将半个工具调用写入历史。操作结果未知时先查业务状态，避免重发有副作用的请求。

`responseJson()` 保留同协议终态，供 SDK 适配器续传。Chat 续传要保留 assistant 消息、适用的 `reasoning_content` 和每个 `tool_call_id`。Responses 续传使用 `output` 数组和 `function_call_output.call_id`，区分输出项自身的 `id`。这些内容可能含私密数据。

### 如何复核只出现在正文里的工具请求

1. 确认 `kind() == REVIEW`，本轮尚未执行任何工具。逐条核对候选名称、参数和本次请求的允许范围。
2. 若产品允许额外费用，使用初始业务请求和协议约束，另发一次独立请求。不要把上次生成的工具正文拼进提示词，也不要虚构工具结果。
3. 确认新实例的 `kind() == NATIVE`，再用 `ToolCallStream.matches(first.candidates(), second.calls())` 核对数量、顺序、名称和解析后的参数值。任何差异都应停止。
4. 只处理第二轮的原生调用。两轮模型输出一致仍需经过业务授权和幂等检查。

[ArgumentChecks.validate(arguments, schemaNode)](src/main/java/dev/toolcall/compat/ArgumentChecks.java) 返回通过常用结构检查的 `ObjectNode`。支持类型、必填、枚举、常量、常见长度、数值上下界、嵌套对象和数组。它只实现部分 JSON Schema 规则，`$ref`、`oneOf`、正则等复杂约束需由业务验证器执行。

## 适用范围

- 单轮只接收一个选择（`n=1`），可以交错返回多个函数调用。多个 choice、平台内置工具、旧版无调用 ID 的 `function_call` 不在本版范围内。
- `ToolCallStream.Limits` 默认限制每轮 1 MiB、单段工具内容 65,536 个 UTF-16 单元、32 个调用。组件保留有界的正文和终态，回调同步执行。
- 普通文本可在当前回调交付。标签、裸 JSON、工具名前缀和代码围栏可能等到下一片才能判断。`Set.of()` 表示本轮无可用工具，正文原样保留。
- 运行 `mvn test` 可复现切分、异常、协议冲突和隐私测试。[设计文档](docs/design.md) 列出了支持的格式、证据来源及未覆盖的情形。

## 可选的 DeepSeek 双轮示例

[DeepSeekRoundTrip.java](examples/DeepSeekRoundTrip.java) 默认不联网。仅在已配置环境变量 `DEEPSEEK_API_KEY` 且接受费用时，用 `java --class-path "$CP" examples/DeepSeekRoundTrip.java --live` 运行。它最多向 DeepSeek 官方端点发出两次合成请求。首轮原生调用通过校验后，本地工具生成一段随机校验值，第二轮核对模型是否原样返回。不要把真实密钥作为命令行参数。
