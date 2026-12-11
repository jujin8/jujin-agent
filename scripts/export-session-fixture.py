#!/usr/bin/env python3
"""把真实会话导出成上下文压缩评测的 fixture。

为什么需要它
------------
`ContextRecallEvalTest` 的语料在 2026-11-10 是**按真实形状合成**的（当时本机只有一条 35 条消息、
1125 字符的冒烟会话）。合成语料的问题不是不好用，而是"事实埋在哪、多长、多久一轮"都由我们决定 ——
真实会话不会按我们的假设长。这个脚本把"换语料"从一次性手工活变成一条命令。

用法
----
    # 看有哪些会话够格
    python3 scripts/export-session-fixture.py --list

    # 导出（默认阈值：≥8 条消息且 ≥3000 字符 —— 低于这个长度压缩根本不会触发）
    python3 scripts/export-session-fixture.py --out jujin-engine/engine-harness/src/test/resources/eval/context-recall/real

    # 指定账户 / 强制导出短会话（做快速验证时用）
    python3 scripts/export-session-fixture.py --account local --min-chars 0 --out /tmp/fx

脱敏
----
默认对 6 位股票代码做**置换**（不是抹掉：评测需要"事实还在不在"，抹掉就没有事实了）。
置换是确定性的（同码同映射），便于人读；金额、日期、普通数字原样保留 —— 它们才是被考的事实。
若会话含持仓成本等隐私，请先人工过一遍再入库（脚本无法判断"哪个数字敏感"）。

产出的 facts 是**自动挑的候选**（`factsNote` 里写明），入库前请人工确认 2–4 个：
自动挑的往往是"最长的数字"，不一定是结论依赖的那个。
"""
import argparse
import json
import re
import sys
from pathlib import Path

DEFAULT_HOME = Path.home() / ".jujin-agent"

CODE_RE = re.compile(r"(?<!\d)(\d{6})(?!\d)")
NUMBER_RE = re.compile(r"\d+(?:\.\d+)?%?")
DATE_RE = re.compile(r"\b\d{4}-\d{2}-\d{2}\b")

# 6 位代码置换表：同码同映射，避开看起来像指数的 000001（那是平安银行/上证指数的争议位）
_CODE_MAP = {}


def remap_code(code: str) -> str:
    if code not in _CODE_MAP:
        base = 600000 + (int(code) % 9000)
        _CODE_MAP[code] = f"{base:06d}"
    return _CODE_MAP[code]


def sanitize(text: str) -> str:
    return CODE_RE.sub(lambda m: remap_code(m.group(1)), text)


def read_messages(events_file: Path):
    """只取 message 事件（工具结果不进历史，这是设计 —— 见 eval 的 factsLiveInConversation）。"""
    out = []
    with events_file.open(encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                e = json.loads(line)
            except json.JSONDecodeError:
                continue
            if e.get("type") != "message":
                continue
            d = e.get("data") or e
            role, text = d.get("role"), d.get("text")
            if role in ("user", "assistant") and isinstance(text, str) and text.strip():
                out.append({"role": role, "text": text})
    return out


def sessions(home: Path):
    root = home / "accounts"
    if not root.is_dir():
        return []
    found = []
    for ev in root.glob("*/sessions/*/events.jsonl"):
        found.append(ev)
    return sorted(found)


def candidates(facts_pool, limit=4):
    """挑"最像事实"的候选：日期 > 带两位小数的数 > 长数字 > 代码。"""
    seen, picked = set(), []
    for text in reversed(facts_pool):          # 靠后的更可能被压缩吃掉 → 优先考它
        for pat in (DATE_RE, re.compile(r"\d+\.\d{2,}"), NUMBER_RE, CODE_RE):
            for m in pat.findall(text):
                tok = m if isinstance(m, str) else m
                if tok in seen or len(tok) < 2:
                    continue
                seen.add(tok)
                picked.append(tok)
                if len(picked) >= limit:
                    return picked
    return picked


def to_case(ev: Path, min_messages: int, min_chars: int, budget_ratio: float):
    msgs = read_messages(ev)
    total = sum(len(m["text"]) for m in msgs)
    if len(msgs) < min_messages or total < min_chars:
        return None
    parts = ev.parts
    account = parts[parts.index("accounts") + 1]
    session = parts[parts.index("sessions") + 1]
    clean = [{"role": m["role"], "text": sanitize(m["text"])} for m in msgs]
    facts = candidates([m["text"] for m in clean])
    budget = max(400, int(total * budget_ratio))
    return {
        "id": f"real-{account}-{session}".replace("/", "-"),
        "source": "real",
        "note": f"真实会话 {account}/{session}：{len(msgs)} 条消息 / {total} 字符；"
                f"预算 {budget}（≈总长 {int(budget_ratio * 100)}%）。代码已置换，数字原样。",
        "factsNote": "facts 是脚本自动挑的候选，入库前请人工确认 2–4 个（结论依赖的那个才算）",
        "expect": "keep",
        "budget": budget,
        "facts": facts,
        "messages": clean,
    }


def main():
    ap = argparse.ArgumentParser(description="把真实会话导出成 context-recall fixture")
    ap.add_argument("--home", type=Path, default=DEFAULT_HOME)
    ap.add_argument("--account", help="只导出该账户")
    ap.add_argument("--out", type=Path, help="输出目录（不存在会创建）")
    ap.add_argument("--min-messages", type=int, default=8)
    ap.add_argument("--min-chars", type=int, default=3000,
                    help="低于这个长度压缩不会触发（默认 3000；调试可设 0）")
    ap.add_argument("--budget-ratio", type=float, default=0.35)
    ap.add_argument("--list", action="store_true", help="只列会话，不导出")
    args = ap.parse_args()

    evs = sessions(args.home)
    if not evs:
        sys.exit(f"没找到会话：{args.home}/accounts/*/sessions/*/events.jsonl")

    exported = 0
    for ev in evs:
        msgs = read_messages(ev)
        total = sum(len(m["text"]) for m in msgs)
        parts = ev.parts
        account = parts[parts.index("accounts") + 1]
        if args.account and account != args.account:
            continue
        fits = len(msgs) >= args.min_messages and total >= args.min_chars
        if args.list:
            print(f"{'✅' if fits else '· '} {account:8s} {ev.parent.name:20s} "
                  f"{len(msgs):4d} 条 / {total:6d} 字符")
            continue
        if not fits or not args.out:
            continue
        case = to_case(ev, args.min_messages, args.min_chars, args.budget_ratio)
        args.out.mkdir(parents=True, exist_ok=True)
        target = args.out / f"{case['id']}.json"
        target.write_text(json.dumps(case, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        exported += 1
        print(f"导出 {target}（{len(case['messages'])} 条消息，facts={case['facts']}）")

    if args.list:
        return
    if not args.out:
        sys.exit("需要 --out 指定输出目录（或用 --list 只看有哪些会话）")
    if exported == 0:
        print(f"没有会话达到阈值（≥{args.min_messages} 条消息且 ≥{args.min_chars} 字符）；"
              f"用 --list 看现状，或用 --min-chars 0 强制导出做快速验证")


if __name__ == "__main__":
    main()
