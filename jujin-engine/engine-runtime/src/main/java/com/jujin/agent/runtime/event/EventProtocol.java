package com.jujin.agent.runtime.event;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import com.jujin.agent.runtime.core.AgentEvent;

/**
 * 事件协议 v1 —— agent 侧向 TUI / Web 推送的**唯一信封**。
 *
 * <p><b>为什么需要版本字段</b>：协议会被两个消费者（Phase 2 的 TUI、Phase 6 的 Web）
 * 同时使用，而它一定会在某个版本扩容（加事件类型、加字段）。没有版本号时，
 * 旧客户端遇到新事件要么崩、要么静默忽略 —— 两种都难查。所以 v1 从第一版就带 {@code v}。
 *
 * <p><b>为什么带 {@code seq}</b>：SSE 断线重连后要能判断"我漏了没有"。序号单调递增，
 * 客户端据此发现缺口（并可要求重放 —— 重放能力由 Session 事件流提供，不在本类）。
 *
 * <p><b>为什么不直接推 {@link AgentEvent} 对象</b>：那是内部类型，字段会随实现变。
 * 信封里放 {@code Map} 是刻意让线上格式**与内部类解耦** —— 重构内部类不该改协议。
 */
public final class EventProtocol {

    /** 当前协议版本。加字段不改版本；加/改语义才升。 */
    public static final int VERSION = 1;

    /**
     * 事件信封。
     *
     * @param v    协议版本
     * @param seq  单调递增序号（从 1 开始，每个 EnvelopeFactory 实例独立计数）
     * @param type 事件类型（见 {@link #typeOf}）
     * @param at   发生时刻（epoch millis）
     * @param data 载荷（字段随 type 而定）
     */
    public record Envelope(int v, long seq, String type, long at, Map<String, Object> data) {

        /** 转成可直接 JSON 序列化的 Map。 */
        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("v", v);
            m.put("seq", seq);
            m.put("type", type);
            m.put("at", at);
            m.put("data", data);
            return m;
        }
    }

    /**
     * 事件类型名（稳定字符串，改名字等于改协议）。
     *
     * <p>类型名不再写在这里：唯一来源是 {@link SessionEventType}（名字/分组/阶段一次绑定）。
     * 线上字符串一字未变，改的只是"这个名字定义在哪儿"。
     */
    public static String typeOf(AgentEvent e) {
        return switch (e) {
            case AgentEvent.TurnStarted t -> SessionEventType.TURN_STARTED.type();
            case AgentEvent.ModelResponded m -> SessionEventType.MODEL_RESPONDED.type();
            case AgentEvent.AnswerRetracted r -> SessionEventType.ANSWER_RETRACTED.type();
            case AgentEvent.ToolStarted s -> SessionEventType.TOOL_STARTED.type();
            case AgentEvent.ToolFinished f -> SessionEventType.TOOL_FINISHED.type();
            case AgentEvent.ToolLedgerEvent l -> SessionEventType.TOOL_LEDGER.type();
            case AgentEvent.SteerApplied s -> SessionEventType.STEER_APPLIED.type();
            case AgentEvent.ContextCompressed c -> SessionEventType.CONTEXT_COMPRESSED.type();
            case AgentEvent.Finished f -> SessionEventType.FINISHED.type();
        };
    }

    /** 事件类型名 → 分组（客户端按组 switch，未知类型归 PROGRESS）。 */
    public static EventGroup groupOf(String type) {
        return EventGroup.of(type);
    }

    /** 该类型名是否属于**不可过滤**的生命周期事件。 */
    public static boolean isRequired(String type) {
        return groupOf(type).required();
    }

    /**
     * 有状态的工厂 —— 每次会话建一个，负责分配 {@code seq}。
     *
     * <p>线程安全：{@code seq} 用 {@link AtomicLong}，因为工具在池里并行执行时也会发事件。
     */
    public static final class EnvelopeFactory {
        private final AtomicLong seq = new AtomicLong();
        private final java.util.function.LongSupplier clock;

        public EnvelopeFactory() {
            this(System::currentTimeMillis);
        }

        /** 可注入时钟（测试用；生产走系统时钟）。 */
        public EnvelopeFactory(java.util.function.LongSupplier clock) {
            this.clock = clock == null ? System::currentTimeMillis : clock;
        }

        /** 把内部事件包成协议信封。 */
        public Envelope wrap(AgentEvent e) {
            return new Envelope(VERSION, seq.incrementAndGet(), typeOf(e), clock.getAsLong(), dataOf(e));
        }

        /** 已发出的序号（观测/测试用）。 */
        public long lastSeq() {
            return seq.get();
        }

        /** 交给 {@link EventProtocol#dataOf}（记录器也要用，故提升到外层）。 */
        static Map<String, Object> dataOf(AgentEvent e) {
            return EventProtocol.dataOf(e);
        }
    }

    /** 事件载荷 —— 公共静态，记录器/推送共用同一份映射（避免两处漂移）。 */
    public static Map<String, Object> dataOf(AgentEvent e) {
            var d = new LinkedHashMap<String, Object>();
            switch (e) {
                case AgentEvent.TurnStarted t -> d.put("turn", t.turn());
                case AgentEvent.ModelResponded m -> {
                    d.put("turn", m.turn());
                    d.put("toolCalls", m.toolCallCount());
                    d.put("hasText", m.hasText());
                    if (m.citations() != null && !m.citations().isEmpty()) {
                        d.put("citations", com.jujin.agent.runtime.core.AgentCitationRegistry
                            .toMaps(m.citations()));
                    }
                }
                case AgentEvent.AnswerRetracted r -> {
                    d.put("turn", r.turn());
                    d.put("reason", r.reason());
                }
                case AgentEvent.ToolStarted s -> {
                    d.put("turn", s.turn());
                    d.put("toolCallId", s.toolCallId());
                    d.put("tool", s.toolName());
                }
                case AgentEvent.ToolFinished f -> {
                    d.put("turn", f.turn());
                    d.put("toolCallId", f.toolCallId());
                    d.put("tool", f.toolName());
                    d.put("ok", f.ok());
                    d.put("elapsedMs", f.elapsedMs());
                    d.put("status", f.status().name());
                    d.put("succeeded", f.succeeded());
                    d.put("failed", f.failed());
                    if (f.error() != null) d.put("error", f.error());
                }
                case AgentEvent.ToolLedgerEvent l -> {
                    d.put("turn", l.turn());
                    d.put("evidenceId", l.evidenceId());
                    d.put("toolCallId", l.toolCallId());
                    d.put("tool", l.toolName());
                    d.put("args", l.args() == null ? Map.of() : l.args());
                    d.put("status", l.status() == null ? "FAILED" : l.status().name());
                    d.put("freshness", l.freshness() == null
                        ? com.jujin.agent.runtime.core.ToolFreshness.UNKNOWN.name()
                        : l.freshness().name());
                    d.put("summary", l.summary());
                    d.put("text", l.text());
                }
                case AgentEvent.SteerApplied s -> {
                    d.put("turn", s.turn());
                    d.put("steerId", s.steerId());
                }
                case AgentEvent.ContextCompressed c -> {
                    d.put("turn", c.turn());
                    d.put("before", c.before());
                    d.put("after", c.after());
                    d.put("foldedTools", c.foldedTools());
                    d.put("foldedTurns", c.foldedTurns());
                    d.put("compressedTurns", c.compressedTurns());
                    d.put("stage", c.stage());
                }
                case AgentEvent.Finished f -> {
                    d.put("reason", f.reason().name());
                    d.put("turns", f.turns());
                    d.put("toolCalls", f.toolCalls());
                    d.put("toolFailures", f.toolFailures());
                }
            }
        return Map.copyOf(d);
    }

    private EventProtocol() {}
}
