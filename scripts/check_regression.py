"""CI 校验实际执行的社区用例，防止 Surefire 配置变化导致静默漏跑。"""
import json
from pathlib import Path
from xml.etree import ElementTree

root = Path(__file__).resolve().parents[1]
data = root / "src/test/resources/canitoolcall/cases.jsonl"
report = root / "target/surefire-reports/TEST-dev.toolcall.compat.CommunityCorpusTest.xml"
cases = [json.loads(line)["id"] for line in data.read_text(encoding="utf-8").splitlines()]
expected = len(cases)
if not expected or not all(cases) or len(set(cases)) != expected:
    raise SystemExit("CanIToolCall 样本为空或 ID 缺失、重复")
suite = ElementTree.parse(report).getroot()
executed = suite.findall("testcase")
if (int(suite.attrib["tests"]) != expected or len(executed) != expected
        or len({item.attrib["name"] for item in executed}) != expected
        or any(int(suite.attrib[key]) for key in ("skipped", "failures", "errors"))
        or any(item.tag in {"skipped", "failure", "error"} for item in suite.iter())):
    raise SystemExit("CanIToolCall 用例存在缺失、跳过、失败或执行错误")
print(f"CanIToolCall: {expected}/{expected}")
