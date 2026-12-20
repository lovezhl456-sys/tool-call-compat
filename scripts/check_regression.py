"""核对实际执行的回归用例。--all 还检查所有本地套件和共享测试夹具。"""
import argparse
import json
from pathlib import Path
import re
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]


def report_count(name, suite_name, expected=None):
    report = ROOT / "target/surefire-reports" / f"TEST-dev.toolcall.compat.{suite_name}.xml"
    if not report.is_file():
        raise SystemExit(f"缺少 {name} 测试报告")
    suite = ElementTree.parse(report).getroot()
    executed = suite.findall("testcase")
    expected_class = f"dev.toolcall.compat.{suite_name}"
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
    print(f"{name}: {report_count(name, suite_name, expected)}/{expected}")


def all_suites():
    source = ROOT / "src/test/java/dev/toolcall/compat"
    tests = {file.stem for file in source.glob("*Test.java")}
    required = {"DispatchChecksTest": 12, "DispatchConditionsTest": 41, "FencedExamplesTest": 26,
                "CommunityCorpusTest": 255, "BellwetherTest": 106}
    if not required.keys() <= tests:
        raise SystemExit("缺少必需的测试套件")
    total = 0
    for suite in sorted(tests):
        count = report_count(suite, suite)
        if count < required.get(suite, 1):
            raise SystemExit(f"{suite} 的回归数量减少，请核对覆盖范围")
        total += count
    for file in source.glob("*.java"):
        # 共用事件、消息和终态构造逻辑放在测试夹具，避免依赖用例的运行顺序。
        references = set(re.findall(r"\b([A-Za-z_$][\w$]*Test)\s*\.", file.read_text(encoding="utf-8")))
        if (references & tests) - {file.stem}:
            raise SystemExit(f"{file.name} 直接依赖其他用例，请使用独立测试夹具")
    print(f"已检查 {len(tests)} 个测试套件，共 {total} 项")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--all", action="store_true")
    options = parser.parse_args()
    verify("CanIToolCall", "CommunityCorpusTest", 255)
    verify("Bellwether", "BellwetherTest", 106)
    if options.all:
        all_suites()
