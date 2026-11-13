#!/usr/bin/env bash
# 前端顶层路由 ↔ 后端 SPA fallthrough 白名单一致性。
#
# 为什么需要：单端口部署依赖 SpaFallbackHandler.PATHS 显式列出每个 history 路由；
# 新增前端路由却漏改 Java 列表时，构建/单测都不会报错，线上表现为“刷新深链 404”。
#
# 用法：
#   bash scripts/check-spa-routes.sh
#   bash scripts/check-spa-routes.sh <router.ts> <SpaFallbackHandler.java>   # 测试用
#
# 绑在 mvn verify；不一致即非零退出。

set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROUTER="${1:-$ROOT/jujin-agent-frontend/src/router/index.ts}"
JAVA="${2:-$ROOT/jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java}"

python3 - "$ROUTER" "$JAVA" <<'PY'
import re
import sys
from pathlib import Path

router_path, java_path = (Path(p) for p in sys.argv[1:3])


def die(msg: str) -> None:
    print(f"❌ {msg}")
    sys.exit(1)


for p in (router_path, java_path):
    if not p.is_file():
        die(f"找不到文件：{p}")


def top_level_router_paths(src: str):
    """只取 `const routes = [...]` 数组第一层的 path，忽略嵌套 children。"""
    start = src.find("const routes")
    if start < 0:
        die("router/index.ts 里找不到 const routes")
    equals = src.find("=", start)
    if equals < 0:
        die("router/index.ts 里找不到 routes 赋值")
    start = src.find("[", equals + 1)
    if start < 0:
        die("router/index.ts 里找不到 routes 数组")

    paths = []
    i = start
    depth = 0
    brace = 0
    object_start = None
    quote = None
    escaped = False
    while i < len(src):
        ch = src[i]
        if quote:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == quote:
                quote = None
            i += 1
            continue
        if ch in ("'", '"', "`"):
            quote = ch
        elif ch == "[":
            depth += 1
        elif ch == "]":
            depth -= 1
            if depth == 0:
                break
        elif ch == "{":
            if depth == 1 and brace == 0:
                object_start = i
            brace += 1
        elif ch == "}":
            brace -= 1
            if depth == 1 and brace == 0 and object_start is not None:
                chunk = src[object_start:i + 1]
                m = re.search(r"\bpath\s*:\s*(['\"])(.*?)\1", chunk, re.S)
                if m:
                    paths.append(m.group(2))
                object_start = None
        i += 1
    return paths


router_src = router_path.read_text(encoding="utf-8")
router_paths = set()
for p in top_level_router_paths(router_src):
    # 根路径由静态 mount 服务；catch-all 由 Vue Router 兜底，不注册后端路由。
    if p == "/" or ":" in p or "*" in p:
        continue
    if not p.startswith("/"):
        die(f"前端路由路径必须以 / 开头：{p!r}")
    router_paths.add(p)

java_src = java_path.read_text(encoding="utf-8")
m = re.search(r"PATHS\s*=\s*(?:java\.util\.)?List\.of\s*\((.*?)\)\s*;",
              java_src, re.S)
if not m:
    die("SpaFallbackHandler 里找不到 PATHS = List.of(...)")
java_paths = set(re.findall(r'"([^"]+)"', m.group(1)))

missing = sorted(router_paths - java_paths)
extra = sorted(java_paths - router_paths)

if missing or extra:
    if missing:
        print("❌ 前端顶层路由未注册 SPA fallthrough：")
        for p in missing:
            print(f"   {p}")
    if extra:
        print("❌ SpaFallbackHandler.PATHS 有前端不存在的路由：")
        for p in extra:
            print(f"   {p}")
    print("   修法：同步 jujin-agent-frontend/src/router/index.ts 与")
    print("   jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java")
    sys.exit(1)

print(f"✅ 前端顶层路由与 SPA fallthrough 一致（{len(router_paths)} 条）")
PY
