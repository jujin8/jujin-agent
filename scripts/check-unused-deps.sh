#!/usr/bin/env bash
# 外部依赖断言 —— pom 里声明了、本模块 main+test 一处都没用到，报红。
#
# 为什么需要：`check-deps.sh` 只比"内部模块声明 ↔ 内部 import"，第三方库完全在它视野外。
# 于是某个 JDBC 驱动能在三个模块的 pom 里躺了半年，而三个模块主源码一处引用都没有 ——
# 直到 2026-11-10 才发现，代价是成品 jar 白背 3 MB 引擎。
#
# 口径（刻意收窄，宁少报不多报）：
#   · 只看**外部依赖**（jujin-agent-* 由 check-deps.sh 管，这里跳过）
#   · **main 与 test 一起看** —— 只在测试里用的库（h2 驱动、junit）是正当依赖，不该报红
#   · 只认**代码引用**：先剔除注释与字符串，再找包前缀。全限定名（不 import 直接用）也算用到
#   · 包前缀从 scripts/deps-packages.txt 取；**没登记的外部依赖直接报红** ——
#     否则新增依赖会静默逃过这条断言，等于没写
#
# 用法：bash scripts/check-unused-deps.sh    （绑在 mvn verify；命中即非零退出）

set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 1
fail=0
mapfile="scripts/deps-packages.txt"

if [ ! -f "$mapfile" ]; then
    echo "❌ 缺少 ${mapfile}（外部依赖 → 包前缀的登记表）"
    exit 1
fi

POMS=()
for pom in jujin-local/*/pom.xml jujin-cloud/*/pom.xml jujin-engine/*/pom.xml jujin-bff/pom.xml; do
    [ -f "$pom" ] && POMS+=("$pom")
done
if [ ${#POMS[@]} -eq 0 ]; then
    echo "❌ 没有找到任何模块 POM（扫描目标为空）—— 外部依赖断言等于没跑"
    exit 1
fi
SCANNED_MODULES=0
SCANNED_ARTIFACTS=0

for pom in "${POMS[@]}"; do
    mod=$(dirname "$pom")
    arts=$(perl -0777 -ne '
        while (/<dependency>(.*?)<\/dependency>/gs) {
            my $d = $1;
            next unless $d =~ /<artifactId>\s*([^<]+?)\s*<\/artifactId>/;
            my $a = $1;
            next if $a =~ /^jujin-(agent|engine|local|cloud|bff)-/;  # 内部模块交给 check-deps.sh
            print "$a\n";
        }
    ' "$pom" | sort -u)

    [ -z "$arts" ] && continue

    # 剔除注释后的源码（main + test 一起）—— 注释里提到某个库不算"用了"
    if [ ! -d "$mod/src" ]; then
        echo "❌ $mod: 缺少 src 目录（扫描目标为空）—— 外部依赖断言等于没跑"
        fail=1
        continue
    fi
    mod_files=$(find "$mod/src" -name '*.java' 2>/dev/null | wc -l | tr -d ' ')
    if [ "${mod_files:-0}" -eq 0 ]; then
        echo "❌ $mod: src 下 0 个 Java 文件（扫描目标为空）—— 外部依赖断言等于没跑"
        fail=1
        continue
    fi
    SCANNED_MODULES=$((SCANNED_MODULES + 1))
    SCANNED_ARTIFACTS=$((SCANNED_ARTIFACTS + $(printf '%s\n' "$arts" | wc -l | tr -d ' ')))
    srcs=$(mktemp)
    find "$mod/src" -name '*.java' -print0 2>/dev/null \
        | xargs -0 -r perl -0777 -ne 's{/\*.*?\*/}{}gs; s{(?<![:/])//[^\n]*}{}g; print' > "$srcs"

    for a in $arts; do
        entry=$(awk -v a="$a" '$1 == a { $1 = ""; sub(/^ +/, ""); print; exit }' "$mapfile")

        if [ -z "$entry" ]; then
            echo "❌ $mod: 外部依赖 '$a' 未登记 —— 请往 scripts/deps-packages.txt 补一行"
            echo "   （包前缀，或 runtime 表示靠 SPI/驱动自动发现、源码里不会有 import）"
            fail=1
            continue
        fi

        case "$entry" in
            runtime) continue ;;
        esac

        used=0
        IFS=',' read -ra prefixes <<< "$entry"
        for p in "${prefixes[@]}"; do
            p=$(echo "$p" | tr -d ' ')
            [ -z "$p" ] && continue
            if grep -qF -- "$p" "$srcs"; then used=1; break; fi
        done

        if [ "$used" -eq 0 ]; then
            echo "❌ $mod: 声明了 '$a'，但本模块 main+test 一处都没用到（${entry}）"
            fail=1
        fi
    done
    rm -f "$srcs"
done

if [ "$SCANNED_MODULES" -eq 0 ] || [ "$SCANNED_ARTIFACTS" -eq 0 ]; then
    echo "❌ 未扫描到任何模块/外部依赖（模块 ${SCANNED_MODULES} 个，依赖 ${SCANNED_ARTIFACTS} 条）—— 外部依赖断言等于没跑"
    fail=1
fi

if [ "$fail" -eq 0 ]; then
    echo "✅ 外部依赖无「声明了却不用」（未登记也会红；扫描 ${SCANNED_MODULES} 个模块 / ${SCANNED_ARTIFACTS} 条外部依赖）"
fi
exit "$fail"
