"""从两个固定快照投影 Seed-OSS 测试数据，不执行上游代码。"""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re

MODEL = "ByteDance-Seed/Seed-OSS-36B-Instruct"
CAN_REV = "39d38ba12af4a8a77d6b7f3b527a53c7fdde6bd3"
BELL_REV = "d9ddc1a9394039994aa2f8246bc1e2d5e392112a"
DEST = Path(__file__).resolve().parents[1] / "src/test/resources/seed/cases.jsonl"
# 固定样本中每个外层块只有一个函数。候选只校对原始字段，不推断 Python 或 JSON 类型。
BLOCK = re.compile(r"<seed:tool_call>\s*<function=([^>]+)>\s*(.*?)</function>\s*</seed:tool_call>", re.S)
FIELD = re.compile(r"<parameter=([^>]+)>(.*?)</parameter>", re.S)


def project(row, source, bell):
    if bell:
        message = row["reference"]["message"]
        raw = row["reference"]["text"]
        names = [c["function"]["name"] for c in message.get("tool_calls", [])]
        parts, plans = row["output_pieces"], row["chunk_plans"]
        if (row["model"] != MODEL or row["kind"] != "parse" or row["malformed"]
                or "".join(parts) != raw or not {"whole", "per_token"} <= plans.keys()):
            raise ValueError(source)
        for key, plan in plans.items():
            if key in ("whole", "per_token"):
                if plan is not None:
                    raise ValueError(source)
            elif not plan or not all(type(n) is int and n > 0 for n in plan) or sum(plan) != len(parts):
                raise ValueError(source)
    else:
        if row["models"] != [MODEL] or row["provenance"]["license"] not in ("Apache-2.0", "MIT"):
            raise ValueError(source)
        raw = row["raw_output"]
        names = [c["name"] for c in (row.get("expected") or {}).get("tool_calls", [])]
        parts, plans = [raw], {"whole": None, "per_codepoint": None}
    tools = [x["function"]["name"] for x in row.get("tools") or []]
    body = raw.partition("</seed:think>")[2] if raw.startswith("<seed:think>") else raw
    kind = "REVIEW" if names else "TEXT"
    arguments = []
    if row["id"].endswith("truncated-in-reasoning"):
        kind = "INCOMPLETE"
    elif "/truncated.jsonl#" in source:
        kind = "PARTIAL_MARKUP"
    else:
        blocks = BLOCK.findall(body)
        if [name for name, _ in blocks] != names or not set(names) <= set(tools):
            raise ValueError(source)
        for _, params in blocks:
            fields = FIELD.findall(params)
            if len(fields) != len(dict(fields)) or FIELD.sub("", params).strip():
                raise ValueError(source)
            arguments.append(dict(fields))
    return dict(id=row["id"], source=source, tools=tools, names=names, kind=kind,
                arguments=arguments, visible=BLOCK.sub("", body), pieces=parts, plans=plans)


def load(root, folder, groups, bell):
    for group in groups:
        path = Path(folder) / (group + ".jsonl")
        for number, line in enumerate((root / path).read_text(encoding="utf-8").splitlines(), 1):
            if line.strip():
                yield project(json.loads(line), f"{path.as_posix()}#L{number}", bell)


def main(can, bell, check):
    rows = list(load(can, "fixtures/seed-oss", ("imported", "rendered", "truncated"), False))
    if len(rows) != 30:
        raise ValueError("CanIToolCall 样本数变化")
    rows.extend(load(bell, "fixtures/seed-oss-36b-instruct/parse", ("common", "native", "turns"), True))
    if len(rows) != 63 or len({r["id"] for r in rows}) != len(rows):
        raise ValueError("样本缺失或重复")
    data = "".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) + "\n" for r in rows).encode()
    if check:
        if data != DEST.read_bytes():
            raise SystemExit("投影与已登记数据不一致")
    else:
        DEST.parent.mkdir(parents=True, exist_ok=True)
        DEST.write_bytes(data)
    print(f"Seed-OSS {len(rows)} 条，SHA-256 {sha256(data).hexdigest()}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("can", type=Path, help="CanIToolCall 源码目录 " + CAN_REV)
    parser.add_argument("bell", type=Path, help="Bellwether 源码目录 " + BELL_REV)
    parser.add_argument("--check", action="store_true", help="只读校对")
    args = parser.parse_args()
    main(args.can, args.bell, args.check)
