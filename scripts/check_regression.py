"""核对两个社区回归套件实际执行的用例，避免静默缺失或跳过。"""
import json
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]


def verify(name, suite_name, expected):
    data = ROOT / "src/test/resources" / name.lower() / "cases.jsonl"
    report = ROOT / "target/surefire-reports" / f"TEST-dev.toolcall.compat.{suite_name}.xml"
    cases = [json.loads(line)["id"] for line in data.read_text(encoding="utf-8").splitlines()]
    if len(cases) != expected or not all(cases) or len(set(cases)) != expected:
        raise SystemExit(f"{name} 样本数异常或 ID 缺失、重复")
    if not report.is_file():
        raise SystemExit(f"缺少 {name} 测试报告")
    suite = ElementTree.parse(report).getroot()
    executed = suite.findall("testcase")
    expected_class = f"dev.toolcall.compat.{suite_name}"
    if (suite.get("name") != expected_class or any(item.get("classname") != expected_class for item in executed)
            or int(suite.attrib["tests"]) != expected or len(executed) != expected
            or len({item.attrib["name"] for item in executed}) != expected
            or any(int(suite.attrib[key]) for key in ("skipped", "failures", "errors"))
            or any(item.tag in {"skipped", "failure", "error"} for item in suite.iter())):
        raise SystemExit(f"{name} 用例存在缺失、重复、跳过、失败或执行错误")
    print(f"{name}: {expected}/{expected}")


if __name__ == "__main__":
    verify("CanIToolCall", "CommunityCorpusTest", 255)
    verify("Bellwether", "BellwetherTest", 106)
