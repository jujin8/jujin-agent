package com.jujin.agent.runtime;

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

    /** 一条完整对话消息（用户或助手）。 */
    MESSAGE("message", EventGroup.TEXT, Phase.INFO),

    /** 模型正文增量（token 级流式）。 */
    MODEL_DELTA("model_delta", EventGroup.TEXT, Phase.DELTA),

    /** 用户补充已注入本轮上下文（循环在下一次模型调用前发出）。 */
    STEER_APPLIED("steer_applied", EventGroup.STEP, Phase.INFO),

    /** 本轮结束/被停止，未消费的补充转入排队。 */
    STEER_QUEUED("steer_queued", EventGroup.STEP, Phase.INFO),

    /** 补充没送达（转排队也失败）。必须显式告知，不许静默。 */
    STEER_DROPPED("steer_dropped", EventGroup.STEP, Phase.INFO),

    /** 本轮上下文被压缩（只改送模型的视图，不改事件流）。 */
    CONTEXT_COMPRESSED("context_compressed", EventGroup.STEP, Phase.INFO),

    /** 跨轮摘要更新（{@code coversUpTo} 之前的消息由 {@code text} 代表）。 */
    CONTEXT_DIGEST("context_digest", EventGroup.STEP, Phase.INFO);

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
}
