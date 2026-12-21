# Tool Call Compat · 上手与示例

## 在本地读两份 SSE

准备 JDK 21、Maven 3.9 和 Python 3。在仓库根使用 macOS 或 Linux 的 Bash。首次构建会下载依赖。以下只读取合成样本，不需要模型密钥或 Git 历史。

~~~sh
mvn -B -ntp verify org.apache.maven.plugins:maven-dependency-plugin:3.11.0:build-classpath -Dmdep.outputFile=target/classpath.txt -DincludeScope=runtime
python3 scripts/check_regression.py --all
CP="target/classes:$(cat target/classpath.txt)"
java --class-path "$CP" examples/ReadStream.java chat < examples/deepseek.sse
java --class-path "$CP" examples/ReadStream.java chat < examples/chat.sse
~~~

- 构建后会生成类文件、测试报告和 `target/classpath.txt`。第二条检查测试是否漏收、跳过，以及共享校验类的依赖方向。
- [DeepSeek 示例](../../examples/deepseek.sse)把 DSML 标签切在多段正文之间。得到 `REVIEW count=1`，需要复核候选。
- [Chat 示例](../../examples/chat.sse)得到 `NATIVE count=1`。在[示例代码](../../examples/ReadStream.java)中找到工具白名单与参数校验。没有真正执行任何工具。

## 继续对照协议与阻断

在上一步完成后的同一终端执行，复用 `CP`。

~~~sh
java --class-path "$CP" examples/ReadStream.java responses < examples/responses.sse
java --class-path "$CP" examples/GuardedFallback.java examples/qwen.sse examples/chat.sse
~~~

[Responses 样本](../../examples/responses.sse)输出 `NATIVE count=1`。[备用响应示例](../../examples/GuardedFallback.java)先显示 `PRIMARY BLOCKED TOOL_MARKUP`，然后显示 `BACKUP NATIVE`。切换响应由示例调用方决定。真正的业务请求仍要先判断之前的操作是否已发生。

[真实联网示例](../../examples/DeepSeekRoundTrip.java)是独立的可选入口。不要在常规演示或回归中启用付费调用。

[查找源码](code-map.md) · [继续验证](development.md)

[文档目录](README.md) · [项目约定](../../AGENTS.md) · [项目首页](../../README.md)
