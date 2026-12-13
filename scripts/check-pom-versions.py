#!/usr/bin/env python3
"""依赖版本守卫：第三方版本只能写在根 `dependencyManagement`。

模块 pom 里出现字面版本（不是 `${...}`）会让升级变成“逐个模块找版本号”，
也是本次审计 P2-6 的重复/漂移来源。
"""
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

NS = {'m': 'http://maven.apache.org/POM/4.0.0'}
ROOT = Path(__file__).resolve().parent.parent


def module_poms() -> list[Path]:
    """从脚本自身位置解析 repo root，与调用时 cwd 无关。"""
    poms = sorted(
        list(ROOT.glob('jujin-engine/*/pom.xml'))
        + list(ROOT.glob('jujin-local/*/pom.xml'))
        + list(ROOT.glob('jujin-cloud/*/pom.xml'))
        + [ROOT / 'jujin-bff/pom.xml']
    )
    return [p for p in poms if p.is_file()]


def main() -> int:
    poms = module_poms()
    if not poms:
        print(f'❌ 没有找到任何模块 POM（root={ROOT}）—— 版本断言等于没跑')
        return 1
    violations = []
    for pom in poms:
        root = ET.parse(pom).getroot()
        for dep in root.findall('.//m:dependencies/m:dependency', NS):
            group = dep.findtext('m:groupId', default='', namespaces=NS)
            artifact = dep.findtext('m:artifactId', default='', namespaces=NS)
            version = dep.findtext('m:version', default='', namespaces=NS).strip()
            if version and not version.startswith('${'):
                violations.append(f'{pom}: {group}:{artifact} 版本 {version}')

    if violations:
        print('❌ 模块 pom 出现字面依赖版本（应移到根 dependencyManagement）：')
        for v in violations:
            print('   ' + v)
        return 1
    print(f'✅ 依赖版本唯一来源：模块 pom 无字面版本（扫描 {len(poms)} 个 POM）')
    return 0


if __name__ == '__main__':
    sys.exit(main())
