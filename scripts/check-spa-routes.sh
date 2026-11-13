#!/usr/bin/env bash
# 前端顶层路由 ↔ 后端 SPA fallthrough 白名单一致性。
#
# 为什么需要：单端口部署依赖 SpaFallbackHandler.PATHS 显式列出每个 history 路由；
# 新增前端路由却漏改 Java 列表时，构建/单测都不会报错，线上表现为“刷新深链 404”。
#
# 用法：
#   bash scripts/check-spa-routes.sh
#   bash scripts/check-spa-routes.sh --fix
#   bash scripts/check-spa-routes.sh --fix --prune
#   bash scripts/check-spa-routes.sh [--fix] [--prune] <router.ts> <SpaFallbackHandler.java>   # 测试用
#
# --fix 只补漏掉的路由；--prune 必须与 --fix 一起用，才会删除后端多出的路由。
# 绑在 mvn verify；不一致即非零退出。

set -u

FIX=0
PRUNE=0
FILES=()
for arg in "$@"; do
    case "$arg" in
        --fix) FIX=1 ;;
        --prune) PRUNE=1 ;;
        -h|--help)
            sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *) FILES+=("$arg") ;;
    esac
done

if [ "$PRUNE" -eq 1 ] && [ "$FIX" -eq 0 ]; then
    echo "❌ --prune 必须与 --fix 一起使用（删除是不可逆操作，必须显式选择）" >&2
    exit 2
fi
if [ "${#FILES[@]}" -gt 2 ]; then
    echo "用法：bash scripts/check-spa-routes.sh [--fix] [--prune] [router.ts] [SpaFallbackHandler.java]" >&2
    exit 2
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ROUTER="${FILES[0]:-$ROOT/jujin-agent-frontend/src/router/index.ts}"
JAVA="${FILES[1]:-$ROOT/jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java}"

python3 - "$ROUTER" "$JAVA" "$FIX" "$PRUNE" <<'PY'
import re
import sys
from pathlib import Path

router_path, java_path = (Path(p) for p in sys.argv[1:3])
fix = sys.argv[3] == "1"
prune = sys.argv[4] == "1"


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
router_order = []
for p in top_level_router_paths(router_src):
    # 根路径由静态 mount 服务；catch-all 由 Vue Router 兜底，不注册后端路由。
    if p == "/" or ":" in p or "*" in p:
        continue
    if not p.startswith("/"):
        die(f"前端路由路径必须以 / 开头：{p!r}")
    if p not in router_order:
        router_order.append(p)
router_paths = set(router_order)

java_src = java_path.read_text(encoding="utf-8")
pattern = re.compile(
    r"(public\s+static\s+final\s+java\.util\.List<String>\s+PATHS\s*=\s*"
    r"(?:java\.util\.)?List\.of\s*\()(.*?)(\)\s*;)",
    re.S,
)
m = pattern.search(java_src)
if not m:
    die("SpaFallbackHandler 里找不到 PATHS = List.of(...)")
java_order = list(dict.fromkeys(re.findall(r'"([^"]+)"', m.group(2))))
java_paths = set(java_order)

missing = [p for p in router_order if p not in java_paths]
extra = [p for p in java_order if p not in router_paths]

if extra and not (fix and prune):
    print("❌ SpaFallbackHandler.PATHS 有前端不存在的路由：")
    for p in extra:
        print(f"   {p}")
    if fix:
        print("   当前 --fix 不会删除多余路由；确认后加 --prune。")
        print("   或运行：bash scripts/check-spa-routes.sh --fix --prune")
    else:
        print("   多出的路由需要人工确认；确认后可运行 --fix --prune 删除。")
    print("   修法：同步 jujin-agent-frontend/src/router/index.ts 与")
    print("   jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java")
    sys.exit(1)

if missing and not fix:
    print("❌ 前端顶层路由未注册 SPA fallthrough：")
    for p in missing:
        print(f"   {p}")
    print("   修法：同步 jujin-agent-frontend/src/router/index.ts 与")
    print("   jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java")
    print("   或运行：bash scripts/check-spa-routes.sh --fix")
    sys.exit(1)

if missing or (extra and fix and prune):
    extra_set = set(extra)
    all_paths = [p for p in java_order if p not in extra_set] + missing
    rendered = ",\n        ".join(f'"{p}"' for p in all_paths)
    replacement = m.group(1) + "\n        " + rendered + m.group(3)
    java_path.write_text(java_src[:m.start()] + replacement + java_src[m.end():],
                         encoding="utf-8")
    if missing:
        print(f"✅ 已补充 {len(missing)} 条 SPA 路由：{', '.join(missing)}")
    if extra:
        print(f"✅ 已删除 {len(extra)} 条多余 SPA 路由：{', '.join(extra)}")
    print(f"✅ 前端顶层路由与 SPA fallthrough 一致（{len(all_paths)} 条）")
    sys.exit(0)

print(f"✅ 前端顶层路由与 SPA fallthrough 一致（{len(router_paths)} 条）")
PY
