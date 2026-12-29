"""从发布过的 JAR 编译一次独立调用方，再切换到候选包验证兼容性。"""
from hashlib import sha256
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]


def runtime(project):
    version = ET.parse(project / 'pom.xml').findtext('{*}version')
    jar = project / 'target' / f'tool-call-compat-{version}.jar'
    deps = (project / 'target/classpath.txt').read_text().strip().split(os.pathsep)
    if not jar.is_file() or any(not Path(dep).is_file() or Path(dep).name.startswith('tool-call-compat-')
                                for dep in deps):
        raise SystemExit(f'{project.name} 缺少运行时依赖或包含另一份待测组件')
    print(jar.name, sha256(jar.read_bytes()).hexdigest(), flush=True)
    return version, os.pathsep.join([str(jar), *deps])


def check_programs(classes, examples, classpath):
    def invoke(name, args, expected, sample=None):
        output = subprocess.check_output(
            ['java', '-cp', str(classes) + os.pathsep + classpath, name, *args],
            cwd=classes, text=True, timeout=30, input=sample or '')
        if output.strip() != expected:
            raise SystemExit(f'{name} {args} 返回了非预期结果 {output!r}')

    for name, expected in [('chat', 'NATIVE'), ('responses', 'NATIVE'),
                           ('qwen', 'REVIEW'), ('deepseek', 'REVIEW')]:
        sample = (examples / f'{name}.sse').read_text(encoding='utf-8')
        invoke('ReadStream', ['responses' if name == 'responses' else 'chat'],
               f'{expected} count=1', sample)
    for backup, expected in [('chat', 'NATIVE'), ('glm', 'BLOCKED TOOL_MARKUP STOP')]:
        invoke('GuardedFallback', [examples / 'qwen.sse', examples / f'{backup}.sse'],
               f'PRIMARY BLOCKED TOOL_MARKUP\nBACKUP {expected}')
    invoke('DispatchConsumer', [], 'dispatch OK')


def main(previous):
    base_version, before = runtime(previous)
    current_version, after = runtime(ROOT)
    if base_version not in ('0.4.0', '0.4.1', '0.4.2') or current_version == base_version:
        raise SystemExit('基线须为 0.4.0、0.4.1 或 0.4.2，待交付的 JAR 须使用独立版本')
    examples = previous / 'examples'
    with tempfile.TemporaryDirectory() as directory:
        classes = Path(directory)
        subprocess.run(['javac', '-encoding', 'UTF-8', '-cp', before, '-d', classes,
                        examples / 'ReadStream.java', examples / 'GuardedFallback.java',
                        ROOT / 'tests/compat/DispatchConsumer.java'], cwd=classes, check=True)
        for classpath in (before, after):
            check_programs(classes, examples, classpath)
    print(f'{base_version} → {current_version}，旧调用方通过 4 个流式样例、2 个回退场景与派发检查')


if __name__ == '__main__':
    if len(sys.argv) != 2:
        raise SystemExit('用法为 python3 scripts/check_upgrade.py 旧版源码目录')
    main(Path(sys.argv[1]).resolve())
