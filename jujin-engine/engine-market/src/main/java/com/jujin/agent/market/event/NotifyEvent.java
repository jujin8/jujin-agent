package com.jujin.agent.market.event;

import com.jujin.freeway.commons.json.JsonUtils;

import java.util.LinkedHashMap;

/**
 * 对外通知事件 —— 发到 EventBus，供 SSE / WebHook 推给前端和外部系统。
 *
 * <p><b>与 {@link com.jujin.agent.runtime.core.AgentEvent} 的区别</b>（两者曾同名，纯属撞名）：
 * <ul>
 *   <li>{@code runtime.AgentEvent}：**一轮循环内部**的可观察轨迹（第几轮、调了哪个工具、耗时），
 *       消费者是 trace / TUI / 会话事件流；</li>
 *   <li>本接口：**业务层面**的状态广播（采集开始/完成、诊断结果、预警），
 *       消费者是 SSE 与 WebHook，契约见 {@link #toSse()}。</li>
 * </ul>
 * 改名是为了让"撞名"不再逼调用方写全限定名 —— 之前 {@code ResearchManager} 里
 * 只能写 {@code com.jujin.agent.runtime.core.AgentEvent.ToolStarted}。
 */
public sealed interface NotifyEvent {

    /**
     * 事件所属账户；{@code null} = 全局事件（采集进度等）。
     *
     * <p>SSE 按账户投递（见 {@code SseBroadcaster}）；{@link #toSse()} **不输出**
     * 这个字段 —— 客户端不需要，也不能靠它做跨账户路由。
     */
    default String accountId() { return null; }

    record DataCollectStarted(int watchlistSize) implements NotifyEvent {}
    record DataCollectProgress(String code, int current, int total, String name) implements NotifyEvent {}
    record DataCollectDone(int collected, int stocks) implements NotifyEvent {}
    record DataCollectFailed(String error) implements NotifyEvent {}

    record DiagnosisStarted(String accountId, String code, String market) implements NotifyEvent {}
    record DiagnosisDone(String accountId, String code, String market, String decision,
                         int confidence, int position) implements NotifyEvent {}
    record DiagnosisFailed(String accountId, String code, String error) implements NotifyEvent {}
    record FreshnessAlert(String code, String latestDate) implements NotifyEvent {}
    record PriceAlert(String accountId, String code, String name, String direction,
                      java.math.BigDecimal targetPrice, String message) implements NotifyEvent {}

    /** 内容索引一致性审计告警（账户库索引 vs 对象正文）。 */
    record ContentIndexAlert(int accounts, int issues, String summary) implements NotifyEvent {}

    /** 事件盯盘只读复核完成（内部事件，不是行情推送）。 */
    record WatchReview(String accountId, String sessionId, String eventId,
                       String summary, String turnId, boolean ok) implements NotifyEvent {}

    /**
     * Serialize to a JSON string for SSE output.
     */
    default String toSse() {
        var m = new LinkedHashMap<String, Object>();
        switch (this) {
            case DataCollectStarted s -> {
                m.put("type", "collect:start");
                m.put("watchlist", s.watchlistSize());
            }
            case DataCollectProgress p -> {
                m.put("type", "collect:progress");
                m.put("code", p.code());
                m.put("current", p.current());
                m.put("total", p.total());
                m.put("name", p.name() != null ? p.name() : "");
            }
            case DataCollectDone d -> {
                m.put("type", "collect:done");
                m.put("collected", d.collected());
                m.put("stocks", d.stocks());
            }
            case DataCollectFailed f -> {
                m.put("type", "collect:failed");
                m.put("error", f.error());
            }
            case DiagnosisStarted s -> {
                m.put("type", "analysis:start");
                m.put("code", s.code());
                m.put("market", s.market());
            }
            case DiagnosisDone d -> {
                m.put("type", "analysis:done");
                m.put("code", d.code());
                m.put("market", d.market());
                m.put("decision", d.decision());
                m.put("confidence", d.confidence());
                m.put("position", d.position());
            }
            case DiagnosisFailed f -> {
                m.put("type", "analysis:failed");
                m.put("code", f.code());
                m.put("error", f.error());
            }
            case FreshnessAlert a -> {
                m.put("type", "freshness:alert");
                m.put("code", a.code());
                m.put("latestDate", a.latestDate());
            }
            case PriceAlert a -> {
                m.put("type", "price:alert");
                m.put("code", a.code());
                m.put("name", a.name());
                m.put("direction", a.direction());
                m.put("targetPrice", a.targetPrice().toString());
                m.put("message", a.message());
            }
            case ContentIndexAlert a -> {
                m.put("type", "content:index:alert");
                m.put("accounts", a.accounts());
                m.put("issues", a.issues());
                m.put("summary", a.summary());
            }
            case WatchReview w -> {
                m.put("type", "watch:review");
                // 与其他账户内事件一致：accountId 只用于服务端按账户投递，不输出给客户端。
                m.put("sessionId", w.sessionId());
                m.put("eventId", w.eventId());
                m.put("summary", w.summary());
                m.put("turnId", w.turnId());
                m.put("ok", w.ok());
            }
        }
        return JsonUtils.toJson(m);
    }
}
