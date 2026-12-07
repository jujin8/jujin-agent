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

MODULES="runtime effects session storage config indicators content ledger market account quant judgment llm assess abilities harness server app cloud cli"

module_dir() {
    case "$1" in
        runtime) echo "jujin-engine/engine-runtime" ;;
        effects) echo "jujin-engine/engine-effects" ;;
        session) echo "jujin-engine/engine-session" ;;
        config) echo "jujin-engine/engine-config" ;;
        indicators) echo "jujin-engine/engine-indicators" ;;
        account) echo "jujin-engine/engine-account" ;;
        content) echo "jujin-engine/engine-content" ;;
        ledger) echo "jujin-engine/engine-ledger" ;;
        judgment) echo "jujin-engine/engine-judgment" ;;
        quant) echo "jujin-engine/engine-quant" ;;
        llm) echo "jujin-engine/engine-llm" ;;
        assess) echo "jujin-engine/engine-assess" ;;
        abilities) echo "jujin-engine/engine-abilities" ;;
        harness) echo "jujin-engine/engine-harness" ;;
        storage) echo "jujin-local/local-storage" ;;
        server)  echo "jujin-local/local-web" ;;
        app)     echo "jujin-local/local-app" ;;
        cloud)   echo "jujin-cloud/cloud-core" ;;
        cli)     echo "jujin-local/local-cli" ;;
        market)  echo "jujin-local/local-market" ;;
        *)       echo "jujin-agent-$1" ;;
    esac
}


# 从 pom 里取内部依赖：dependency 块 + artifactId + 是否 test scope
declared() { # $1=pom  $2=0(compile) | 1(test)
    local pom="$1" want="$2"
    WANT_TEST="$want" perl -0777 -ne '
        my %engine_alias = (
            model => "storage", ports => "storage", config => "config",
            runtime => "runtime", session => "session", effects => "effects",
            indicators => "indicators", account => "account", ledger => "ledger", content => "content", judgment => "judgment", quant => "quant", harness => "harness", market => "market", llm => "llm", assess => "assess", memory => "storage", abilities => "abilities", web => "server", app => "server", command => "server", scheduler => "server", watch => "server", testkit => "testkit"
        );
        while (/<dependency>(.*?)<\/dependency>/gs) {
            my $d = $1;
            my $a;
            if ($d =~ /<artifactId>jujin-agent-([a-z]+)<\/artifactId>/) {
                $a = $1;
            } elsif ($d =~ /<artifactId>jujin-local-([a-z]+)<\/artifactId>/) {
                $a = $1;
            } elsif ($d =~ /<artifactId>jujin-engine-([a-z]+)<\/artifactId>/) {
                $a = $engine_alias{$1};
            }
            next unless defined $a;
            next if $d =~ /<scope>\s*runtime\s*<\/scope>/;
            my $isTest = ($d =~ /<scope>\s*test\s*<\/scope>/) ? 1 : 0;
            print "$a\n" if $isTest == $ENV{WANT_TEST};
        }
    ' "$pom" | sort -u
}

# 主源码 / 测试源码里对某个兄弟模块的引用（跳过纯注释行）
uses() { # $1=module  $2=sibling  $3=dir(main|test)
    local m="$1" x="$2" d="$3"
    local pattern
    case "$x" in
        # server 是共享服务层 umbrella；它拥有 analysis/web/scheduler/watch/command
        # 和 app.* 共享服务，因此按包集合识别，而不是假设存在 com.jujin.agent.server.*。
        server)
            pattern='com\.jujin\.agent\.(analysis|command|scheduler|watch|web|app\.(AgentConfigLoader|BootstrapConfig|BuildFreshness|MetricsCollector|SharedAppModule|ToolFreshnessHealth|settings\.(AccountSecretResolver|AccountLlmSettingsResolver)))\.'
            ;;
        # app 现在只保留 local shell；不能把共享 app.* 类误判成 local app 依赖。
        app)
            pattern='com\.jujin\.agent\.(local\.|app\.tools\.)'
            ;;
        *)
            pattern="com\.jujin\.agent\.$x\."
            ;;
    esac
    local mdir; mdir=$(module_dir "$m")
    grep -rn --include='*.java' -E "$pattern" "$mdir/src/$d" 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' | grep -q . && echo "$x"
}

for m in $MODULES; do
    pom="$(module_dir "$m")/pom.xml"
    if [ ! -f "$pom" ]; then echo "❌ 模块目录缺失: $(module_dir "$m")"; fail=1; continue; fi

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
            *) echo "❌ jujin-agent-$m: 主源码引用了 ${x}，但 pom 没在 compile scope 声明"
               echo "   （能编译只是靠上游传递依赖，上游一改这里就会莫名其妙失败）"
               fail=1 ;;
        esac
    done

    # ② 声明了但没人用（compile 与 test 分开算）
    for x in $compile; do
        # Engine compatibility facades may depend on their engine twin; package
        # names are intentionally identical, so don't report it as a dead self-dep.
        [ "$x" = "$m" ] && continue
        case " $used_main $used_test " in
            *" $x "*) ;;
            *) echo "❌ jujin-agent-$m: pom 声明了 ${x}（compile）但主源码与测试都没用到 —— 死依赖"
               fail=1 ;;
        esac
    done
    for x in $testonly; do
        [ "$x" = "$m" ] && continue
        case " $used_test " in
            *" $x "*) ;;
            *) echo "❌ jujin-agent-$m: pom 声明了 ${x}（test）但测试没用到 —— 死依赖"
               fail=1 ;;
        esac
    done

    # ③ scope 用反了：主源码在用却只声明成 test
    for x in $used_main; do
        case " $(echo $testonly) " in
            *" $x "*)
                case " $(echo $compile) " in
                    *" $x "*) ;;
                    *) echo "❌ jujin-agent-$m: 主源码用了 ${x}，但依赖声明成 test scope"
                       fail=1 ;;
                esac ;;
        esac
    done
done

if [ "$fail" -eq 0 ]; then
    echo "✅ 模块依赖声明与实际引用一致"
fi
exit "$fail"
