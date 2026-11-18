#!/usr/bin/env python3
"""包级 SCC 守卫：去注释/字符串后，同时扫描 import 与全限定名。"""
import argparse
import os
import re
import sys
import tempfile


def strip_java(src: str) -> str:
    out = []
    i = 0
    n = len(src)
    state = "code"
    while i < n:
        c = src[i]
        if state == "code":
            if src.startswith("//", i):
                state = "line"; i += 2; continue
            if src.startswith("/*", i):
                state = "block"; i += 2; continue
            if src.startswith('"""', i):
                state = "text"; i += 3; continue
            if c == '"':
                state = "str"; i += 1; continue
            if c == "'":
                state = "char"; i += 1; continue
            out.append(c); i += 1
        elif state == "line":
            if c == "\n":
                state = "code"; out.append("\n")
            i += 1
        elif state == "block":
            if src.startswith("*/", i):
                state = "code"; i += 2
            else:
                i += 1
        elif state == "text":
            if src.startswith('"""', i):
                state = "code"; i += 3
            else:
                i += 1
        else:  # str / char
            quote = '"' if state == "str" else "'"
            if c == "\\":
                i += 2; continue
            if c == quote:
                state = "code"; i += 1; continue
            i += 1
    return "".join(out)


def analyze(root: str):
    packages = set()
    edges = {}
    for base, dirs, files in os.walk(root):
        if os.sep + "src" + os.sep + "main" + os.sep not in base + os.sep:
            continue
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
            m = re.search(r"^package\s+([\w.]+);", src, re.M)
            if not m:
                continue
            pkg = m.group(1)
            packages.add(pkg)
            deps = edges.setdefault(pkg, set())
            for imp in re.findall(r"^import\s+(com\.jujin\.agent\.[\w.]+);", src, re.M):
                dep = re.sub(r"\.\*$", "", imp)
                dep = re.sub(r"\.[A-Z]\w*$", "", dep)
                deps.add(dep)
            for fq in re.findall(r"\bcom\.jujin\.agent\.[\w.]+", src):
                fq = re.sub(r"\.(class|this)$", "", fq)
                dep = re.sub(r"\.[A-Z]\w*$", "", fq)
                if dep != pkg:
                    deps.add(dep)
    def known(dep):
        return any(p == dep or p.startswith(dep + ".") for p in packages)
    for pkg in list(edges):
        edges[pkg] = {d for d in edges[pkg]
                      if known(d) and d != pkg
                      and not pkg.startswith(d + ".")
                      and not d.startswith(pkg + ".")}

    index = {}
    low = {}
    stack = []
    on_stack = set()
    result = []
    counter = 0

    def strong(v):
        nonlocal counter
        index[v] = low[v] = counter
        counter += 1
        stack.append(v)
        on_stack.add(v)
        for w in sorted(edges.get(v, ())):
            if w not in index:
                strong(w)
                low[v] = min(low[v], low[w])
            elif w in on_stack:
                low[v] = min(low[v], index[w])
        if low[v] == index[v]:
            comp = []
            while True:
                w = stack.pop()
                on_stack.remove(w)
                comp.append(w)
                if w == v:
                    break
            if len(comp) > 1:
                result.append(sorted(comp))

    sys.setrecursionlimit(10000)
    for pkg in sorted(edges):
        if pkg not in index:
            strong(pkg)
    return result


def self_test() -> None:
    with tempfile.TemporaryDirectory() as tmp:
        a = os.path.join(tmp, "a", "src", "main", "java", "A.java")
        b = os.path.join(tmp, "b", "src", "main", "java", "B.java")
        os.makedirs(os.path.dirname(a))
        os.makedirs(os.path.dirname(b))
        open(a, "w", encoding="utf-8").write(
            "package com.jujin.agent.a;\nimport com.jujin.agent.b.B;\nclass A { B b; }\n")
        open(b, "w", encoding="utf-8").write(
            "package com.jujin.agent.b;\nclass B { Object a = com.jujin.agent.a.A.class; }\n")
        found = analyze(tmp)
        assert found, "FQN 双向依赖必须被 SCC 检出"
        open(b, "w", encoding="utf-8").write(
            "package com.jujin.agent.b;\n// com.jujin.agent.a.A 只在注释里\nclass B { String s = \"com.jujin.agent.a.A\"; }\n")
        assert not analyze(tmp), "注释/字符串里的 FQN 不得误报"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--root", default=".")
    args = ap.parse_args()
    if args.self_test:
        self_test()
        print("✅ 包环守卫自测通过（FQN 检出 + 注释/字符串不误报）")
        return 0
    cycles = analyze(args.root)
    if not cycles:
        print("✅ 全仓包级无环（SCC，含 FQN；父子关系不计）")
        return 0
    print("❌ 包级强连通分量（含 import 与 FQN）：")
    for comp in cycles:
        print("   " + " ↔ ".join(comp))
    print("   修法：把共享类型下沉/上提，不要为了消环搬逻辑。")
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
