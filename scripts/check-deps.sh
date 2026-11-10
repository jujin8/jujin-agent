#!/usr/bin/env bash
# 模块依赖一致性断言 —— pom 声明与实际引用必须双向对齐。
#
# 为什么需要：Maven 的传递依赖能让"没声明却能用"编译通过，于是两个方向的错误都能长期潜伏：
#   ① 用了但没声明 —— 哪天上游调整依赖，这里会在毫无关联的时机编译失败
#   ② 声明了但没用   —— 白白把对方（及其全部传递依赖）拖进编译期与打包
#
# 这两个都不是假设：2026-11-08 实测抓到
#   app      import assess 14 处 / runtime 1 处，pom 一处都没声明（靠 abilities 传递）
#   harness  声明 abilities（compile），主源码零引用，只有测试用
#   app      声明 cli（compile），零 import —— 把 JLine 一路带进服务端 shaded jar
#
# 用法：bash scripts/check-deps.sh    （绑在 mvn verify；命中即非零退出）

set -u
fail=0

# 注意：**data-storage 不在此列**。它与 data 共用 com.jujin.agent.data.* 包名（拆包，不是拆命名空间），
# 下面按 "com.jujin.agent.<模块>." 前缀判引用会把它自己误判成"引用了 data"。
# 这两者的边界交给 Maven：data-storage 依赖 jujin-agent-data 就是模块环，构建直接失败。
MODULES="runtime data quant assess abilities harness app cli"

# 从 pom 里取内部依赖：dependency 块 + artifactId + 是否 test scope
declared() { # $1=pom  $2=0(compile) | 1(test)
    local pom="$1" want="$2"
    WANT_TEST="$want" perl -0777 -ne '
        while (/<dependency>(.*?)<\/dependency>/gs) {
            my $d = $1;
            next unless $d =~ /<artifactId>jujin-agent-([a-z]+)<\/artifactId>/;
            my $a = $1;
            my $isTest = ($d =~ /<scope>\s*test\s*<\/scope>/) ? 1 : 0;
            print "$a\n" if $isTest == $ENV{WANT_TEST};
        }
    ' "$pom" | sort -u
}

# 主源码 / 测试源码里对某个兄弟模块的引用（跳过纯注释行）
uses() { # $1=module  $2=sibling  $3=dir(main|test)
    local m="$1" x="$2" d="$3"
    grep -rn --include='*.java' "com\.jujin\.agent\.$x\." "jujin-agent-$m/src/$d" 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' | grep -q . && echo "$x"
}

for m in $MODULES; do
    pom="jujin-agent-$m/pom.xml"
    [ -f "$pom" ] || continue

    compile=$(declared "$pom" 0)
    testonly=$(declared "$pom" 1)

    used_main=""
    used_test=""
    for x in $MODULES; do
        [ "$x" = "$m" ] && continue
        u=$(uses "$m" "$x" main); [ -n "$u" ] && used_main="$used_main $x"
        u=$(uses "$m" "$x" test); [ -n "$u" ] && used_test="$used_test $x"
    done

    # ① 用了但没声明（compile scope）
    for x in $used_main; do
        case " $(echo $compile) " in
            *" $x "*) ;;
            *) echo "❌ jujin-agent-$m: 主源码引用了 $x，但 pom 没在 compile scope 声明"
               echo "   （能编译只是靠上游传递依赖，上游一改这里就会莫名其妙失败）"
               fail=1 ;;
        esac
    done

    # ② 声明了但没人用（compile 与 test 分开算）
    for x in $compile; do
        case " $used_main $used_test " in
            *" $x "*) ;;
            *) echo "❌ jujin-agent-$m: pom 声明了 $x（compile）但主源码与测试都没用到 —— 死依赖"
               fail=1 ;;
        esac
    done
    for x in $testonly; do
        case " $used_test " in
            *" $x "*) ;;
            *) echo "❌ jujin-agent-$m: pom 声明了 $x（test）但测试没用到 —— 死依赖"
               fail=1 ;;
        esac
    done

    # ③ scope 用反了：主源码在用却只声明成 test
    for x in $used_main; do
        case " $(echo $testonly) " in
            *" $x "*)
                case " $(echo $compile) " in
                    *" $x "*) ;;
                    *) echo "❌ jujin-agent-$m: 主源码用了 $x，但依赖声明成 test scope"
                       fail=1 ;;
                esac ;;
        esac
    done
done

if [ "$fail" -eq 0 ]; then
    echo "✅ 模块依赖声明与实际引用一致"
fi
exit "$fail"
