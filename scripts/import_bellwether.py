"""从指定的 Bellwether 目录生成固定测试语料。--check 仅读取和比较。"""
from argparse import ArgumentParser
from hashlib import sha256
import json
from pathlib import Path
from urllib.request import urlopen

REV = "d9ddc1a9394039994aa2f8246bc1e2d5e392112a"
FILES = {
    "qwen3-8b": ("common", "turns"),
    "qwen3-coder-30b-a3b-instruct": ("common",),
    "glm-4.7": ("common", "native"),
    "deepseek-v3.1": ("common", "native", "turns"),
    "deepseek-v3.2": ("common", "turns"),
    "deepseek-v4-flash": ("common", "turns"),
}
DEST = Path(__file__).resolve().parents[1] / "src/test/resources/bellwether"


def project(item, source):
    pieces = item["output_pieces"]
    ref = item["reference"]
    plans = item["chunk_plans"]
    if (item["kind"] != "parse" or item["malformed"] or "".join(pieces) != ref["text"]
            or len(pieces) != len(item["output_ids"]) or not {"whole", "per_token"} <= plans.keys()):
        raise ValueError(f"输出与切分信息不符 {source}")
    for name, plan in plans.items():
        if name in ("whole", "per_token"):
            if plan is not None:
                raise ValueError(f"上游内置切分计划格式变化 {source}")
            continue
        if not plan or not all(type(n) is int and n > 0 for n in plan) or sum(plan) != len(pieces):
            raise ValueError(f"无效的切分计划 {source}")
    tools = [t["function"]["name"] for t in item.get("tools") or []]
    calls = [t["function"] for t in ref["message"].get("tool_calls") or []]
    if any(c["name"] not in tools for c in calls):
        raise ValueError(f"参考调用未声明 {source}")
    return dict(id=item["id"], source=source, model=item["model"], provenance=ref["provenance"],
                tools=tools, calls=calls, pieces=pieces, plans=plans)


def load(root, path, tip):
    if not tip:
        return (root / path).read_bytes()
    # 定期检查只读 12 个样本文件及声明，不拉取完整大仓库或执行上游代码。
    with urlopen("https://raw.githubusercontent.com/smg-project/bellwether/main/" + path, timeout=15) as response:
        raw = response.read(1_048_577)
    if len(raw) > 1_048_576:
        raise ValueError(f"上游文件超过检查范围 {path}")
    return raw


def main(root, check, tip):
    cases = []
    for model, groups in FILES.items():
        for group in groups:
            path = f"fixtures/{model}/parse/{group}.jsonl"
            for i, line in enumerate(load(root, path, tip).splitlines(), 1):
                if line.strip():
                    cases.append(project(json.loads(line), f"{path}#L{i}"))
    if len({r["id"] for r in cases}) != len(cases):
        raise ValueError("Bellwether 样本编号重复")
    plans = sum(len(r["plans"]) for r in cases)
    payload = "".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) + "\n" for r in cases).encode()
    outputs = {"cases.jsonl": payload, "LICENSE": load(root, "LICENSE", tip)}
    print(f"Bellwether {len(cases)} 条，{plans} 个切分计划。SHA-256 {sha256(payload).hexdigest()}")
    if check:
        if any((DEST / path).read_bytes() != data for path, data in outputs.items()):
            raise SystemExit("Bellwether 样本、切分、来源或许可有变化。固定语料未修改，请人工核对。")
        return
    if (len(cases), plans) != (106, 4710):
        raise ValueError("固定集合数量不符")
    DEST.mkdir(parents=True, exist_ok=True)
    for path, content in outputs.items():
        (DEST / path).write_bytes(content)


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, nargs="?", help=f"固定提交 {REV} 的本地根目录")
    parser.add_argument("--check", action="store_true", help="只比较，不接受变化")
    parser.add_argument("--tip", action="store_true", help="只读对比 main 的指定文件，须与 --check 合用")
    args = parser.parse_args()
    if args.tip and (not args.check or args.root) or not args.tip and not args.root:
        parser.error("请提供本地根目录，或使用 --check --tip")
    main(args.root, args.check, args.tip)
