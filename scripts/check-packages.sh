#!/usr/bin/env bash
# quant 包级边界断言 —— 包之间必须是一个 DAG，且只允许既定的方向。
#
# 为什么需要：Maven 只到"模块"粒度，quant 内部的包可以随便互引，编译器不会拦。
# 2026-11-09 审计时 quant 里有 4 处环：
#   strategy ↔ backtest.trade   （策略实现回调交易模型，交易模型又要策略）
#   backtest ↔ backtest.trade   （引擎用订单类型，订单上下文要引擎的持仓）
#   root     ↔ backtest/strategy（根包反向依赖实现包）
# fix 之后靠"约定"保持，而约定会被下一个人悄悄破坏 —— 所以把它变成构建期断言。
#
# 断的是两件事：
#   ① 不能有环（包之间互指 = 谁也说不清谁是底层）
#   ② 不能越级（低层包不得反向依赖高层包，见 LAYERS）
#
# 用法：bash scripts/check-packages.sh    （绑在 mvn verify；命中即非零退出）

set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 1
fail=0

SRC="jujin-engine/engine-quant/src/main/java/com/jujin/agent/quant"
if [ ! -d "$SRC" ]; then
    echo "❌ quant 主源码目录不存在: $SRC —— 包级断言等于没跑"
    exit 1
fi
SRC_FILES=$(find "$SRC" -name '*.java' 2>/dev/null | wc -l | tr -d ' ')
if [ "${SRC_FILES:-0}" -eq 0 ]; then
    echo "❌ quant 主源码目录为空: $SRC —— 包级断言等于没跑"
    exit 1
fi

# 层次：数字越小越底层。低层不得依赖高层（反向 = 底层认识上层，等于没分层）。
#   contract / factor  同一个底层：Factor 既是"因子定义"也是契约里的词汇
#                      （StrategyDef 按 Factor 配权重、SelfCheckContext 要求 FactorEngine），
#                      两者互为词汇表，拆开只会制造假环。无环由规则 ① 单独把关。
#   precompute / score / risk  基于 factor 的批量作业与判责
#   strategy            策略实现（消费契约，产出买卖意图）
#   backtest            回测引擎与交易模型（最上层，消费以上全部）
# portfolio 与 backtest 同层：虚拟组合复用回测的 A 股费用模型（FeeModel），
# 二者不互相引用；portfolio 不得被更低层反向依赖。
LAYERS="contract=1 factor=1 precompute=3 score=3 risk=3 strategy=4 backtest=5 portfolio=5"

layer_of() { # $1=包名 → 层次数字（未知包返回空）
    for kv in $LAYERS; do
        [ "${kv%%=*}" = "$1" ] && { echo "${kv##*=}"; return; }
    done
}

# ── 收集包级依赖（只看主源码的 import）────────────────────────────
DOT=(.)
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT

find "$SRC" -name '*.java' | while read -r f; do
    pkg=$(sed -n 's/^package com\.jujin\.agent\.quant\.\([a-z.]*\);/\1/p' "$f" | head -1)
    [ -z "$pkg" ] && continue
    # 只取已知包前缀（backtest.trade 优先于 backtest）
    sed -n 's/^import com\.jujin\.agent\.quant\.\([a-zA-Z0-9_.]*\);/\1/p' "$f" | \
    while read -r full; do
        for cand in backtest.trade backtest contract factor precompute score strategy risk portfolio; do
            case "$full." in
                "$cand".*) echo "$pkg $cand"; break ;;
            esac
        done
    done
done | sort -u > "$tmp"

if [ ! -s "$tmp" ]; then
    echo "❌ 没有扫到任何 quant 跨包依赖（$SRC_FILES 个源文件）—— 包级断言等于没跑"
    fail=1
fi

# ── ① 环检测 ────────────────────────────────────────────────────
cycles=$(awk '{print $1" -> "$2}' "$tmp" | sort -u | while read -r edge; do
    a=${edge%% *}; rest=${edge#* -> }; b=$rest
    [ "$a" = "$b" ] && continue
    if grep -qx "$b $a" "$tmp"; then
        # 只在 a < b 时报告一次
        [ "$(printf '%s\n%s\n' "$a" "$b" | sort | head -1)" = "$a" ] && echo "$a ↔ $b"
    fi
done)

if [ -n "$cycles" ]; then
    echo "❌ quant 包之间存在环："
    echo "$cycles" | sed 's/^/   /'
    echo "   环 = 没有底层。请把共享类型上提到 contract，或把实现下沉到依赖方。"
    fail=1
fi

# ── ② 层次方向 ──────────────────────────────────────────────────
while read -r a b; do
    [ "$a" = "$b" ] && continue
    la=$(layer_of "$a"); lb=$(layer_of "$b")
    [ -z "$la" ] || [ -z "$lb" ] && continue
    # 允许"高层 → 低层"，禁止"低层 → 高层"（那意味着底层反过来认识上层）
    if [ "$la" -lt "$lb" ]; then
        echo "❌ ${a}（层次 ${la}）依赖了上层的 ${b}（层次 ${lb}）—— 依赖方向反了"
        fail=1
    fi
done < "$tmp"

# ── ③ contract 必须是"无实现"的（不得引用引擎类）────────────────
if grep -rq --include='*.java' -E 'import com\.jujin\.agent\.quant\.(backtest|precompute|score)\.[A-Z]' \
        "$SRC/contract" 2>/dev/null; then
    echo "❌ contract 依赖了实现包（backtest/precompute/score）—— 契约层必须保持中立"
    grep -rn --include='*.java' -E 'import com\.jujin\.agent\.quant\.(backtest|precompute|score)\.[A-Z]' \
        "$SRC/contract" | sed 's/^/   /'
    fail=1
fi

# ── ④ quant 不得依赖 data 的表级实现 ───────────────────────────
# 端口化（C11）之后，quant 只认 data.port 的读契约。再冒出 `import ...data.db.X`
# 就意味着又有人把"读 K 线"和"数据存在 quote.db.bars"绑在一起了 —— 换个存储要改一片。
leaks=$(grep -rn --include='*.java' 'import com\.jujin\.agent\.local\.storage\.db\.' \
        jujin-engine/engine-quant/src/main/java 2>/dev/null || true)
if [ -n "$leaks" ]; then
    echo "❌ quant 主源码依赖了 data 的表级实现（应改用 data.port）："
    echo "$leaks" | sed 's/^/   /'
    fail=1
fi

# assess 也已端口化（2026-11-10）：同样不允许直连表级实现
assess_leaks=$(grep -rn --include='*.java' 'import com\.jujin\.agent\.local\.storage\.db\.' \
        jujin-engine/engine-assess/src/main/java 2>/dev/null || true)
if [ -n "$assess_leaks" ]; then
    echo "❌ assess 主源码依赖了 data 的表级实现（应改用 data.port）："
    echo "$assess_leaks" | sed 's/^/   /'
    fail=1
fi


# ── ⑤ 前的 FQN 盲区：import 守卫看不到全限定名直连 ───────────────
# 2026-11-18 审计抓到 storage.port → local.storage.db 的常量反向引用、
# quant → local.storage.db.SectorCache。这里用去注释/字符串后的 FQN 扫描补上。
python3 scripts/check_fqn_edges.py --self-test || fail=1
for pair in     "jujin-engine/engine-quant/src/main/java:com.jujin.agent.local.storage.db."     "jujin-engine/engine-assess/src/main/java:com.jujin.agent.local.storage.db."     "jujin-engine/engine-ports/src/main/java:com.jujin.agent.local.storage.db."; do
    root="${pair%%:*}"; forbid="${pair#*:}"
    python3 scripts/check_fqn_edges.py --root "$root" --forbid "$forbid" || fail=1
done

# ── ⑤ 前：main source 不得出现跨模块 split package ──
python3 scripts/check-split-packages.py || fail=1

# ── ⑤ 契约面不得反向依赖实现面 ───────────────────────────────
# port/model 是存储契约，spi 是数据源契约；它们一旦 import 实现包，"端口化"就只剩一个说法。
#
# 2026-11-10 修正：这条检查此前按 `com.jujin.agent.data.(db|adapter|web)` 匹配，
# 而 storage 与 market 改名后**一处都匹配不到** —— 它静默通过了好几天。
# 现在除了改正则，还断言"目录存在且非空"：一条永不执行的断言比没有断言更危险。
check_face() { # $1=目录  $2=标签  $3=禁止的正则
    local dir="$1" label="$2" forbidden="$3" n hits
    if [ ! -d "$dir" ]; then
        echo "❌ 契约面目录不存在: $dir —— 这条断言等于没跑"
        fail=1; return
    fi
    n=$(find "$dir" -name '*.java' 2>/dev/null | wc -l | tr -d ' ')
    if [ "$n" -eq 0 ]; then
        echo "❌ 契约面目录为空: $dir —— 这条断言等于没跑"
        fail=1; return
    fi
    hits=$(grep -rn --include='*.java' -E "$forbidden" "$dir" 2>/dev/null \
        | grep -vE ':[0-9]+: *\*' || true)
    if [ -n "$hits" ]; then
        echo "❌ $label 依赖了实现包（契约面只许依赖契约面）："
        echo "$hits" | sed 's/^/   /'
        fail=1
    fi
}

check_face "jujin-engine/engine-ports/src/main/java" "engine.ports" \
    'import com\.jujin\.agent\.(storage\.db|market\.(adapter|client|collect|derive|service|store|wiring|gateway)\.|content\.)'
check_face "jujin-engine/engine-model/src/main/java" "engine.model" \
    'import com\.jujin\.agent\.(storage\.db|market\.|content\.)'
check_face "jujin-engine/engine-market/src/main/java/com/jujin/agent/market/spi" "market.spi" \
    'import com\.jujin\.agent\.(storage\.db|market\.(adapter|client|collect|derive|service|store|wiring)\.)'

# ── ⑧ 内核不得认识效果层的实现（2026-11-11）────────────────────
# `AgentLoop` 只该问"这次调用批不批"（ToolGate 端口），不该知道"按敏感度分级 + 名字白名单"
# 这套策略——那是 effects 的事。反过来依赖会成**模块环**：effects 要用 runtime 的 ToolSpec/Sensitivity。
# 反向验证过：在 runtime 里 import effects → 立刻红。
# 同时认 import 与**全限定名**：只用 FQN 不 import 是这类断言的经典漏网（本项目在 harness 上踩过）
kernel_leaks=$(grep -rn --include='*.java' -E 'import com\.jujin\.agent\.effects\.|\bcom\.jujin\.agent\.effects\.[A-Z]' \
    jujin-engine/engine-runtime/src/main/java 2>/dev/null | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$kernel_leaks" ]; then
    echo "❌ runtime 不得依赖 effects（内核只认 ToolGate 端口，策略在效果层）:"
    echo "$kernel_leaks" | sed 's/^/   /'
    fail=1
fi

# ── ⑦ 长活的唯一落点（2026-11-11）─────────────────────────────
# 一轮对话有边界，超过边界的工作必须是 run。两条断言把这件事钉死：
#
#   a) `graph.full(` 只许出现在 DiagnosisRunService —— 它是唯一提交/执行深挖的地方。
#      工具里直接调它，就等于"一次工具调用占住一轮几分钟"，而那正是这次改掉的形态。
#   b) abilities 主源码不得裸建线程/池 —— 执行必须经 runs（RunStore + 虚拟线程），
#      否则又会长出第二条不受 run 状态机管理的执行路径。
#
# 反向验证过：把任一情况塞回去，脚本立刻红。
full_calls=$(grep -rn --include='*.java' '\.full(' jujin-engine/engine-abilities/src/main 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' \
    | grep -v 'DiagnosisRunService.java' || true)
if [ -n "$full_calls" ]; then
    echo "❌ full 档只能在 DiagnosisRunService 里执行（工具里直接调 = 一次工具调用占住一轮）:"
    echo "$full_calls" | sed 's/^/   /'
    fail=1
fi

bare_threads=$(grep -rn --include='*.java' -E 'new Thread\(|Executors\.' jujin-engine/engine-abilities/src/main 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$bare_threads" ]; then
    echo "❌ abilities 不得裸建线程/池 —— 执行必须经 runs（RunStore + 虚拟线程）:"
    echo "$bare_threads" | sed 's/^/   /'
    fail=1
fi

# ── ⑥ 上层直连 data.db：只准存量，不准新增（端口化债务棘轮）──────
# 历史：分层后 abilities 9 个文件、app 13 个文件直接注入 store（比 quant/assess 还松），
# 一次改完要动 22 个文件，所以先用"基线 + 棘轮"钉住。
# **2026-11-10 已清零**（22 → 0，过程见 docs/refactor-state.md「端口化债务清零」）：
# scripts/port-debt.txt 现在是空文件，语义从"新增即红"切成**零容忍**。
# 该文件此后只剩一个用途：给"文件移动/改名到 abilities/app"登记豁免。
# 债务变化后请同步更新 scripts/port-debt.txt（脚本会提示）。
debt_list="scripts/port-debt.txt"
if [ -f "$debt_list" ]; then
    actual=$(mktemp)
    # 口径：**表级实现**才算债务。`AccountDatabases`（按账户开库的句柄）与
    # `WriteGate`（写闸）是存储基础设施，不是某张表的实现 —— 一个住在 app 的私有
    # store（如 ScheduleStore）必须用它开自己的库，把它算成"绕过端口直连表"是误判。
    # 2026-11-10 收紧到"除这两个之外的 local.storage.db 导入"。
    # 2026-11-11（S5）扩到 harness/session：上层一律经端口，"这个状态属于谁"才有唯一答案。
    find jujin-engine/engine-abilities/src/main/java jujin-local/local-http/src/main/java \
         jujin-local/local-app/src/main/java jujin-engine/engine-harness/src/main/java \
         jujin-engine/engine-session/src/main/java \
         -name '*.java' -print0 2>/dev/null \
        | xargs -0 -r perl -ne '
            next if $ARGV =~ m{/com/jujin/agent/local/LocalAdapterModule\.java$};
            next unless /^import com\.jujin\.agent\.local\.storage\.db\.(\w+);/;
            my $c = $1;
            next if $c eq "AccountDatabases" || $c eq "WriteGate";
            print "$ARGV\n";' \
        | sort -u > "$actual"
    added=$(comm -13 <(sort "$debt_list") "$actual")
    removed=$(comm -23 <(sort "$debt_list") "$actual")
    if [ -n "$added" ]; then
        if [ -s "$debt_list" ]; then
            echo "❌ 新增了直连 data.db 的代码（应改用 data.port）："
        else
            # 基线已清空 → 这条从"棘轮"变成"零容忍"
            echo "❌ 上层直连了 data.db 的表级实现（基线为空，一条都不允许；应改用 data.port）："
        fi
        echo "$added" | sed 's/^/   /'
        fail=1
    fi
    if [ -n "$removed" ]; then
        echo "ℹ️  端口化债务减少了，请从 $debt_list 删掉这些行："
        echo "$removed" | sed 's/^/   /'
    fi
    rm -f "$actual"
fi

# ── ⑨ 提示词装配的唯一落点（2026-11-11）──────────────────────
# 收口前：输出纪律块（PromptRules）在 9 个类里各拼一次，其中 7 处把**角色正文放在最前**。
# DeepSeek/GLM 用 exact-prefix 缓存，正文从第 0 个字符就分叉 → 最长公共前缀 ≈ 0。
# 分析师节点当年因此只有 1–7% 命中率；debate / observer / manager 一直没人修。
#
# 规矩：assess/render 之外不得出现 PromptRules，装配只能经 SystemPrompts.system / .user
# （前者纪律块在前，后者追加在末尾——两种用法都由这一个类决定）。
# 反向验证过：在 debate 里写一行 PromptRules.JSON_OUT，脚本立刻红。
prompt_leaks=$(grep -rn --include='*.java' 'PromptRules' jujin-engine/engine-assess/src/main 2>/dev/null \
    | grep -v '/assess/render/' | grep -v '/core/PromptRules.java:' \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$prompt_leaks" ]; then
    echo "❌ 提示词绕开了唯一装配点（应改用 render.SystemPrompts）:"
    echo "$prompt_leaks" | sed 's/^/   /'
    fail=1
fi

# 装配点也只在 render：S3c 之后节点包只剩"取数 + 调用 render 的成品提示词"。
# 判据是**调用**而不是 import —— 一句 `SystemPrompts.system(...)` 落在节点包里，
# 就等于那段措辞又回到了节点（这与 ⑪ 的"正文"判据互补：一个管拼、一个管字）。
asm_leaks=$(grep -rn --include='*.java' -E 'SystemPrompts\.(system|user)\(' \
    jujin-engine/engine-assess/src/main 2>/dev/null \
    | grep -v '/assess/render/' | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$asm_leaks" ]; then
    echo "❌ 提示词装配只许在 assess/render（节点包请调用 render 里的成品提示词）:"
    echo "$asm_leaks" | sed 's/^/   /'
    fail=1
fi

# 扫不到东西 = 断言失效：render 里必须真有若干装配调用
asm_calls=$(grep -rn --include='*.java' -E 'SystemPrompts\.(system|user)\(' \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/render 2>/dev/null | wc -l | tr -d ' ')
if [ "$asm_calls" -lt 8 ]; then
    echo "❌ assess/render 里只有 $asm_calls 处 SystemPrompts 装配（期望 ≥8）—— 这条断言可能扫空了"
    fail=1
fi

# ── ⑩ 图机不认识节点（2026-11-11）────────────────────────────
# `flow` 是图机：它只把 JSON 里的 `@name` 解析成执行体。一旦它 import 了某个具体节点，
# "图与节点之间有没有边界"这件事就又没了 —— 换一张图会连带改代码，加一个节点要动图机。
#
# 收口前这张映射表就在 GraphSetup 里（构造器逐个注入 20 个节点 + 20 行 m.put），
# 而它当时住在 graph 包，和 driver 挨着。现在：名字表由 TaskProvider 提供
# （node.NodeTasks），装配在 assembly，flow 只剩"解析 + 执行"。
#
# 反向验证过：在 flow 里 import 一个 node 类 → 立刻红。
flow_leaks=$(grep -rn --include='*.java' -E 'import com\.jujin\.agent\.assess\.(node|analyst|debate|manager|render|store|engine|assembly)\.' \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/flow 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$flow_leaks" ]; then
    echo "❌ flow 不得认识节点实现（图机只解析 @name，实现由 TaskProvider 提供）:"
    echo "$flow_leaks" | sed 's/^/   /'
    fail=1
fi

# 扫不到东西 = 断言失效
flow_files=$(find jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/flow -name '*.java' 2>/dev/null | wc -l | tr -d ' ')
if [ "$flow_files" -lt 2 ]; then
    echo "❌ assess/flow 只有 $flow_files 个文件（期望 ≥2）—— 这条断言可能已经扫不到东西了"
    fail=1
fi

# 装配器也不得认识具体分析师/节点：加一个分析师应当只动接线。
# （它允许 import Analyst 接口与 NodeTasks —— 一个是池的契约，一个是名字表的提供者）
asm_leaks=$(grep -rn --include='*.java' -E 'import com\.jujin\.agent\.assess\.(analyst\.Analyst[A-Z]|debate\.|manager\.)' \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/assembly 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$asm_leaks" ]; then
    echo "❌ 装配器不得逐个认识分析师/节点类（它们该经 List<Analyst> / TaskProvider 进来）:"
    echo "$asm_leaks" | sed 's/^/   /'
    fail=1
fi

# ── ⑪ 提示词正文只在 render（2026-11-11）──────────────────────
# 收口前：7 个分析师各自带一段 prompt 正文、4 个辩论席各带一段、经理带一段 ——
# `assess.analyst` / `assess.debate` / `assess.manager` 一共 6 处提示词字面量。
# 于是"改一句措辞"要动节点实现：评审时看不出这是行为变化还是文案变化。
#
# 现在这些正文全在 `assess.render`（AnalystPrompts / DebatePrompts / ManagerPrompt /
# DiagnosisPrompts / ReportGenerator），节点包只剩"取数、调模型、写键"。
# 判据：节点包里不得出现 text block 正文（装配调用由 ⑨ 单独管）。
#
# 提示词正文现在主要在 `resources/prompts/*.md`，少量仍在 render 的 Java（如复盘结果模板）。
# 已知残留（不在本轮）：`store/DiagnosisMemory` 里有 3 段记忆/复盘模板文本 ——
# 那是"历史数据的展示口径"，随 store 的职责一起定，不跟着提示词走。
prompt_leaks=$(grep -rn --include='*.java' -E '"""' \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/analyst \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/debate \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/manager \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/node 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$prompt_leaks" ]; then
    echo "❌ 提示词正文只许出现在 assess/render（节点包只负责取数与调用）:"
    echo "$prompt_leaks" | sed 's/^/   /'
    fail=1
fi

# 扫不到东西 = 断言失效：render 里必须真的有提示词正文
render_prompts=$(find jujin-engine/engine-assess/src/main/resources/prompts -maxdepth 1 -name '*.md' 2>/dev/null | wc -l | tr -d ' ')
if [ "$render_prompts" -lt 3 ]; then
    echo "❌ 提示词正文资源只有 $render_prompts 个 Markdown 文件（期望 ≥3）—— 这条断言可能扫空了"
    fail=1
fi

# ── ⑫ 业务日期只来自注入时钟（2026-11-11，S6）──────────────────
# "今天"在**账本结算基准 / 记忆过期 / 缓存命中判断**里是业务决策，不是时间戳：
# 各自调 LocalDate.now() 的后果是测试只能靠等待，回测/重放也没法钉住基准日 ——
# 而 S6 顺手修掉的一处真 bug 就是这么来的（角色判责用墙上时间、决策回填用调用方的日期，
# 同一批数据落成两个日期）。
#
# 判据只收 LocalDate.now()（**日期决策**）。Instant.now() 那种"这行是什么时候写的"
# 留下的时间戳不算 —— 注入它只增加噪声，不增加可测性。
clock_leaks=$(grep -rn --include='*.java' 'LocalDate\.now()' \
    jujin-engine/engine-judgment/src/main/java \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/store 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$clock_leaks" ]; then
    echo "❌ 业务日期必须来自注入的 Clock（LocalDate.now(clock)），不得直接取墙上时间:"
    echo "$clock_leaks" | sed 's/^/   /'
    fail=1
fi

# 全仓业务代码禁用默认时区日期/时间：LocalDate.now() / LocalDateTime.now() /
# LocalTime.now() / OffsetDateTime.now() / ZonedDateTime.now() / ZoneId.systemDefault()
# 会随服务器（云端/CI 常为 UTC）漂移；统一走 MarketTime（Asia/Shanghai / 市场时区）
# 或显式 Clock / ZoneId。
timezone_leaks=$(grep -rn --include='*.java' -E \
    '\b(LocalDate|LocalDateTime|LocalTime|OffsetDateTime|ZonedDateTime)\.now\(\s*\)|\b(ZoneId\.systemDefault\(\)|TimeZone\.getDefault\(\))' \
    jujin-engine jujin-local jujin-cloud jujin-bff 2>/dev/null \
    | grep '/src/main/' | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$timezone_leaks" ]; then
    echo "❌ 业务时间必须显式指定时区（MarketTime / Clock / ZoneId），不得使用默认时区:"
    echo "$timezone_leaks" | sed 's/^/   /'
    fail=1
fi
timezone_uses=$(grep -rn --include='*.java' 'MarketTime\.' \
    jujin-engine jujin-local jujin-cloud 2>/dev/null \
    | grep '/src/main/' | grep -vE ':[0-9]+: *(\*|//)' | wc -l | tr -d ' ')
if [ "$timezone_uses" -lt 30 ]; then
    echo "❌ 只扫到 $timezone_uses 处 MarketTime 使用时区口径（期望 ≥30）—— 这条断言可能扫空了"
    fail=1
fi

# 扫不到东西 = 断言失效：这两处本来就有若干注入点
clock_uses=$(grep -rn --include='*.java' 'LocalDate.now(clock)' \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/store \
    jujin-engine/engine-judgment/src/main/java \
    jujin-local/local-adapters/src/main/java 2>/dev/null | wc -l | tr -d ' ')
if [ "$clock_uses" -lt 3 ]; then
    echo "❌ 只扫到 $clock_uses 处注入时钟的调用（期望 ≥3）—— 这条断言可能扫空了"
    fail=1
fi

# ── ⑬ 模型调用的两处等待都必须有上限（2026-11-11）──────────────
# 依据：真模型实跑里，旧实例的「基本面 analyst starting」之后再没有 done —— 同批六个
# 分析师 20 秒内就完成了，整条诊断却停在原地，前端进度条不动、请求没有回音。
# 两处"无声等待"是候选根因，都改成有上限：
#   a) 全局并发槽位：`Semaphore.acquire()` 无上限 → tryAcquire(timeout) + 明确报错
#   b) 分析师的 LLM 会话：多层重试叠加最坏 20 分钟 → future.get(budget) + 按缺失处理
# 反向验证过：把任一处换回无上限写法，脚本立刻红。
unbounded_wait=$(grep -rn --include='*.java' \
    -E '(GLOBAL_CONCURRENCY|globalConcurrency\(\)|sem)\.(acquire|acquireUninterruptibly)\(\)' \
    jujin-engine/engine-llm/src/main 2>/dev/null | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$unbounded_wait" ]; then
    echo "❌ LLM 并发槽位不得无上限等待 —— 等不到要抛错，不能静默挂住:"
    echo "$unbounded_wait" | sed 's/^/   /'
    fail=1
fi
# 扫不到东西 = 断言失效：这两个"有上限"的写法本来就必须在
# 槽位实现位于 engine-llm（LlmHttpTransport），按包扫描才不会被下一次搬动骗过
bounded_wait=$(grep -r --include='*.java' -c 'tryAcquire(' \
    jujin-engine/engine-llm/src/main/java/com/jujin/agent/llm 2>/dev/null \
    | awk -F: '{ s += $2 } END { print s + 0 }')
budgeted_call=$(grep -c 'future.get(owner.budgetSeconds()' \
    jujin-engine/engine-assess/src/main/java/com/jujin/agent/assess/analyst/AnalystRuntime.java 2>/dev/null || true)
if [ "${bounded_wait:-0}" -lt 1 ] || [ "${budgeted_call:-0}" -lt 1 ]; then
    echo "❌ 扫不到有上限的等待（槽位 tryAcquire=${bounded_wait}，分析师预算=${budgeted_call}）—— 这条断言可能扫空了"
    fail=1
fi

if [ "$fail" -eq 0 ]; then
    n=$(wc -l < "$tmp" | tr -d ' ')
    echo "✅ quant 包依赖是 DAG（扫描 $SRC_FILES 个源文件，$n 条跨包依赖，0 环），quant/assess 均不依赖 data.db；storage 契约面无反向依赖，端口化债务未增加；提示词正文与装配只在 render；图机（flow）不认识节点；业务日期只来自注入时钟；模型调用的等待都有上限"
fi
exit "$fail"
