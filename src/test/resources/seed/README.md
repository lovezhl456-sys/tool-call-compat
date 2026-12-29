# Seed-OSS-36B-Instruct 固定回放

2026-12-29。此目录只含测试数据。[cases.jsonl](cases.jsonl) 为下列两个固定版本的衍生文件，合计 63 条，均归属 `ByteDance-Seed/Seed-OSS-36B-Instruct`。不能据此统计豆包商业模型的在线表现。

| 来源 | 范围 | 许可与声明 |
|---|---|---|
| [CanIToolCall](https://github.com/redd34/canitoolcall/tree/39d38ba12af4a8a77d6b7f3b527a53c7fdde6bd3/fixtures/seed-oss) | rendered 20 条、truncated 6 条、imported 4 条 | [该版声明](https://github.com/redd34/canitoolcall/blob/39d38ba12af4a8a77d6b7f3b527a53c7fdde6bd3/THIRD_PARTY_NOTICES.md)列明字节模板为 [Apache-2.0](../canitoolcall/LICENSE)。4 条 llama.cpp 测试为 [MIT](../canitoolcall/LICENSES/llama.cpp-MIT.txt)，Copyright (c) 2023-2026 The ggml authors。 |
| [Bellwether](https://github.com/smg-project/bellwether/tree/d9ddc1a9394039994aa2f8246bc1e2d5e392112a/fixtures/seed-oss-36b-instruct/parse) | common 15 条、native 6 条、turns 12 条 | Copyright 2026 SMG Team，[Apache-2.0](../bellwether/LICENSE)。仅采用三个普通 JSONL 文件，未引入压缩数据集。 |

[导入脚本](../../../../scripts/import_seed.py)按路径和行号记录来源，保留原输出分片、工具名称、预期函数顺序和切分计划。省略请求、词表编号和完整工具定义。额外从固定语料提取参数的原始字面值和可见正文，供测试独立核对候选。示例中的模拟推理和工具参数只作数据使用，不执行工具。

在仓库根目录，传入与上表提交一致的两个快照目录，执行 `python3 scripts/import_seed.py CAN_ROOT BELL_ROOT --check`。去掉 `--check` 会生成本文件夹的测试数据。快照升级时人工核对范围、许可和判据，同步更新 [SeedCorpusTest](../../java/dev/toolcall/compat/SeedCorpusTest.java) 中的摘要、套件最低数量及文档。每次构建回放固定数据，不需要下载快照。
