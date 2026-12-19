# 工具标记误入正文的社区回归

运行 `mvn test` 会自动执行 [CommunityCorpusTest](../src/test/java/dev/toolcall/compat/CommunityCorpusTest.java)。运行 `mvn -Dtest=CommunityCorpusTest test` 可只测这批样本。每条用例的名称包含上游 ID。日常回放使用[本地测试数据](../src/test/resources/canitoolcall/cases.jsonl)，无需 Python、外部模型、网络或上游引擎。首次构建仍需准备常规 Maven 依赖。

## 回放什么

假设上游错误地把模型原始输出整个放进了正文。每条样本用原工具名创建严格模式实例，分别模拟 Chat 和 Responses 的正文事件，每种协议各跑整段和逐 Unicode 码点两种切法。255 条样本共 1,020 次回放。不要把这些模拟输入用作线上故障率的分母。

|上游目录|样本数|应立即阻断|应原样回调|
|---|---:|---:|---:|
|qwen3-xml|58|54|4|
|qwen3-hermes|54|44|10|
|glm|54|48|6|
|deepseek|89|77|12|
|合计|255|223|32|

- 有标记时，要求在第一个标记完整出现的事件中抛出 `BlockedText(TOOL_MARKUP)`，已回调内容必须恰好是标记前的文字。即使最终报错，先漏出一个字符也会使测试失败。
- 无标记时，要求正常完成为 `TEXT`，回调拼接值、终态正文与原始输出三者相同。样本是测试数据，含模拟推理文字，不应连接真实播放端。
- 上游判断能否解析出调用，本组件检查正文中是否出现标记。例如 `qwen3-xml/q38-truncated-at-tool-call-open` 只有开头标记，不能还原一次完整调用，仍应在正文出口阻断。
- DeepSeek V3 和 V3.1 的 29 条旧格式样本包含 `<｜tool▁calls▁begin｜>`。严格模式也单独拦截 `<｜tool▁calls▁end｜>`、`<｜tool▁call▁begin｜>`、`<｜tool▁call▁end｜>` 和 `<｜tool▁sep｜>`。[GuardedTest](../src/test/java/dev/toolcall/compat/GuardedTest.java) 另测这些标记独立出现、任意单切点、空工具集、相似普通文字和兼容模式的原行为。

## 持续回归

[GitHub Actions](../.github/workflows/regression.yml) 在推送、拉取请求、手动运行和每周一北京时间 09:17 的计划任务中执行 `mvn --batch-mode --no-transfer-progress verify`。随后用 [check_regression.py](../scripts/check_regression.py) 核对 Surefire 报告和固定语料。报告缺失、用例缺失、重复、跳过或失败都会使检查失败。可在本地用 `mvn verify && python3 scripts/check_regression.py` 复现。

计划任务和手动运行还会单独对照上游 `main`。下载[上游分支压缩包](https://codeload.github.com/redd34/canitoolcall/tar.gz/refs/heads/main)后，可运行 `python3 scripts/import_canitoolcall.py --check /路径/canitoolcall-main.tar.gz`。此操作只读四个目录中用于回放的字段、来源和许可声明，既不执行上游代码，也不改写测试资源。其他目录、新模型族和不影响回放的字段不在检查范围内。

上游有变化时，核对新增、移除、变更数量与具体样本，检查标记、误报和再分发条件。选定新提交后，再更新导入脚本的提交号、数量和已知标记，按下节步骤导入并审阅差异。上游暂时不可用只影响对照作业，固定语料仍独立回归。

## 数据来源与维护

[CanIToolCall 固定提交](https://github.com/redd34/canitoolcall/tree/381a644482f1624318177b651e0b2da15aaf7a5f/fixtures)的上述四个目录全部纳入。每条保留原始输出、ID、工具名和完整 provenance，source 指向该提交内的文件和行号。省略分词 ID、完整工具定义等与本回放无关的字段。first_marker 是本项目对第一个应阻断标记的预期，在导入时独立生成，测试时不从待测代码推导。

[上游声明](../src/test/resources/canitoolcall/THIRD_PARTY_NOTICES.md)涵盖整个上游仓库。这里仅包含四个目录对应的样本和相关许可文本，包括 [Apache-2.0](../src/test/resources/canitoolcall/LICENSE)、[DeepSeek MIT](../src/test/resources/canitoolcall/LICENSES/deepseek-MIT.txt)、[llama.cpp MIT](../src/test/resources/canitoolcall/LICENSES/llama.cpp-MIT.txt)、[Ollama MIT](../src/test/resources/canitoolcall/LICENSES/ollama-MIT.txt) 和 [GLM-5.3](../src/test/resources/canitoolcall/LICENSES/glm-5.3.txt)。8 条源自公开问题的短例保留 NOASSERTION 及其原链接。

需要重建测试数据时，将[固定源码压缩包](https://codeload.github.com/redd34/canitoolcall/tar.gz/381a644482f1624318177b651e0b2da15aaf7a5f)保存在本地，在组件根目录运行 `python3 scripts/import_canitoolcall.py /路径/源码.tar.gz`。[导入脚本](../scripts/import_canitoolcall.py)只读取指定数据与声明，覆盖测试资源，输出样本数和 SHA-256。测试会校验摘要、唯一 ID 和分组数。升级样本时先审阅格式、许可和判定差异，再一起更新摘要与断言。
