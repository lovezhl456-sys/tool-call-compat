# Bellwether 测试数据声明

Copyright 2026 SMG Team. 本目录的 [LICENSE](LICENSE) 保留上游 Apache License 2.0 全文。

[cases.jsonl](cases.jsonl) 是从 [smg-project/bellwether 固定提交](https://github.com/smg-project/bellwether/tree/d9ddc1a9394039994aa2f8246bc1e2d5e392112a/fixtures) 生成的测试专用衍生文件。2026-12-19 选取 6 个型号的 12 个 parse 文件。每行 `source` 记录原路径和行号，`id`、`model`、`provenance` 保留来源。

[导入脚本](../../../../scripts/import_bellwether.py) 合并记录，仅保存工具名称、参考调用的名称与参数、原始输出片段和切分计划。输出文本可由片段按顺序拼回。已省略请求上下文、词表编号和其他与本测试无关的字段。工具内容只作为数据读取，不会执行。具体文件选择、摘要、离线复现和断言见[社区回归说明](../../../../docs/community-tests.md)。
