# Tool Call Compat 使用与开发指南

这是 JDK 21 解析库。它把模型响应分成正文、原生工具调用与待复核候选。宿主负责发请求、授权、工具执行和幂等。用 DeepSeek Flash 等助手接手时，先确认输入协议、输入形态和期望的终态，本地回放不需要模型密钥。

## 先看一次真实的解析结果

在仓库根使用 JDK 21、Maven 3.9 和 Python 3。首次构建会下载依赖。以下在 macOS 或 Linux 读取已提交的合成 SSE，不连接模型。

~~~sh
mvn -B -ntp verify org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
python3 scripts/check_regression.py --all
CP="target/classes:$(cat target/classpath.txt)"
java --class-path "$CP" examples/ReadStream.java chat < examples/deepseek.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/chat.sse
~~~

- [deepseek.sse](examples/deepseek.sse) 将 DSML 标签拆在两帧里。默认兼容模式输出 `REVIEW count=1`。正文候选只供复核，不能提升为可派发的请求。
- [chat.sse](examples/chat.sse) 输出 `NATIVE count=1`。[示例客户端](examples/ReadStream.java) 只校验参数。即使收到原生调用，宿主仍须整批检查授权、业务对象和幂等性。
- 严格模式见 [GuardedFallback](examples/GuardedFallback.java)。捕获 `BlockedText` 后终止本次尝试，丢弃未提交草稿。决定是否换模型前先确认旧尝试有没有产生业务副作用。

## 按现象定位

| 现象 | 先读实现 | 核对用例 |
| --- | --- | --- |
| 半帧、断流、终态不完整 | [Sse](src/main/java/dev/toolcall/compat/Sse.java) → [ToolCallStream](src/main/java/dev/toolcall/compat/ToolCallStream.java) | [ProtocolTest](src/test/java/dev/toolcall/compat/ProtocolTest.java) |
| 调用序号或 ID 对不上 | [ChatFrames](src/main/java/dev/toolcall/compat/ChatFrames.java) 与 [ResponseFrames](src/main/java/dev/toolcall/compat/ResponseFrames.java) 分协议读 | [ResponsesTest](src/test/java/dev/toolcall/compat/ResponsesTest.java) · [ChatPartsTest](src/test/java/dev/toolcall/compat/ChatPartsTest.java) |
| 标记穿透到正文，或示例被误拦 | [ContentFilter](src/main/java/dev/toolcall/compat/ContentFilter.java) → [XmlCapture](src/main/java/dev/toolcall/compat/XmlCapture.java) | [ContentTest](src/test/java/dev/toolcall/compat/ContentTest.java) · [GuardedTest](src/test/java/dev/toolcall/compat/GuardedTest.java) |
| 工具参数合法但业务对象不符 | [ArgumentChecks](src/main/java/dev/toolcall/compat/ArgumentChecks.java) → [DispatchChecks](src/main/java/dev/toolcall/compat/DispatchChecks.java) | [派发测试](src/test/java/dev/toolcall/compat/DispatchChecksTest.java) |

## 改动时保住这些契约

1. 一次尝试创建一个解析器。完整响应走 `readJson`，原始流走 `readSse`，已解帧事件才逐条 `acceptData` 后 `finish`。中断、失败或终态后丢弃实例。`TEXT` 交付正文，增量已经展示时避免重复追加。
2. 同一条合成样例至少验证正常切分与中途截断。用[协议设计](docs/design.md)判断是哪层消费了分片。跨帧标记要核对回调实际交付的文字、最终类别、候选数量与错误路径。勿把原始推理、完整工具参数或密钥写入日志。见[安全说明](SECURITY.md)。
3. 共用构造放在 [StreamFixtures](src/test/java/dev/toolcall/compat/StreamFixtures.java)。基础与派发校验共享 [ValueConstraints](src/main/java/dev/toolcall/compat/ValueConstraints.java)，保持单向依赖。上方第二条命令会检查测试收集及编译依赖，需要先生成本轮报告。
4. 改公开 API 时按[持续集成](.github/workflows/regression.yml)用旧 JAR 编译调用方，再仅替换运行 JAR。保留[社区语料来源与许可](docs/community-tests.md)。宿主项目的锁定快照单独升级。

## 给助手的示例任务

> 只用仓内样本解释为什么 DeepSeek 返回一个候选却没有可执行调用。请列出证据所在的类、在严格模式下应看到的结果、能捕捉跨帧误判的回归输入。不要发外部请求。

[集成代码与终态处理](README.md)
