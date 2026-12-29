# 工具标记误入正文的社区回归

运行 `mvn test` 会自动执行 [CanIToolCall](../src/test/java/dev/toolcall/compat/CommunityCorpusTest.java)、[Bellwether](../src/test/java/dev/toolcall/compat/BellwetherTest.java) 和 [Seed-OSS](../src/test/java/dev/toolcall/compat/SeedCorpusTest.java)。单独回放三组使用 `mvn -Dtest=CommunityCorpusTest,BellwetherTest,SeedCorpusTest test`。合计 424 条固定记录，均在本地执行。首次构建仍需准备 Maven 依赖。日常回放不依赖 Python、网络、模型密钥或上游推理引擎。

## CanIToolCall 的 255 条正文回放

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
- 额外启用 `allowFencedExamples()` 后，两种协议各核对 255 条完整正文。原来的 223 条工具标记仍须拦截且整轮无回调，32 条普通正文只在终态确认后交付。

## Bellwether 的 106 条双模式回放

在 [固定提交](https://github.com/smg-project/bellwether/tree/d9ddc1a9394039994aa2f8246bc1e2d5e392112a/fixtures) 中选用下表的 12 个文件。只取 `parse` 下列明的 JSONL，不包含压缩大集合。相同输出可能有不同工具、来源或切分。106 个不同 ID 对应 86 种完整输出，逐字比较没有与 CanIToolCall 这 255 条重复。

| 型号 | 文件 | 记录 | 带参考调用 |
|---|---|---:|---:|
| Qwen3-8B | common、turns | 28 | 18 |
| Qwen3-Coder-30B-A3B-Instruct | common | 11 | 8 |
| GLM-4.7 | common、native | 13 | 11 |
| DeepSeek-V3.1 | common、native、turns | 7 | 0 |
| DeepSeek-V3.2 | common、turns | 19 | 14 |
| DeepSeek-V4-Flash | common、turns | 28 | 18 |

[固定数据](../src/test/resources/bellwether/cases.jsonl)保留输出片段和全部 4,710 个计划。先核对拼接原文，再把每个计划按 Chat 和 Responses 各走一遍兼容与严格模式，共 18,840 次正文回放。每条断言实际回调的前缀和终态，阻断后还检查实例无法继续使用。

- 严格模式阻断全部 69 条含调用的输出，其中 16 条包含多次调用。另有 7 条上游无调用的说明文字也触发严格策略，分别为 5 个代码围栏示例、1 个调用形状的 JSON、1 个工具名与参数分行的例子。其余 30 条完整保留。已经回调的普通前缀仍由宿主负责。
- [显式技术讲解](design.md#纯文字技术讲解中的代码示例)对全部切分计划和两种协议增加 9,420 次回放。69 条调用继续阻断，35 条普通正文原样交付，2 条没有围栏的工具形状示例保持阻断。增加放行的 5 条记录来自不同型号，示例原文相同。
- 兼容模式核对 58 条候选的名称、参数与顺序。11 条 GLM 裸函数名沿用原有 `PARTIAL_MARKUP` 失败行为。无调用的 37 条中，36 条原样保留，1 条正文 JSON 进入 `REVIEW`。所有正文回放均不得生成原生调用。
- 同一批 69 条参考调用另外放入原生字段，赋予测试 ID，分别检查两种模式和协议，共 276 次。要求 `NATIVE`、顺序和参数无损，且没有正文候选。原生通道的对照不执行工具。

这些计数验证固定数据上的协议边界。上游参考消息、厂商线上失败率、业务授权和执行结果应分别判断。

## Seed-OSS 的 63 条回放

2026-12-29 新增。[数据来源、许可与复现方式](../src/test/resources/seed/README.md)列明两个上游固定提交。CanIToolCall 的 Seed 目录 30 条，按整段和逐码点回放。Bellwether 的 Seed 目录 33 条，覆盖 1,446 个切分计划。两组共 1,506 个计划，分别检查兼容和严格模式。Chat 显式拆分开头的 Seed 推理段，Responses 只向正文通道投放可见部分。1 条未闭合推理的样本只做 Chat 的两个切法和两种模式，合计 6,020 次回放。

兼容模式预期 45 条为候选、12 条为正文、5 条工具标记残缺、1 条推理未完成。核对候选工具顺序、55 笔调用的 92 个原始参数值和可见输出。严格模式检查第一个标记完整成立的事件以及该事件前所有已交付文字。参考语料是模板渲染和引擎测试，不能等同于豆包在线调用。托管模型的字段与社区案例由[方舟专项](doubao.md)另行验证。

## 补充对照

2026-12-20 在本地重放 [MiniMax 已公开的 50 份结果文件](https://github.com/MiniMax-AI/MiniMax-Provider-Verifier/tree/545d0a92ff78f0764df0dc9042c0baa10130ce9e/output-dir) 共 5,100 条响应。固定启用 `separateLeadingThink()`，对照完整 JSON 与重建 SSE。默认兼容和默认严格的结果分类均与 0.3.0 相同。在 896 条不包含原生调用的响应中，显式讲解选项恢复了 18 条包含代码或公式的回复，另 877 条仍为普通正文，1 条长度中断仍被拒绝。其余 4,204 条包含原生调用，讲解选项全部拒绝。重建 SSE 不代表厂商的实际网络时序。

[Kimi 的固定后顾示例](https://github.com/MoonshotAI/Kimi-Vendor-Verifier/blob/28399351e21dfb5ed94d509c7fb1874b1fea7d20/tests/tool_call_json_schema/test_tool_call_json_schema.py#L264-L304)单列检查。增强校验只对字面串连接做等价匹配。1 条合法输入通过，3 条反例因缺字段、类型或值不符合要求而拒绝。保持对复杂后顾的拒绝。

这些专项只读取本地公开快照，没有在线调用。仓库保留 [代码与公式回归](../src/test/java/dev/toolcall/compat/FencedExamplesTest.java) 和 [条件与正则回归](../src/test/java/dev/toolcall/compat/DispatchConditionsTest.java)，不重复收录大批模型回复。

## 持续回归

[GitHub Actions](../.github/workflows/regression.yml) 在推送、拉取请求、手动运行和每周一北京时间 09:17 的计划任务中执行 `mvn --batch-mode --no-transfer-progress verify`。随后用 [check_regression.py](../scripts/check_regression.py) 核对 Surefire 报告和固定语料。可在本地用 `mvn verify && python3 scripts/check_regression.py --all` 复现。检查递归扫描 `src/test/java` 下的 `*Test.java`，按含包名的完整类名逐份核对报告，检查重复、跳过、失败、三组语料的固定数量和现有套件最低执行数量。新增套件会自动发现，移动已登记套件时同步更新脚本中的类名。省略 `--all` 时仍只检查原有两个套件。Seed 独立投影在 `--all` 中检查，升级时手动校对固定版本，不随下述上游任务自动改写。

Chat 与 Responses 的共享合成事件、终态和正文分片助手统一放在包内测试夹具 [StreamFixtures](../src/test/java/dev/toolcall/compat/StreamFixtures.java)。测试类不互相导入，夹具不进入运行 JAR。脚本用 `jdeps` 检查编译后的依赖，保留包名并把内部类归到各自顶层类。执行 `python3 -B -m unittest discover -s tests -v` 可独立验证[检查脚本的反例](../tests/test_regression.py)。

计划任务和手动运行还会单独对照上游 `main`。下载[上游分支压缩包](https://codeload.github.com/redd34/canitoolcall/tar.gz/refs/heads/main)后，可运行 `python3 scripts/import_canitoolcall.py --check /路径/canitoolcall-main.tar.gz`。此操作只读四个目录中用于回放的字段、来源和许可声明，既不执行上游代码，也不改写测试资源。其他目录、新模型族和不影响回放的字段不在检查范围内。

Bellwether 使用 `python3 scripts/import_bellwether.py --check --tip`，只读上述 12 个文件和 LICENSE 并对照投影后的数据。新增的其他文件不自动纳入。已固定的回归不会在计划任务里被改写。

上游有变化时，核对新增、移除、变更数量与具体样本，检查标记、误报和再分发条件。选定新提交后，再更新导入脚本的提交号、数量和已知标记，按下节步骤导入并审阅差异。上游暂时不可用只影响对照作业，固定语料仍独立回归。

## 数据来源与维护

[CanIToolCall 固定提交](https://github.com/redd34/canitoolcall/tree/381a644482f1624318177b651e0b2da15aaf7a5f/fixtures)的上述四个目录全部纳入。每条保留原始输出、ID、工具名和完整 provenance，source 指向该提交内的文件和行号。省略分词 ID、完整工具定义等与本回放无关的字段。first_marker 是本项目对第一个应阻断标记的预期，在导入时独立生成，测试时不从待测代码推导。

[上游声明](../src/test/resources/canitoolcall/THIRD_PARTY_NOTICES.md)涵盖整个上游仓库。这里仅包含四个目录对应的样本和相关许可文本，包括 [Apache-2.0](../src/test/resources/canitoolcall/LICENSE)、[DeepSeek MIT](../src/test/resources/canitoolcall/LICENSES/deepseek-MIT.txt)、[llama.cpp MIT](../src/test/resources/canitoolcall/LICENSES/llama.cpp-MIT.txt)、[Ollama MIT](../src/test/resources/canitoolcall/LICENSES/ollama-MIT.txt) 和 [GLM-5.3](../src/test/resources/canitoolcall/LICENSES/glm-5.3.txt)。8 条源自公开问题的短例保留 NOASSERTION 及其原链接。

需要重建测试数据时，将[固定源码压缩包](https://codeload.github.com/redd34/canitoolcall/tar.gz/381a644482f1624318177b651e0b2da15aaf7a5f)保存在本地，在组件根目录运行 `python3 scripts/import_canitoolcall.py /路径/源码.tar.gz`。[导入脚本](../scripts/import_canitoolcall.py)只读取指定数据与声明，覆盖测试资源，输出样本数和 SHA-256。测试会校验摘要、唯一 ID 和分组数。升级样本时先审阅格式、许可和判定差异，再一起更新摘要与断言。


### 更新 Bellwether

[数据与许可说明](../src/test/resources/bellwether/README.md)和[导入脚本](../scripts/import_bellwether.py)记录上游、选择范围及字段变换。准备含上述文件和 LICENSE 的固定提交目录。执行 `python3 scripts/import_bellwether.py --check /路径/bellwether` 可只读核对，去掉 `--check` 后才会重新生成测试资源。投影文件 SHA-256 为 `a3a6895a70fb24a912d54002de014e9a5b67fe436430250c3bf93e30f82fa601`。有意升级时同时核对许可、来源、数量、摘要与两种模式的期望。测试资源不打入运行 JAR。
