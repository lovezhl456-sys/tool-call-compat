"""隔离检查报告发现与编译依赖，不改动项目的真实构建结果。"""
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch
from xml.etree import ElementTree

from scripts import check_regression as checks


class RegressionChecksTest(TestCase):
    first = "dev.toolcall.compat.alpha.SplitTest"
    second = "dev.toolcall.compat.beta.SplitTest"

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        for key, value in (("ROOT", self.root), ("MINIMUM", {})):
            override = patch.object(checks, key, value)
            override.start()
            self.addCleanup(override.stop)
        for name in (self.first, self.second):
            source = self.root / "src/test/java" / (name.replace(".", "/") + ".java")
            source.parent.mkdir(parents=True, exist_ok=True)
            source.touch()

    def report(self, name, *, declared=None, skipped=0, count=1):
        suite = ElementTree.Element("testsuite", name=declared or name, tests=str(count),
                                    skipped=str(skipped), errors="0", failures="0")
        for i in range(count):
            ElementTree.SubElement(suite, "testcase", classname=name, name=f"case{i}")
        target = self.root / "target/surefire-reports" / f"TEST-{name}.xml"
        target.parent.mkdir(parents=True, exist_ok=True)
        ElementTree.ElementTree(suite).write(target)

    def test_missing_subpackage_report_cannot_hide_behind_same_simple_name(self):
        self.report(self.first)
        with self.assertRaisesRegex(SystemExit, "缺少 .*beta.SplitTest"):
            checks.all_suites()

    def test_same_simple_names_have_independent_counts(self):
        self.report(self.first)
        self.report(self.second, count=2)
        self.assertEqual({self.first, self.second}, checks.discover_suites())
        with patch.object(checks, "compiled_dependencies", return_value={}), patch("builtins.print") as log:
            checks.all_suites()
            log.assert_called_once_with("已检查 2 个测试套件，共 3 项")

    def test_wrong_package_and_skipped_report_are_rejected(self):
        self.report(self.first)
        for options in ({"declared": self.first}, {"skipped": 1}):
            with self.subTest(options=options):
                self.report(self.second, **options)
                with self.assertRaisesRegex(SystemExit, "beta.SplitTest 用例"):
                    checks.all_suites()

    def test_missing_and_reduced_required_suite_are_rejected(self):
        checks.MINIMUM["dev.toolcall.compat.SplitTest"] = 1
        with self.assertRaisesRegex(SystemExit, "缺少必需"):
            checks.all_suites()
        checks.MINIMUM.clear()
        checks.MINIMUM[self.first] = 2
        self.report(self.first)
        with self.assertRaisesRegex(SystemExit, "回归数量减少"):
            checks.all_suites()

    def test_compiled_nested_reference_keeps_both_package_names(self):
        fixture = "dev.toolcall.compat.support.Shared"
        graph = checks.dependency_graph([
            f"  {self.first}$Input  ->  {fixture}  test-classes",
            f"  {self.second}$1  ->  {fixture}$Data  test-classes",
        ])
        checks.check_fixture_dependencies(checks.discover_suites(), graph)
        graph = checks.dependency_graph([f"  {self.first}$Input  ->  {self.second}$Part  test-classes"])
        with self.assertRaisesRegex(SystemExit, "alpha.SplitTest .*beta.SplitTest"):
            checks.check_fixture_dependencies(checks.discover_suites(), graph)
