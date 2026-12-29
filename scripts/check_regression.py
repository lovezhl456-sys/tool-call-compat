"""核对实际执行的回归用例。--all 还检查所有本地套件和共享测试夹具。"""
import argparse
import json
from pathlib import Path
import subprocess
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "dev.toolcall.compat"
# 用全限定名锁定基线，避免同名的子包测试替代原套件。新套件仍会自动发现。
MINIMUM_BY_NAME = {
    "ArkStreamTest": 8, "SeedXmlTest": 8, "SeedCorpusTest": 63,
    "BellwetherTest": 106, "ChatPartsTest": 5, "CommunityCorpusTest": 255, "ContentTest": 32,
    "DispatchChecksTest": 12, "DispatchConditionsTest": 41, "DispatchSchemaTest": 26,
    "FencedExamplesTest": 26, "GuardedTest": 35, "PrivacyTest": 6, "ProtocolTest": 23,
    "ResponsesTest": 8, "chat.ToolNameTest": 24,
}
MINIMUM = {f"{PACKAGE}.{name}": count for name, count in MINIMUM_BY_NAME.items()}


def report_count(name, expected_class, expected=None):
    report = ROOT / "target/surefire-reports" / f"TEST-{expected_class}.xml"
    if not report.is_file():
        raise SystemExit(f"缺少 {name} 测试报告")
    suite = ElementTree.parse(report).getroot()
    executed = suite.findall("testcase")
    if expected is None:
        expected = len(executed)
    if (suite.get("name") != expected_class or any(item.get("classname") != expected_class for item in executed)
            or expected < 1 or int(suite.attrib["tests"]) != expected or len(executed) != expected
            or len({item.attrib["name"] for item in executed}) != expected
            or any(int(suite.attrib[key]) for key in ("skipped", "failures", "errors"))
            or any(item.tag in {"skipped", "failure", "error"} for item in suite.iter())):
        raise SystemExit(f"{name} 用例存在缺失、重复、跳过、失败或执行错误")
    return len(executed)


def verify(name, suite_name, expected):
    data = ROOT / "src/test/resources" / name.lower() / "cases.jsonl"
    cases = [json.loads(line)["id"] for line in data.read_text(encoding="utf-8").splitlines()]
    if len(cases) != expected or not all(cases) or len(set(cases)) != expected:
        raise SystemExit(f"{name} 样本数异常或 ID 缺失、重复")
    qualified = f"{PACKAGE}.{suite_name}"
    print(f"{name}: {report_count(name, qualified, expected)}/{expected}")


def dependency_graph(lines):
    """保留子包，内部类及匿名类的依赖归入各自的顶层类。"""
    graph = {}
    for line in lines:
        fields = line.split()
        if len(fields) < 3 or fields[1] != "->":
            continue
        source, target = (fields[i].split("$", 1)[0] for i in (0, 2))
        if source != target:
            graph.setdefault(source, set()).add(target)
    return graph


def compiled_dependencies(directory):
    result = subprocess.run(
        ["jdeps", "-verbose:class", "-filter:none", str(directory)],
        text=True, stdout=subprocess.PIPE, check=True,
    )
    return dependency_graph(result.stdout.splitlines())


def check_module_dependencies():
    classes = ROOT / "target/classes"
    graph = compiled_dependencies(classes)
    prohibited = {
        "DispatchSchema": {"ArgumentChecks"},
        "SchemaDefinition": {"ArgumentChecks", "DispatchSchema"},
        "ValueConstraints": {"ArgumentChecks", "DispatchSchema", "SchemaDefinition"},
        "ToolMarkers": {"ContentFilter", "ChatFrames", "ResponseFrames"},
        "ChatContent": {"ChatFrames", "ResponseFrames"},
        "ContentFilter": {"ChatContent", "ChatFrames", "ResponseFrames"},
        "CallContext": {"ContentFilter", "ChatFrames", "ResponseFrames"},
    }
    for source, forbidden in prohibited.items():
        qualified = f"{PACKAGE}.{source}"
        if qualified not in graph:
            raise SystemExit(f"缺少 {source} 编译依赖，请先执行 mvn verify")
        unexpected = graph[qualified] & {f"{PACKAGE}.{name}" for name in forbidden}
        if unexpected:
            raise SystemExit(f"{source} 反向依赖 {sorted(unexpected)}")

    # 引用 Call、Failure 等嵌套类型也会让 jdeps 列出外层类。用 JVM 描述符单独检查实例依赖。
    descriptors = subprocess.run(
        ["javap", "-p", "-s", "-classpath", str(classes),
         *(f"{PACKAGE}.{name}" for name in ("ChatFrames", "ChatContent", "ResponseFrames", "ContentFilter",
                                            "CallContext", "XmlCapture", "Capture$Bare"))],
        text=True, stdout=subprocess.PIPE, check=True,
    )
    if "Ldev/toolcall/compat/ToolCallStream;" in descriptors.stdout:
        raise SystemExit("协议和正文解析不能依赖完整 ToolCallStream 实例")
    print("参数校验、标记表及流解析依赖方向正常")


def discover_suites():
    source = ROOT / "src/test/java"
    return {".".join(file.relative_to(source).with_suffix("").parts)
            for file in source.rglob("*Test.java")}


def check_fixture_dependencies(tests, graph):
    # 基于编译结果检查，覆盖静态导入和跨包引用，允许共享独立夹具。
    for source, references in graph.items():
        used = (references & tests) - {source}
        if used:
            raise SystemExit(f"{source} 直接依赖测试 {sorted(used)}，请使用独立测试夹具")


def all_suites():
    tests = discover_suites()
    missing = MINIMUM.keys() - tests
    if missing:
        raise SystemExit(f"缺少必需的测试套件 {sorted(missing)}")
    total = 0
    for suite in sorted(tests):
        count = report_count(suite, suite)
        if count < MINIMUM.get(suite, 1):
            raise SystemExit(f"{suite} 的回归数量减少，请核对覆盖范围")
        total += count
    check_fixture_dependencies(tests, compiled_dependencies(ROOT / "target/test-classes"))
    print(f"已检查 {len(tests)} 个测试套件，共 {total} 项")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--all", action="store_true")
    options = parser.parse_args()
    verify("CanIToolCall", "CommunityCorpusTest", 255)
    verify("Bellwether", "BellwetherTest", 106)
    if options.all:
        verify("Seed", "SeedCorpusTest", 63)
        all_suites()
        check_module_dependencies()
