#!/usr/bin/env python3
"""文档受控数字守卫 —— README/AGENTS 里的计数必须与代码一致。

背景（P1-7）：模块数、DAG 节点数、路由数这类数字在文档里手写，漂移一次就会
误导 onboarding 与架构判断（审计时已抓到多处：17 模块写成 15、46 节点写成 40、
154 条路由写成 95）。这份守卫只校验"能被代码算出来"的几个数字，
其余叙述性内容不参与比对 —— 宁可少管，也不要管出误报。

用法：python3 scripts/check-docs.py   （verify 里跑；不一致即非零退出）
"""
import json
import re
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
failures = []


def read(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


def line_of(text: str, pos: int) -> int:
    return text.count("\n", 0, pos) + 1


def check_group(rel: str, pattern: str, expected: list, what: str) -> None:
    """按顺序比对正则分组里的数字；找不到受控数字本身也算失败。"""
    text = read(rel)
    m = re.search(pattern, text, re.MULTILINE)
    if not m:
        failures.append(rel + ": 找不到" + what + "（受控数字缺失，守卫无法校验）")
        return
    got = [int(g) for g in m.groups()]
    if got != list(expected):
        failures.append(
            rel + ":" + str(line_of(text, m.start())) + " " + what
            + " 写 " + "/".join(str(g) for g in got)
            + "，实际 " + "/".join(str(e) for e in expected))


# ── 1) 顶层工程数与全 reactor POM 数 ──
modules = re.findall(r"<module>([^<]+)</module>", read("pom.xml"))
module_count = len(modules)
pom_count = len([p for p in Path(".").rglob("pom.xml") if "target" not in p.parts])
check_group("README.md", r"## 项目结构（(\d+) 个顶层工程 / (\d+) 个 Maven reactor 项目）",
            [module_count, pom_count], "顶层工程/Reactor 项目数")
check_group("AGENTS.md", r"^(\d+) 个顶层工程，共 (\d+) 个 Maven reactor 项目", [module_count, pom_count], "顶层工程/Reactor 项目数")

# ── 2) 诊断 DAG：节点总数、类型分布、分析师数 ──
dag = json.loads(read("jujin-engine/engine-assess/src/main/resources/graphs/stock-diagnosis.json"))
nodes = dag.get("nodes", [])
kinds = Counter(str(n.get("type", "")) for n in nodes)
analyst_count = len([n for n in nodes if str(n.get("id", "")).startswith("analyst_")])
check_group("README.md", r"（(\d+) 节点 DAG、(\d+) 分析师", [len(nodes), analyst_count], "DAG 节点/分析师数")
check_group(
    "AGENTS.md",
    r"共 (\d+) 节点（(\d+) activity / (\d+) parallel / (\d+) exclusive / start·end 各 (\d+)）.*?(\d+) 位分析师",
    [len(nodes), kinds.get("activity", 0), kinds.get("parallel", 0),
     kinds.get("exclusive", 0), kinds.get("start", 0), analyst_count],
    "DAG 节点/类型/分析师数",
)

# ── 3) 路由：注册条数与唯一路径数（与 AGENTS 的 grep 口径一致）──
route_calls = 0
route_paths = set()
for f in (ROOT / "jujin-local/local-http/src/main/java").rglob("*.java"):
    text = f.read_text(encoding="utf-8")
    route_calls += len(re.findall(r"Route\.(?:get|post|put|delete|patch)\(", text))
    route_paths.update(re.findall(r"Route\.(?:get|post|put|delete|patch)\(\"([^\"]+)\"", text))
check_group("AGENTS.md", r"（(\d+) 条注册 / (\d+) 个唯一路径）",
            [route_calls, len(route_paths)], "路由数")


# ── 4) 运行手册里的 Maven -pl 模块路径必须存在（归档文档不参与）──
# 命令里的模块路径最容易在拆模块后过期；只检查含 jujin-*/ 的 token，
# 避免把 -pl <path> 这类占位符误报。
RUNBOOK_DOCS = [ROOT / "README.md", ROOT / "AGENTS.md", ROOT / "ROADMAP.md"]
RUNBOOK_DOCS += sorted((ROOT / "docs").glob("*.md"))
# 可执行运行手册也使用 -pl；脚本/CI 里的模块路径同样必须存在。
RUNBOOK_DOCS += sorted((ROOT / "scripts").glob("*.sh"))
RUNBOOK_DOCS += sorted((ROOT / ".github" / "workflows").glob("*.yml"))
RUNBOOK_PL = re.compile(r"-pl\s+([^\s\\`]+)")


def check_runbook_pl_paths() -> None:
    for doc in RUNBOOK_DOCS:
        if not doc.is_file():
            continue
        text = doc.read_text(encoding="utf-8")
        for m in RUNBOOK_PL.finditer(text):
            raw = m.group(1).strip("'\"")
            for item in raw.split(","):
                item = item.strip()
                if not item or item.startswith(("<", "$")):
                    continue
                if not item.startswith("jujin-"):
                    continue
                if not (ROOT / item / "pom.xml").is_file():
                    failures.append(
                        str(doc.relative_to(ROOT)) + ":" + str(line_of(text, m.start()))
                        + " 运行手册 -pl 模块路径不存在: " + item)


# ── 5) 活跃文档的本地链接必须存在（归档文档不参与）──
def check_links() -> None:
    docs = [ROOT / "README.md", ROOT / "AGENTS.md", ROOT / "ROADMAP.md"]
    docs += sorted((ROOT / "docs").glob("*.md"))
    link = re.compile(r"!?\[[^\]]*]\(([^)]+)\)")
    for doc in docs:
        if not doc.is_file():
            continue
        text = doc.read_text(encoding="utf-8")
        for m in link.finditer(text):
            raw = m.group(1).strip()
            if not raw or raw.startswith(("#", "http://", "https://", "mailto:")):
                continue
            target = raw.split("#", 1)[0].strip()
            if not target or target.startswith(("data:", "javascript:")):
                continue
            resolved = (doc.parent / target).resolve()
            if not resolved.exists():
                failures.append(str(doc.relative_to(ROOT)) + ":" + str(line_of(text, m.start()))
                                + " 本地链接不存在: " + target)

# ── 5) 已实现功能不得在活跃文档里继续标“未实现” ──
# 这是“状态”而不是“数字”：代码已经有实现，路线图却还写未实现，会让下一位判断错误。
# 新增功能时在表里加一条 evidence + forbidden 即可，不要求全站统一格式。
STATUS_CHECKS = [
    {
        "name": "消息级 rewind",
        "evidence": ["jujin-engine/engine-session/src/main/java/com/jujin/agent/session/SessionRewind.java"],
        "forbidden": [
            ("ROADMAP.md", r"P2 机制评估[\s\S]{0,500}?方案评估完成，未实现"),
            ("ROADMAP.md", r"P2c 消息级 rewind[\s\S]{0,300}?未实现"),
        ],
    },
]
for check in STATUS_CHECKS:
    missing = [p for p in check["evidence"] if not (ROOT / p).exists()]
    if missing:
        failures.append(check["name"] + " 的代码证据不存在（状态条目失效）: "
                         + ", ".join(missing))
        continue
    for rel, pattern in check["forbidden"]:
        text = read(rel)
        m = re.search(pattern, text)
        if m:
            failures.append(rel + ":" + str(line_of(text, m.start()))
                            + " " + check["name"] + " 已实现，但文档仍标未实现")

check_runbook_pl_paths()
check_links()

if failures:
    print("❌ 文档数字/状态与代码不一致（P1-7 守卫）：")
    for f in failures:
        print("   " + f)
    sys.exit(1)

print("✅ 文档数字与代码一致："
      + str(module_count) + " 顶层工程 / " + str(pom_count) + " reactor 项目 / "
      + str(len(nodes)) + " DAG 节点（"
      + str(kinds.get("activity", 0)) + " activity）/ "
      + str(route_calls) + " 路由（" + str(len(route_paths)) + " 唯一）/ "
      + str(analyst_count) + " 分析师")
