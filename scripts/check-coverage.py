#!/usr/bin/env python3
"""关键模块覆盖率门 —— **只对高风险模块设最低线**，不追求全仓一个数。

用法：bash scripts/jeno-coverage.sh（Jeno）或 mvn -Pcoverage verify（Maven），
会先生成各模块 target/site/jacoco/jacoco.csv
"""
import csv
import glob
from pathlib import Path
import sys

# 2026-11-18 实测：market 23.3% / indicators 7.0% / quant 50.9% / cloud 66.6%。
# 门槛取略低于实测值的棘轮，新增未覆盖代码会把这里顶红。
MINIMUMS = {
    'jujin-local/local-market': 30.0,
    'jujin-local/local-http': 78.0,
    'jujin-local/local-adapters': 50.0,
    'jujin-local/local-storage': 58.0,
    'jujin-engine/engine-session': 70.0,
    'jujin-engine/engine-abilities': 45.0,
    'jujin-engine/engine-account': 45.0,
    'jujin-engine/engine-composition': 12.0,
    'jujin-engine/engine-assess': 50.0,
    'jujin-engine/engine-content': 40.0,
    'jujin-engine/engine-harness': 80.0,
    'jujin-engine/engine-indicators': 5.0,
    'jujin-engine/engine-judgment': 40.0,
    'jujin-engine/engine-ledger': 75.0,
    'jujin-engine/engine-market': 55.0,
    'jujin-engine/engine-memory': 85.0,
    'jujin-engine/engine-http-support': 64.0,
    'jujin-engine/engine-quant': 48.0,
    'jujin-cloud/cloud-core': 64.0,
    'jujin-cloud/cloud-ops': 55.0,
}

# local-app 仍是 engine 的主要集成测试宿主；aggregate 覆盖对 engine 模块是有效补充。
# 非 engine 模块始终使用自身报告，避免把 local-app 的覆盖错误算到 host adapter 头上。
AGGREGATE_SUPPLEMENT = {
    'jujin-engine/engine-abilities',
    'jujin-engine/engine-account',
    'jujin-engine/engine-assess',
    'jujin-engine/engine-composition',
    'jujin-engine/engine-content',
    'jujin-engine/engine-harness',
    'jujin-engine/engine-http-handlers',
    'jujin-engine/engine-http-support',
    'jujin-engine/engine-indicators',
    'jujin-engine/engine-judgment',
    'jujin-engine/engine-ledger',
    'jujin-engine/engine-market',
    'jujin-engine/engine-memory',
    'jujin-engine/engine-quant',
    'jujin-engine/engine-session',
}


def main() -> int:
    seen = {}

    def add_module(module, covered, missed):
        total = covered + missed
        if total:
            seen[module] = covered / total * 100

    # 普通模块报告：每个模块自己的 src/main + src/test。
    for path in glob.glob('jujin-*/**/target/site/jacoco/jacoco.csv', recursive=True):
        module = path.split('/target/')[0]
        covered = missed = 0
        with open(path, newline='', encoding='utf-8') as fh:
            for row in csv.DictReader(fh):
                covered += int(row['LINE_COVERED'])
                missed += int(row['LINE_MISSED'])
        add_module(module, covered, missed)

    # local-app 是 engine 的主要测试宿主：aggregate 报告才能看到 engine 类。
    aggregate = 'jujin-local/local-app/target/site/jacoco-aggregate/jacoco.csv'
    if Path(aggregate).exists():
        by_group = {}
        with open(aggregate, newline='', encoding='utf-8') as fh:
            for row in csv.DictReader(fh):
                group = row.get('GROUP', '').split('/')[-1]
                module = aggregate_module(group)
                if module is None:
                    continue
                c, m = by_group.get(module, (0, 0))
                by_group[module] = (c + int(row['LINE_COVERED']),
                                    m + int(row['LINE_MISSED']))
        # local-app 仍保留 engine 的集成测试：只对明确需要的模块补 aggregate，
        # 其余模块以自身单测覆盖率为准，避免把 local-app 的覆盖算到 engine 头上。
        for module, (c, m) in by_group.items():
            if module not in seen or module in AGGREGATE_SUPPLEMENT:
                add_module(module, c, m)

    missing = [m for m in MINIMUMS if m not in seen]
    if missing:
        print('❌ 缺少覆盖率报告：' + ', '.join(missing))
        print('   请跑全量：bash scripts/jeno-coverage.sh（或 mvn -Pcoverage -DskipFrontend=true verify）')
        return 1

    failed = []
    for module in sorted(MINIMUMS):
        pct = seen[module]
        floor = MINIMUMS[module]
        mark = '✅' if pct >= floor else '❌'
        print(f'{mark} {module:28} {pct:5.1f}%  (最低 {floor:.0f}%)')
        if pct < floor:
            failed.append(f'{module}: {pct:.1f}% < {floor:.0f}%')

    if failed:
        print('❌ 关键模块覆盖率低于门槛：' + '; '.join(failed))
        return 1
    print('✅ 关键模块覆盖率门通过')
    return 0


def aggregate_module(artifact):
    """把 aggregate 报告的 artifactId 映射回新项目路径。"""
    if artifact.startswith('jujin-engine-'):
        return 'jujin-engine/engine-' + artifact[len('jujin-engine-'):]
    return {
        'jujin-local-market': 'jujin-local/local-market',
        'jujin-local-storage': 'jujin-local/local-storage',
        'jujin-local-storage': 'jujin-local/local-storage',
        'jujin-local-http': 'jujin-local/local-http',
        'jujin-local-app': 'jujin-local/local-app',
    }.get(artifact)

if __name__ == '__main__':
    sys.exit(main())
