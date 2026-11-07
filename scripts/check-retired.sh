#!/usr/bin/env bash
# 已退场组件的防复活断言。
#
# 为什么需要它：这类残留的特征是「不复用、不报错、只是还在」—— 代码评审最容易漏，
# 而 grep 不会。项目里已经吃过同类亏（LlmGate 两份 503 清单、批量诊断两份上限）。
#
# 用法：bash scripts/check-retired.sh    （CI 里跑；命中即非零退出）

set -u
fail=0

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
    hits=$(grep -rn --include='*.java' "$symbol" jujin-agent-*/src/main 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' \
        | grep -v 'LegacyTables.java' || true)
    if [ -n "$hits" ]; then
        echo "❌ 已退场符号仍存在: $symbol"
        echo "   原因: $why"
        echo "$hits" | sed 's/^/   /'
        fail=1
    fi
}

# ── 2026-11-05 cutover：规则路由整体退场 ─────────────────────
check "routeIntent"           "ChatAgent 的 8 个 case 已由能力池工具取代（切到 agent 路径）"
check "handleGeneralChat"      "循环本身就是 agent，旧的手写对话兜底不该存在"
check "diagnosisStreaming"     "agent 自己持有流：进度走会话事件流，不再返回 streamUrl"
check "ChatAgent"              "路由层已删除；对话一律走 harness/agent/AgentTurn"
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

# ── 依赖方向（模块边界不得回落）─────────────────────────────
layers() {
    local from="$1" to="$2" label="$3"
    local hits
    hits=$(grep -rn --include='*.java' "import com\.jujin\.agent\.$to" "$from"/src/main 2>/dev/null \
        | grep -vE ':[0-9]+: *(\*|//)' || true)
    if [ -n "$hits" ]; then
        echo "❌ 依赖方向越界: $label"
        echo "$hits" | sed 's/^/   /'
        fail=1
    fi
}
layers jujin-agent-abilities harness  "abilities 不得依赖 harness"
layers jujin-agent-abilities web      "abilities 不得依赖 web"
layers jujin-agent-harness   web      "harness 不得依赖 web"

if [ "$fail" -eq 0 ]; then
    echo "✅ 退场符号与依赖方向均合规"
fi
exit "$fail"
