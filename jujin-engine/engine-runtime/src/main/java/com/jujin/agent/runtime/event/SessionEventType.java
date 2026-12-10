package com.jujin.agent.runtime.event;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 会话事件类型 —— **类型名、分组、阶段三者在这里一次绑定**。
 *
 * <h2>为什么绑在一起</h2>
 * 以前类型名字符串散在三处（{@code EventProtocol.typeOf} 的 switch、{@code SessionRecorder}
 * 里手写的 {@code "message"} / {@code "turn_state"}、以及各能力自己起的进度名），
 * 分组信息根本不存在。于是"这个事件算开始还是结束"只能靠人记 —— 记错了客户端就挂死。
 *
 * <p>现在每个类型是一个枚举常量，名字/组/阶段在同一行声明，**无法漂移**
 * （solon-ai 的 {@code ChatEventType} 用同样的做法：构造时就绑定 group + phase）。
 *
 * <p>协议版本不受影响：{@link #type()} 就是原来的字符串，线上格式一字未变。
 */
public enum SessionEventType {

    /** 一轮开始。 */
    TURN_STARTED("turn_started", EventGroup.LIFECYCLE, Phase.START),

    /** 一轮结束（模型收尾 / 触顶 / 失败都会发）。 */
    FINISHED("finished", EventGroup.LIFECYCLE, Phase.END),

    /** 轮状态迁移（RUNNING / IDLE / AWAITING_USER / INTERRUPTED）。 */
    TURN_STATE("turn_state", EventGroup.LIFECYCLE, Phase.INFO),

    /** 一次模型响应返回（带本轮是否要调工具）。 */
    MODEL_RESPONDED("model_responded", EventGroup.STEP, Phase.INFO),

    /** 工具开始执行。 */
    TOOL_STARTED("tool_started", EventGroup.TOOL, Phase.START),

    /** 工具执行结束（成功/失败都发）。 */
    TOOL_FINISHED("tool_finished", EventGroup.TOOL, Phase.END),

    /**
     * 跨轮工具台账（摘要 + evidenceId + 原始结果）。
     *
     * <p>给历史恢复和按需展开用，**不直播给客户端**；客户端仍只看
     * {@link #TOOL_STARTED}/{@link #TOOL_FINISHED}。
     */
    TOOL_LEDGER("tool_ledger", EventGroup.PROGRESS, Phase.INFO),

    /** 一条完整对话消息（用户或助手）。 */
    MESSAGE("message", EventGroup.TEXT, Phase.INFO),

    /** 模型正文增量（token 级流式）。 */
    MODEL_DELTA("model_delta", EventGroup.TEXT, Phase.DELTA),

    /**
     * 本轮先前流出的正文作废（缺证据 → 强制补工具 → 重写结论）。
     *
     * <p>客户端必须清空当前气泡正文再继续接收 delta，否则会出现两段并列结论。
     * 事件流里保留原 delta 供审计，不物理删除。
     */
    ANSWER_RETRACTED("answer_retracted", EventGroup.TEXT, Phase.INFO),

    /** 用户补充已注入本轮上下文（循环在下一次模型调用前发出）。 */
    STEER_APPLIED("steer_applied", EventGroup.STEP, Phase.INFO),

    /** 本轮结束/被停止，未消费的补充转入排队。 */
    STEER_QUEUED("steer_queued", EventGroup.STEP, Phase.INFO),

    /** 补充没送达（转排队也失败）。必须显式告知，不许静默。 */
    STEER_DROPPED("steer_dropped", EventGroup.STEP, Phase.INFO),

    /** 本轮上下文被压缩（只改送模型的视图，不改事件流）。 */
    CONTEXT_COMPRESSED("context_compressed", EventGroup.STEP, Phase.INFO),

    /** 历史工具台账里出现过期证据，需要刷新；日志/监控据此告警。 */
    TOOL_FRESHNESS_ALERT("tool_freshness_alert", EventGroup.PROGRESS, Phase.INFO),

    /** 跨轮摘要更新（{@code coversUpTo} 之前的消息由 {@code text} 代表）。 */
    CONTEXT_DIGEST("context_digest", EventGroup.STEP, Phase.INFO),

    /** HITL：一批工具调用需要用户审批，循环暂停在 tool_calls 之前。 */
    APPROVAL_REQUESTED("approval_requested", EventGroup.STEP, Phase.INFO),

    /** HITL：用户对某一次 tool call 的决策。 */
    APPROVAL_DECIDED("approval_decided", EventGroup.STEP, Phase.INFO),

    /** HITL 审批卡过期或新轮次取代。 */
    APPROVAL_EXPIRED("approval_expired", EventGroup.STEP, Phase.INFO),

    /** HITL 已从决策恢复执行。 */
    APPROVAL_RESUMED("approval_resumed", EventGroup.STEP, Phase.INFO),

    /** 内部盯盘事件（价格/公告/财报/资金流）已去重入库，等待合并复核。 */
    WATCH_EVENT("watch_event", EventGroup.PROGRESS, Phase.INFO),

    /** 一次事件盯盘只读复核结束（成功或失败都记）。 */
    WATCH_REVIEW("watch_review", EventGroup.STEP, Phase.INFO),

    /** 消息级 rewind：截断对话上下文，不删除/回滚工具副作用。 */
    MESSAGE_REWIND("message_rewind", EventGroup.STEP, Phase.INFO),

    /** 模型记录了一个独立于 turn 的用户问题（等待用户回答）。 */
    QUESTION_REQUESTED("question_requested", EventGroup.STEP, Phase.INFO),

    /** 用户回答了一个待答问题。 */
    QUESTION_ANSWERED("question_answered", EventGroup.STEP, Phase.INFO),

    /** 待答问题被撤回。 */
    QUESTION_WITHDRAWN("question_withdrawn", EventGroup.STEP, Phase.INFO),

    /**
     * 压缩失败后的上下文恢复状态：required / rebuilding / completed / failed。
     *
     * <p>事件流是唯一真相；不新增会话元数据表。客户端看到 required 时应提示
     * “下一次发送会重建上下文”，而不是静默继续。
     */
    CONTEXT_REBUILD("context_rebuild", EventGroup.STEP, Phase.INFO),

    /**
     * 数字接地校验发现"没有出处的数字"（回答末尾已附脚注，这条是给监控的）。
     *
     * <p><b>刻意不算进展信号</b>（见 {@link #isProgressSignal}）：它在 {@code finished}
     * 之后才发 —— 那时这一轮已经收尾，拿它刷新看门狗只会掩盖真正的卡顿。
     */
    GROUNDING_WARN("grounding_warn", EventGroup.STEP, Phase.INFO),

    /**
     * 动作接地校验发现"声称做过、但本轮工具结果里没有记录"（回答末尾已附脚注）。
     *
     * <p>与 {@link #GROUNDING_WARN} 同理：它在 {@code finished} 之后发，**不算进展信号**。
     */
    ACTION_WARN("action_warn", EventGroup.STEP, Phase.INFO);

    /**
     * 这条事件算不算**这一轮有进展**。
     *
     * <h2>为什么要这条规则</h2>
     * 进程心跳只能回答"服务还活着"：一个卡在工具里的轮次照样有心跳，界面上就是永远转圈。
     * 进展必须由**实质事件**驱动，而不是定时器。cindy 的规则写得很准：
     * {@code status}/{@code usage} 这类传输层心跳不得刷新"零事件看门狗"，
     * 而 {@code text}/{@code thinking} 只有包含实质文字才算进展。
     *
     * <p>对照到我们这里：
     * <ul>
     *   <li>离散事实（模型返回、工具开始/结束、消息、状态迁移、插话生效、上下文压缩）→ 算；</li>
     *   <li>{@code model_delta} → **只有含非空白正文才算**（流式增量可能是空串或纯空白）；</li>
     *   <li>其余（进度、未知类型）→ 不算。它们是旁支，不能用来证明"主流程在动"。</li>
     * </ul>
     *
     * @param type 事件类型名
     * @param data 事件载荷（{@code model_delta} 需要看正文）
     */
    public static boolean isProgressSignal(String type, java.util.Map<String, Object> data) {
        if (type == null) return false;
        switch (type) {
            case "turn_started", "turn_state", "model_responded", "tool_started",
                 "tool_finished", "message", "steer_applied", "question_requested",
                 "question_answered", "question_withdrawn", "finished" -> {
                return true;
            }
            case "model_delta" -> {
                Object text = data == null ? null : data.get("text");
                return text != null && !String.valueOf(text).isBlank();
            }
            default -> {
                return false;
            }
        }
    }

    /**
     * 事件在流里的角色。客户端的状态机只需要这三类知识：
     * 什么开一个块、什么关一个块、什么只是中间的增量。
     */
    public enum Phase {
        /** 开一个块（必须被同 key 的 END 关闭）。 */
        START,
        /** 关一个块。 */
        END,
        /** 块内的增量（不单独成块）。 */
        DELTA,
        /** 离散信息点（不开不关）。 */
        INFO
    }

    private static final Map<String, SessionEventType> BY_TYPE =
        Stream.of(values()).collect(Collectors.toUnmodifiableMap(SessionEventType::type,
            Function.identity()));

    private final String type;
    private final EventGroup group;
    private final Phase phase;

    SessionEventType(String type, EventGroup group, Phase phase) {
        this.type = type;
        this.group = group;
        this.phase = phase;
    }

    /** 线上类型名（稳定字符串，改名字等于改协议）。 */
    public String type() {
        return type;
    }

    public EventGroup group() {
        return group;
    }

    public Phase phase() {
        return phase;
    }

    /** 按类型名查；未知类型返回 {@code null}（进度类型是开放集合）。 */
    public static SessionEventType parse(String type) {
        return type == null ? null : BY_TYPE.get(type);
    }

    /** 是否只供 Agent 内部持久化/恢复，不进入客户端 SSE。 */
    public boolean internal() {
        return this == TOOL_LEDGER;
    }

    public static boolean isInternal(String type) {
        var t = parse(type);
        return t != null && t.internal();
    }
}
