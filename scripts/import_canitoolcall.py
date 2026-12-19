"""从固定提交的源码包生成回放数据。只读取数据与声明，不执行上游代码。"""
from argparse import ArgumentParser
from hashlib import sha256
import json
from pathlib import Path
import tarfile

REV = "381a644482f1624318177b651e0b2da15aaf7a5f"
FAMILIES = {"deepseek", "glm", "qwen3-hermes", "qwen3-xml"}
NOTICES = {"LICENSE", "THIRD_PARTY_NOTICES.md", "LICENSES/deepseek-MIT.txt",
           "LICENSES/glm-5.3.txt", "LICENSES/llama.cpp-MIT.txt", "LICENSES/ollama-MIT.txt"}
# 本批样本中首次出现的工具标记。预期只在导入时确定，测试不调用组件生成答案。
OPENERS = ("<tool_call>", "<function=", "<｜DSML｜", "<｜tool▁calls▁begin｜>")
DEST = Path(__file__).resolve().parents[1] / "src/test/resources/canitoolcall"


def project(row, source):
    text = row["raw_output"]
    first = min((s for s in OPENERS if s in text), key=text.index, default=None)
    return dict(id=row["id"], raw_output=text, tools=[t["function"]["name"] for t in row["tools"]],
                first_marker=first, source=source, provenance=row["provenance"])


def main(archive, check):
    cases, notices = [], {}
    with tarfile.open(archive, "r:gz") as package:
        for entry in package:
            if not entry.isfile():
                continue
            root, _, path = entry.name.partition("/")
            if root != "canitoolcall-" + REV and not (check and root == "canitoolcall-main"):
                raise ValueError("归档不是指定提交")
            if path in NOTICES:
                notices[path] = package.extractfile(entry).read()
            if path.endswith(".jsonl") and path.rpartition("/")[0] in {"fixtures/" + f for f in FAMILIES}:
                for line, data in enumerate(package.extractfile(entry), 1):
                    if data.strip():
                        cases.append(project(json.loads(data), f"{path}#L{line}"))
    if not cases or len({r["id"] for r in cases}) != len(cases) or notices.keys() != NOTICES:
        raise ValueError("样本或声明缺失、重复")
    if check:
        # 上游归档只在内存中比较，不执行代码、不解包到项目、不自动接受新预期。
        with (DEST / "cases.jsonl").open(encoding="utf-8") as saved:
            current = {item["id"]: item for item in map(json.loads, saved)}
        upstream = {item["id"]: item for item in cases}
        added = upstream.keys() - current.keys()
        removed = current.keys() - upstream.keys()
        changed = [key for key in current.keys() & upstream.keys() if current[key] != upstream[key]]
        declarations = [p for p in NOTICES if (DEST / p).read_bytes() != notices[p]]
        print(f"本地 {len(current)}，上游 {len(upstream)}。新增 {len(added)}，移除 {len(removed)}，"
              f"内容或来源变化 {len(changed)}，声明变化 {len(declarations)}。")
        if added or removed or changed or declarations:
            raise SystemExit("上游有变化。请按 docs/community-tests.md 核对差异，固定样本未修改。")
        return
    if len(cases) != 255:
        raise ValueError("样本或声明缺失、重复")
    cases.sort(key=lambda r: r["id"])
    data = "".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) + "\n" for r in cases)
    DEST.mkdir(parents=True, exist_ok=True)
    for name, content in notices.items():
        file = DEST / name
        file.parent.mkdir(exist_ok=True)
        file.write_bytes(content)
    (DEST / "cases.jsonl").write_bytes(data.encode())
    print(len(cases), sha256(data.encode()).hexdigest())


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="只读对比，差异返回非零状态")
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    main(args.archive, args.check)
