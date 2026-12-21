# Tool Call Compat · 开发与验证

## 示例改动 · 修复分片中工具标记泄漏

1. 先按[使用示例](usage.md)建立基线。保留输入协议和工具白名单，只改变切分点。使用固定样本分别测试完整内容、标签间断开、流提前结束。
2. 分开检查已回调的文字、最终类别、候选数量和异常码。兼容模式可以产出候选。`guarded` 模式遇到被禁止的标记会抛出 `BlockedText` 并关闭该实例，宿主要停止旧尝试、丢弃未确认草稿。
3. 复用 [StreamFixtures](../../src/test/java/dev/toolcall/compat/StreamFixtures.java)，不要把别的测试类当公共库。基础与派发校验共用 [ValueConstraints](../../src/main/java/dev/toolcall/compat/ValueConstraints.java)，不反向依赖上层。
4. 用新构建结果重跑使用页的构建和完整性检查。不要用旧的 Surefire 报告代替本轮执行。

## 变更公开接口时

核对[协议设计](../design.md)、[安全约束](../../SECURITY.md)和[社区用例来源](../community-tests.md)。按 [CI](../../.github/workflows/regression.yml) 固定的旧版本编译[调用方](../../tests/compat/DispatchConsumer.java)，用[升级检查](../../scripts/check_upgrade.py)只替换运行 JAR，保持旧调用方字节码。

仅有当前 ZIP 时可跑常规样例与完整回归。取得旧版本源码是跨版本验证的额外条件。不要替其他宿主仓库自动升级锁定的依赖。

[查找源码](code-map.md) · [选择任务提示词](prompts.md)

[文档目录](README.md) · [项目约定](../../AGENTS.md) · [项目首页](../../README.md)
