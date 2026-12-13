#!/usr/bin/env bash
# 已退场组件的防复活断言。
#
# 为什么需要它：这类残留的特征是「不复用、不报错、只是还在」—— 代码评审最容易漏，
# 而 grep 不会。项目里已经吃过同类亏（LlmGate 两份 503 清单、批量诊断两份上限）。
#
# 用法：bash scripts/check-retired.sh    （CI 里跑；命中即非零退出）

set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 1
fail=0

# ── 扫描目标自检 ───────────────────────────────────────────────
# 2026-12-13：原先多处仍 grep 旧模块名 glob（模块拆分后匹配 0），
# 断言静默通过。现在统一从真实主源码根扫描，并在目标为空时直接失败 ——
# 一条永不执行的断言比没有断言更危险。
MAIN_DIRS=()
for d in jujin-engine/*/src/main jujin-local/*/src/main jujin-cloud/*/src/main jujin-bff/src/main; do
    [ -d "$d" ] && MAIN_DIRS+=("$d")
done
ALL_SRC_DIRS=()
for d in jujin-engine/*/src jujin-local/*/src jujin-cloud/*/src jujin-bff/src; do
    [ -d "$d" ] && ALL_SRC_DIRS+=("$d")
done
POM_FILES=()
for p in pom.xml jujin-engine/*/pom.xml jujin-local/*/pom.xml jujin-cloud/*/pom.xml jujin-bff/pom.xml; do
    [ -f "$p" ] && POM_FILES+=("$p")
done
if [ ${#MAIN_DIRS[@]} -eq 0 ]; then
    echo "❌ 主源码扫描目标为空（没有 jujin-*/src/main 目录）—— 退场断言等于没跑"
    exit 1
fi
MAIN_JAVA=$(find "${MAIN_DIRS[@]}" -name '*.java' 2>/dev/null | wc -l | tr -d ' ')
if [ "${MAIN_JAVA:-0}" -eq 0 ]; then
    echo "❌ 主源码扫描目标为空（${#MAIN_DIRS[@]} 个目录下 0 个 Java 文件）—— 退场断言等于没跑"
    exit 1
fi
if [ ${#POM_FILES[@]} -eq 0 ]; then
    echo "❌ POM 扫描目标为空 —— 依赖层断言等于没跑"
    exit 1
fi

check() {
    local symbol="$1" why="$2"
    local hits
    # 跳过纯注释行：退场断言关心的是**代码**，不是文档里提到过它
    # （注释里写"当初 ChatAgent 怎么做的"是有价值的上下文，不该被这条断言禁止）
    # 跳过两类"提及但不是在复活"的行：
    #   ① 纯注释行 —— 注释里写"当初 ChatAgent 怎么做的"是有价值的上下文
    #   ② LegacyTables.java —— 退场表清理清单的**唯一合法落点**。
    #      只跳过这一个文件，而不是放宽成"含 DROP TABLE 就豁免"：
    #      后者会让真正的复活也漏过去。
    # 注释形态要覆盖三种：`//`、续行 `* ...`、以及单行 `/** ... */`
    # （最后一种原先漏了 —— 断言一命中只在 Javadoc 里被提到的符号就会误报）
    hits=$(grep -rn --include='*.java' "$symbol" "${MAIN_DIRS[@]}" 2>/dev/null \
        | grep -vE ':[0-9]+: *(/\*|\*|//)' \
        | grep -v 'LegacyTables.java' || true)
    if [ -n "$hits" ]; then
        echo "❌ 已退场符号仍存在: $symbol"
        echo "   原因: $why"
        echo "$hits" | sed 's/^/   /'
        fail=1
    fi
}

# ── 2026-11-15：P2 兼容项退场 ───────────────────────────────
check "DEEPSEEK_API_KEY" "LLM key 只认 LLM_API_KEY；厂商别名回退已删除"
check "valuecontrarian" "策略别名已删除，只接受 canonical strategy id"

legacy_root_links=$(grep -n 'createSymbolicLink'     jujin-local/local-market/src/main/java/com/jujin/agent/local/market/wiring/StorageWiring.java 2>/dev/null || true)
if [ -n "$legacy_root_links" ]; then
    echo "❌ 旧私有根又恢复自动符号链接（必须先手动迁移，不能双根并存）:"
    echo "$legacy_root_links" | sed 's/^/   /'
    fail=1
fi

# ── 2026-12-11：数据迁移窗口提前关闭 ───────────────────────
# 运行时自动迁移已删除；旧数据只能走离线工具。这里做静态防复活，
# 不再用日期门（否则每次构建都会在截止日后报同一条已知状态）。
check "LayoutMigration"        "目录布局自动迁移已删除；旧布局只能离线迁移"
check "migrateLegacy"          "运行时旧数据迁移已删除；旧数据只能走离线工具"
check "LegacyAccountMigration" "账户账本旧库自动迁移已删除；请用离线迁移"
check "ContentLegacyMigration" "旧输出目录自动迁移已删除；请用离线迁移"

# ── 2026-11-15：独立 Token Gateway 退场 ─────────────────────
# 目标边界是 App → Nginx → BFF → Agent → Provider；provider key/LLM 调用/计价/账单
# 都在 Agent。架构确认时曾把 Gateway 留成“迁移完成前有效”的兼容路径，结果没有
# 截止条件，代码和文档漂了很久；这里锁死，防止从历史分支/旧配置里再长回来。
check "GatewayTokenRegistry"  "gateway token 缓存通道已删除；Agent 只用 LLM_API_KEY"
check "GatewayTokenContext"   "请求级 gateway token 绑定已删除；LLM 客户端直连 provider"
check "CloudGatewayTokenClient" "cloud 向 BFF 换 gateway token 的客户端已删除"
check "GATEWAY_TOKEN_HEADER"  "Agent 不再接受/转发 X-Gateway-Token"
check "BFF_GATEWAY"           "BFF Gateway token 配置已删除；不要再引入 gateway 密钥/模型白名单"
check "gateway-token"         "BFF gateway-token 端点已删除；不要恢复为 LLM 出口"

# ── 2026-11-05 cutover：规则路由整体退场 ─────────────────────
check "routeIntent"           "ChatAgent 的 8 个 case 已由能力池工具取代（切到 agent 路径）"
check "handleGeneralChat"      "循环本身就是 agent，旧的手写对话兜底不该存在"
check "diagnosisStreaming"     "agent 自己持有流：进度走会话事件流，不再返回 streamUrl"
check "ChatAgent"              "路由层已删除；对话一律走 harness/agent/AgentTurn"
# 2026-11-11：流派定义改名。旧名同时暗示"关于某个主体的档案"，而 Profile 已在
# PmProfile（PM 档案）/ 用户画像 上另有所指 —— 一个词两种语义，读代码会以为它们同类。
check "InvestStyleProfile"    "流派定义已改名 InvestStyle（Profile 只用于"关于某个主体的资料"，如 PmProfile）"
check "defaultProfile"        "已改名 defaultStyle()，与新类型名一致"
# 2026-11-11：实时诊断的节点归因曾经全写进 _replay 账户（端到端实跑抓到）。
# 根因是引擎留了"不带 accountId"的便捷重载，默认落重放账户，而 HTTP 实时路径恰好调它们。
# 重载已删除（编译器守住了），这里再补一条静态断言：**app 侧不得出现重放账户**。
replay_leaks=$(grep -rn --include='*.java' 'REPLAY_ACCOUNT\|"_replay"' \
    jujin-local/local-http/src/main jujin-local/local-app/src/main jujin-engine/engine-abilities/src/main 2>/dev/null \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$replay_leaks" ]; then
    echo "❌ 实时路径不得使用重放账户（_replay）：归因/账本会写错账户"
    echo "$replay_leaks" | sed 's/^/   /'
    fail=1
fi

check "IntentClassifier"       "意图识别被模型选工具取代"
check "ChatResponse"           "响应类型统一为纯文本"
check "ChatMemory"             "对话历史已并入会话事件流（message 事件）—— 两套存储 = 两条时间线"
check "ChatMessage"            "同上"

# ── 2026-11-05 删除 shadow ──────────────────────────────────
check "ShadowRunner"           "agent 能调同一个 DAG，没有第二条管线可对照"
check "shadow_turn"            "表与代码一并删除（已有库中的表留给你决定是否 DROP）"
# ── 2026-11-05：画像多轮引导状态机退场 ──
# 它是最后一处"固定问卷脚本取代模型"的地方：服务端按 userId 存"问到第几步"，
# 模型只负责把用户原话转发进去。留着就是两套画像逻辑，必然漂移。
check "ProfileGuidanceAgent"   "画像改由 setup_profile 一次写字段；固定问卷脚本已删"
check "ConversationSession"    "引导进度状态机已删（步进/追问交给模型）"
check "StartGuidance"          "/api/profile/guidance/start 路由已删"
check "AnswerGuidance"         "/api/profile/guidance/answer 路由已删"
check "ConfirmProfile"         "/api/profile/guidance/confirm 路由已删"

# ── 2026-11-08 消掉第二套工具循环（D1）────────────────────
# `LlmClient.chatWithTools` 把"多轮循环 + 执行工具"包在 HTTP 客户端里，
# 与 AgentLoop 并存 = 同一件事两个答案：那份没有审批、没有事件、
# 没有停止语义、单轮工具数无上限。DAG 的 manager 节点正是走它。
# 现在工具循环交回 AgentLoop（ResearchManager.synthesize），实现与接口一并删除。
check "chatWithTools"  "工具循环只在 AgentLoop 里；客户端只回答'这一轮模型要什么'"
check "ToolExecutor"   "工具执行器是 chatWithTools 的伴生接口，随它一起退场"

# ── 2026-11-09 回测编排收敛（C2）──────────────────────────
# BacktestEngine 曾自带一张**静态**进度表（initProgress/updateProgress/…），
# 与 BacktestRuns（abilities 里那张）并存 —— 两张表意味着"回测跑到哪了"有两个答案：
# HTTP 进度端点读静态表，agent 的 get_backtest_result 读另一张，重启后各自失效。
# 现在只有 BacktestJobService 的注册表，进度与结果都从它读。
check "ProgressTracker"  "回测进度表只剩 BacktestJobService 的一张；静态表已随引擎退场"
check "initProgress"     "runId 由 BacktestJobService 生成，不再由引擎静态方法分配"

# 编排点唯一性 —— "跑一次回测"只允许有一个地方做。
# C2 之前有两条路各自组装 config/信号源/择时门/组合，结果阈值默认值分两份、
# 结果可达性也不一致。这里锁的不是某个变量名（那样换个变量名就绕过了，
# 实测过），而是**引擎这个类型本身**：只允许编排点与装配点引用它。
# 任何第三处沾到 BacktestEngine，就是把编排又拆了一份。
#
# 装配点 = 唯一绑它的那个 wiring（C3 之前是 AnalysisModule 的单文件；
# 拆分后这行搬到了 QuantWiring）。允许的**文件名**要跟着搬 ——
# 否则断言拦下的只是搬家，不是第二套编排。
orchestration=$(grep -rn --include='*.java' -E "\bBacktestEngine\b" "${MAIN_DIRS[@]}" 2>/dev/null \
    | grep -v 'BacktestJobService.java' \
    | grep -v 'BacktestEngine.java' \
    | grep -v 'QuantWiring.java' \
    | grep -vE ':[0-9]+: *(\*|//)' || true)
if [ -n "$orchestration" ]; then
    echo "❌ 回测编排出现第二个落点（BacktestEngine 只应由 BacktestJobService 使用）:"
    echo "$orchestration" | sed 's/^/   /'
    fail=1
fi

# ── 2026-11-09 C4：公开库的表只许有一处 DDL ────────────────
# `market_context` 曾有两处 DDL：db/schema/quote/V100__init.sql（真正执行）与
# MarketDailyStore 里一对**从未被执行**的常量。两者说的还不一样（as_of TEXT vs DATE、
# 数值列 NOT NULL vs 可空），且常量里描述的 daily_chunk 早已改名 daily_universe。
# 同一张表两处 DDL 的危险在于：改对了那处、生效的是另一处。
#
# 注意**不用**"禁止一切内联建表"来实现：账户私有库（schedule/playbook/attribution…）
# 的表本来就由各自 store 随用随建，那是另一套归属。这里只查"公开库 schema 里已经
# 声明的表，是否又在 Java 里建了一遍"。
# 线上表清单从 schema 读 —— **路径必须指对**。2026-11-10 发现它仍指向
# `jujin-agent-data/.../db/schema`，而 schema 在拆模块时已搬到 storage：
# glob 匹配不到任何文件 → 循环跑 0 次 → 这条断言**静默失效**了好几天。
# 所以下面先断言"读到了表"，读不到就报错：一条永不执行的断言比没有断言更危险。
schema_sql="jujin-local/local-storage/src/main/resources/db/schema"
tables=$(grep -rhoE 'CREATE TABLE IF NOT EXISTS [a-z_]+' $schema_sql/*/*.sql 2>/dev/null \
    | awk '{print $NF}' | sort -u)
if [ -z "$tables" ]; then
    echo "❌ 读不到公开库表清单（$schema_sql/*/*.sql）—— 路径失效，这条断言等于没跑"
    fail=1
fi
for t in $tables; do
    dup=$(grep -rn --include='*.java' "CREATE TABLE IF NOT EXISTS $t" "${MAIN_DIRS[@]}" 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' || true)
    if [ -n "$dup" ]; then
        echo "❌ 表 $t 在 Java 里又建了一次（schema 唯一来源是 db/schema/*/*.sql ——公开库与账户库都算）:"
        echo "$dup" | sed 's/^/   /'
        fail=1
    fi
done

# ── 2026-11-08 清理死代码（A4）─────────────────────────────
# ModelTier / ModelTierPolicy：三档模型路由（FAST/DEEP/THINKING）写完后从未接线 ——
# 全仓只有这两个文件互相引用，生产与测试都零调用。真正的档位选择在
# LlmClientDefault 的三个独立客户端（fast/deep/thinking）里，这里是一份平行设计。
# 留着最坏的结果不是浪费，而是**下一个人以为它生效了**，按它调参。
check "ModelTier"              "模型档位路由是平行设计，真实档位在 LlmClientDefault 的三客户端上"

# abilities 的 package-info 曾声明成 com.jujin.agent.tools（目录是 abilities/）：
# 一个不存在的包名。javac 不校验目录与包名一致，所以它能编译、能发布、能被引用，
# 只是让 IDE 与 grep 全都找不到这个包 —— 属于"不报错但说错了"。
check "package com.jujin.agent.tools" "abilities 的包名就是 com.jujin.agent.abilities，不得漂移"

# StyleMatcher / StyleBasedStockPicker：从 init 起就没有任何生产消费者（git log -S 只有
# "新增"和"搬迁"两次，没有过调用方被删的提交）。它们想做的事已经各有活路径：
#   画像 → 诊断风格：AnalysisModule 从 AGENT_INVEST_STYLE 绑定，或由模型经
#     deep_diagnosis 的 style 参数传入（get_profile 工具让它看得到画像）；
#   按风格选股：StrategyPlugin + ScoreSlot + BatchScoringService。
# 再留一份就是同一个决策的第三条路径 —— 这个项目退场组件的第一大原因。
check "StyleMatcher"           "画像→诊断风格已有配置与模型传入两条活路径，不需要第三条硬编码映射"
check "StyleBasedStockPicker"  "按风格选股已由策略层（StrategyPlugin/ScoreSlot）承担"

# ── 2026-11-08 删除 run_script / GraalJS（A5）───────────────
# 原本的设想：让模型写 JS 把工具串起来，"改"落在搭接上而非改 Java。
# 删掉的理由不是"用不上"，而是**它是第三种表达方式**：
#   编排要么走 DAG（确定性、可契约校验、可回测重放），
#   要么走 AgentLoop（模型直接多次调工具）——
#   中间再插一门语言，只多出：63MB 运行时、一层沙箱逃逸面、以及
#   一个从未 registerInto 过的工具（模型从来就没见过它）。
# 另注：ToolRegistry.get() 不随之删除 —— AgentLoop 的审批判定要用它拿 sensitivity。
check "ScriptHost"   "GraalJS 脚本宿主已删除：串联由模型直接多次调用工具完成"
check "run_script"   "脚本工具从未进能力目录；编排走 DAG 或 AgentLoop"

# 依赖层断言：模块已删，pom 不得把 graalvm 引回来（否则又是 63MB）
if grep -q "graalvm" "${POM_FILES[@]}" 2>/dev/null; then
    echo "❌ 已删除的 GraalJS 依赖被重新引入（约 63MB）:"
    grep -n "graalvm" "${POM_FILES[@]}" 2>/dev/null | sed 's/^/   /'
    fail=1
fi

# ── 2026-11-09 handler 不再接异常（C5）────────────────────
# ApiSupport.fail 与全局 ErrorHandler 做的是同一件事：ApiException 原样抛回、
# 其余记日志转 500。于是 32 个 handler 各包一层 try/catch 去调它，而那层 catch
# 只会重复一次同样的判断。写回来 = 错误映射又有两个答案。
check "ApiSupport.fail"  "错误映射只有 ErrorHandler 一处；handler 直接抛异常"

# ── 依赖方向（模块边界不得回落）─────────────────────────────
layers() {
    local from="$1" to="$2" label="$3"
    local hits
    if [ ! -d "$from/src/main" ]; then
        echo "❌ 依赖方向扫描目标不存在: $from/src/main —— 这条断言等于没跑"
        fail=1
        return
    fi
    hits=$(grep -rn --include='*.java' "import com\.jujin\.agent\.$to" "$from"/src/main 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' || true)
    if [ -n "$hits" ]; then
        echo "❌ 依赖方向越界: $label"
        echo "$hits" | sed 's/^/   /'
        fail=1
    fi
}
# 存储层在最底：只许依赖框架与**零依赖原语**。它一旦 import 领域层，"改一张表要懂采集/分析" 就回来了。
# 2026-11-10：storage 已独立命名空间（com.jujin.agent.storage.*），不再与 data 共用前缀。
# 2026-11-11：从禁向上清单里去掉 runtime —— storage 现在实现 runtime 定义的端口
# （FileRunStore implements RunStore）。方向是「适配器 → 端口」，runtime 本身零内部依赖，
# 不是"上层"；把它算作越界，等于要求适配器住进内核。
for up in quant assess abilities harness web app; do
    layers jujin-local/local-storage "$up" "storage 不得依赖 $up"
done

# judgment 是"判断闭环"的唯一落点：回填 → 履历 → 校准 → 心法沉淀。
# 它只认存储端口与账本，**不认识分析、工具面与界面** —— 一旦回头认识 assess，
# "谁负责判断被兑现"就又有两个答案（PmProfile 留在 assess 只是因为档案要带流派配置，
# 它消费 judgment，不是 judgment 的上级）。
for up in assess abilities harness web app content market indicators session effects runtime account cli; do
    layers jujin-engine/engine-judgment "$up" "judgment 不得依赖 $up"
done

# ── 调度器只负责"什么时候跑"（2026-11-11）──────────────────────
# 任务**定义**归各自的域：采集 → market、预计算/评分 → quant、清理 → storage、复盘 → assess。
# 判据：ScheduledTasks 里不得再出现这些具体服务的类型名 —— 一旦出现，说明又有人在调度器里
# 写业务步骤，换个入口（CLI/独立 worker）就得把这段抄一遍。
# 反向验证过：塞一句 DataCollector 进去，脚本立刻红。
SCHED_TASKS="jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduledTasks.java"
sched_leaks=""
if [ ! -f "$SCHED_TASKS" ]; then
    echo "❌ 调度器扫描目标不存在: $SCHED_TASKS —— 这条断言等于没跑"
    fail=1
else
    sched_leaks=$(grep -nE 'DataCollector|SectorCollector|MarginCollector|ValuationCollector|ConsensusCollector|BatchScoringService|FactorPrecomputeService|PayloadStore' \
        "$SCHED_TASKS" 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' || true)
fi
if [ -n "$sched_leaks" ]; then
    echo "❌ 调度器里出现了具体的域服务（任务定义应放在所属域，见 MarketCollectionTasks / PrecomputeTasks / RetentionSweep）:"
    echo "$sched_leaks" | sed 's/^/   /'
    fail=1
fi

layers jujin-engine/engine-abilities harness  "abilities 不得依赖 harness"
layers jujin-engine/engine-abilities web   "abilities 不得依赖 web/scheduler"
layers jujin-engine/engine-harness   web   "harness 不得依赖 web/scheduler"
# app 曾声明依赖 cli，但一处都没 import —— 代价是把 JLine（TUI 的行编辑库）
# 一路带进了服务端的 shaded jar。cli 是终端传输层，服务端不需要它。
layers jujin-local/local-app       cli      "app 不得依赖 cli（会把 JLine 打进服务端 jar）"


# 外壳层不得认识领域实现：harness 只许依赖 runtime 的 AgentModel 端口。
# 曾经用 `model instanceof com.jujin.agent.assess.runtime.LlmAgentModel` 开流式增量 ——
# 全限定名绕过了 import 审查，check-deps 看不见，IDE 的依赖矩阵也看不见。
harness_leaks=$(grep -rn --include='*.java' 'com\.jujin\.agent\.assess\.' \
    jujin-engine/engine-harness/src/main/java 2>/dev/null \
    | grep -vE ':[0-9]+: *\*|:[0-9]+: *//' || true)
if [ -n "$harness_leaks" ]; then
    echo "❌ harness 主源码引用了 assess 的具体实现（应只用 runtime 的端口）："
    echo "$harness_leaks" | sed 's/^/   /'
    fail=1
fi

# 旧命名空间 com.jujin.agent.support.* 已并入 abilities.support（2026-11-10）。
# 那里曾同时存在两个包，导致"support 下的服务超过 X 个就拆模块"这条判据永远数不到全部。
support_leaks=$(grep -rln --include='*.java' '^package com\.jujin\.agent\.support' \
    "${ALL_SRC_DIRS[@]}" 2>/dev/null || true)
if [ -n "$support_leaks" ]; then
    echo "❌ 出现了已退役的命名空间 com.jujin.agent.support（应放 abilities.support）："
    echo "$support_leaks" | sed 's/^/   /'
    fail=1
fi

# ── 3D：账户上下文不得回退成“当前账户”（2026-11-12）────────────
# Handler 只能经 RequestAccounts 从 RequestContext 取账户；存储/服务必须显式收 accountId。
# Java 侧还有 AccountBoundaryGuardTest / AccountKeyGuardTest，这里再加一道源码 grep：
# 两条断言都便宜，且能在“没跑测试”的 verify 阶段先拦住。
handler_accounts=$(grep -rn --include='*.java' -E '\baccounts\s*\.\s*current(Id)?\s*\('     jujin-local/local-http/src/main/java/com/jujin/agent/local/http/handler 2>/dev/null     | grep -vE ':[0-9]+: *(/\*|\*|//)' || true)
if [ -n "$handler_accounts" ]; then
    echo "❌ Handler 又出现隐式当前账户（必须用 RequestAccounts 从 RequestContext 取）:"
    echo "$handler_accounts" | sed 's/^/   /'
    fail=1
fi

account_store_leaks=$(grep -nE '\bAccountStore\b|\.currentId\s*\(|\.current\s*\('     jujin-local/local-storage/src/main/java/com/jujin/agent/local/storage/account/WatchlistStore.java     jujin-engine/engine-quant/src/main/java/com/jujin/agent/quant/portfolio/PortfolioService.java     jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduleService.java     jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduleRunner.java 2>/dev/null     | grep -vE ':[0-9]+: *(/\*|\*|//)' || true)
if [ -n "$account_store_leaks" ]; then
    echo "❌ 账户存储/服务又依赖当前账户（应显式接收 accountId）:"
    echo "$account_store_leaks" | sed 's/^/   /'
    fail=1
fi

if [ "$fail" -eq 0 ]; then
    echo "✅ 退场符号与依赖方向均合规（扫描 ${#MAIN_DIRS[@]} 个主源码目录 / ${MAIN_JAVA} 个 Java 文件，${#POM_FILES[@]} 个 POM）"
fi
exit "$fail"
