#!/usr/bin/env python3
"""禁止 main source 的同一个 Java package 跨多个 Maven 模块。

split package 会让 Java 模块边界、classpath 顺序和可见性都变得含糊；test source
不纳入此守卫（测试可以刻意跨包复用 engine 包名访问包内语义）。
"""
from collections import defaultdict
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parent.parent
packages = defaultdict(set)

for p in ROOT.rglob("*.java"):
    if "target" in p.parts or "src" not in p.parts:
        continue
    try:
        src = p.parts.index("src")
        java = p.parts.index("java")
    except ValueError:
        continue
    if "main" not in p.parts[src:src + 2]:
        continue
    module = "/".join(p.parts[:src])
    package = "/".join(p.parts[java + 1:-1])
    packages[package].add(module)

bad = {p: sorted(ms) for p, ms in packages.items() if len(ms) > 1}
if bad:
    print("❌ main source split package 回归：")
    for package, modules in sorted(bad.items()):
        print("   " + package + " => " + ", ".join(modules))
    sys.exit(1)

print(f"✅ main source 无 split package（{len(packages)} 个 package，跨 0 模块重复）")
