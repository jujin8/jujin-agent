#!/usr/bin/env python3
"""扫描指定目录里的全限定名直连，补上 import 守卫的盲区。"""
import argparse
import os
import sys
from check_cycles import strip_java


def violations(root: str, prefix: str):
    hits = []
    for base, dirs, files in os.walk(root):
        if os.sep + "target" + os.sep in base + os.sep:
            continue
        for name in files:
            if not name.endswith(".java"):
                continue
            path = os.path.join(base, name)
            try:
                src = strip_java(open(path, encoding="utf-8", errors="replace").read())
            except OSError:
                continue
            # import 由现有守卫负责；这里只抓代码里的 FQN
            body = "\n".join(line for line in src.splitlines()
                             if not line.lstrip().startswith("import "))
            if prefix in body:
                hits.append(path)
    return hits


def self_test() -> None:
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        good = os.path.join(tmp, "Good.java")
        open(good, "w", encoding="utf-8").write(
            "package x;\nclass Good { Object o = com.jujin.agent.storage.db.Bad.class; }\n")
        assert violations(tmp, "com.jujin.agent.storage.db."), "代码里的 FQN 必须被检出"
        open(good, "w", encoding="utf-8").write(
            "package x;\n// com.jujin.agent.storage.db.Bad\nclass Good { String s = \"com.jujin.agent.storage.db.Bad\"; }\n")
        assert not violations(tmp, "com.jujin.agent.storage.db."), "注释/字符串不得误报"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--root", required=False)
    ap.add_argument("--forbid", required=False)
    args = ap.parse_args()
    if args.self_test:
        self_test()
        print("✅ FQN 守卫自测通过（检出代码 / 忽略注释与字符串）")
        return 0
    hits = violations(args.root, args.forbid)
    if not hits:
        return 0
    print(f"❌ 发现绕过 import 守卫的 FQN 直连（{args.forbid}）：")
    for h in hits:
        print("   " + h)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
