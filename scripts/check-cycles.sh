#!/usr/bin/env bash
# 全仓包级环断言 —— 任意两个包不得互相 import/引用。
#
# 口径：去注释/字符串后，同时扫描 import 与全限定名（FQN）；用 SCC 计算强连通分量，
# 不再只找直接双向对。父子包不计（根包与子包互引是层级结构的正常形态）。
#
# 用法：bash scripts/check-cycles.sh    （绑在 mvn verify；命中即非零退出）
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
python3 "$ROOT/scripts/check_cycles.py" --self-test || exit 1
exec python3 "$ROOT/scripts/check_cycles.py" --root "$ROOT"
