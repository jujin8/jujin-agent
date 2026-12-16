package com.jujin.agent.session;

import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.event.EventProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Consumer;

/**
 * 把 agent 事件写进会话 —— 一个会话的"记录器"。
 *
 * <p><b>它解决三个具体问题</b>：
 * <ol>
 *   <li><b>seq 续接</b>：恢复一个已有会话时，序号必须从上次的最大值接着走。
 *       否则重连方按 seq 判断"我漏了没有"会永远判断错（新事件看起来是旧的）。
 *       ⚠️ <b>序号归会话所有</b>（{@link SessionStore#nextSeq}），不在本类里计数 ——
 *       同一会话可能同时存在多个 recorder（同步/异步/进度），各自计数会重号。</li>
 *   <li><b>turn 状态与事件同源</b>：状态不是另一个字段，而是事件流里的 `turn_state` 事件 ——
 *       所以"某轮在等用户"这件事天然能被回放</li>
 *   <li><b>心跳</b>：只在真有事件时打 —— 空闲会话不该显得"活着"</li>
 * </ol>
 *
 * <p><b>不做的事</b>：不判断业务语义（哪个工具会导致挂起）。挂起是**调用方的决定**，
 * 由 {@link #awaitUser()} 显式表达。让记录器去猜"这次响应是不是在问用户"必然猜错。
 */
public final class SessionRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(SessionRecorder.class);

    private final SessionStorePort store;
    private final String accountId;
    private final String sessionId;
    /** 本轮 turnId；为空表示这条时间线不属于某一轮（如启动/归档旁路）。 */
    private final String turnId;
    /** 写盘成功后旁路广播（推给 SSE）。默认 no-op。 */
    private final java.util.function.Consumer<EventProtocol.Envelope> onAppend;

    public SessionRecorder(SessionStorePort store, String accountId, String sessionId) {
        this(store, accountId, sessionId, null);
    }

    /**
     * @param onAppend 写盘后的旁路广播（可为 null）。**只在写成功后调用** ——
     *                 先推后写会出现"客户端看到了但文件里没有"，重连时就丢了。
     */
    public SessionRecorder(SessionStorePort store, String accountId, String sessionId,
                           java.util.function.Consumer<EventProtocol.Envelope> onAppend) {
        this(store, accountId, sessionId, onAppend, null);
    }

    /**
     * @param turnId 本轮标识；非空时该记录器写出的所有事件都会带上它
     *               （turn_state/model_delta/tool_ledger/message/…）
     */
    public SessionRecorder(SessionStorePort store, String accountId, String sessionId,
                           java.util.function.Consumer<EventProtocol.Envelope> onAppend,
                           String turnId) {
        this.store = store;
        this.accountId = accountId;
        this.sessionId = sessionId;
        this.onAppend = onAppend == null ? e -> { } : onAppend;
        this.turnId = turnId == null || turnId.isBlank() ? "" : turnId;
    }

    /** 当前记录器的轮次标识（未绑定为空串）。 */
    public String turnId() {
        return turnId;
    }

    /** 当前序号（观测/测试用）—— 读的是**会话级**分配器，不是本 recorder 的局部计数。 */
    public long currentSeq() {
        return store.currentSeq(accountId, sessionId);
    }

    /**
     * 事件接收器 —— 直接交给 `AgentLoop` 的 event sink。
     *
     * <p>异常一律吞掉：**记录失败不能让对话失败**。
     */
    public Consumer<AgentEvent> sink() {
        return event -> {
            try {
                store.appendNext(accountId, sessionId,
                    s -> new EventProtocol.Envelope(
                        EventProtocol.VERSION, s, EventProtocol.typeOf(event),
                        System.currentTimeMillis(), withTurnId(EventProtocol.dataOf(event))),
                    onAppend);
                store.heartbeat(accountId, sessionId);
            } catch (RuntimeException e) {
                LOG.warn("会话记录失败（不影响对话，但事件缺失）: {}", e.getMessage());
            }
        };
    }

    /** 一轮开始 —— 标记 RUNNING 并打心跳。 */
    public void beginTurn() {
        setState(SessionStore.TurnState.RUNNING);
    }

    /** 一轮正常结束 —— 回到 IDLE。 */
    public void endTurn() {
        setState(SessionStore.TurnState.IDLE);
    }

    /**
     * 挂起等用户答复 —— **这是 agent 与传统软件的分界点**。
     *
     * <p>典型场景：报告生成完了要问"要不要存档"。此时循环已经结束，但这件事**没做完**；
     * 用户下一轮说"存吧"时，必须能接上那个 reportId。
     */
    public void awaitUser() {
        setState(SessionStore.TurnState.AWAITING_USER);
    }

    /**
     * 挂起，并告诉客户端**要批准哪些工具**。
     *
     * <p>只有状态的话，界面只能显示"在等你"，用户不知道在等什么 ——
     * 而 HITL 的全部意义就是"这笔操作由人来点头"。工具名随事件下发，
     * 客户端才能把"允许 save_report（写操作）吗"直接摆到用户面前。
     *
     * @param tools 被审批闸拦成 ASK 的工具名（去重保序）
     */
    public void awaitUser(java.util.List<String> tools) {
        setState(SessionStore.TurnState.AWAITING_USER,
            java.util.Map.of("awaitingTools", tools == null ? java.util.List.of() : tools));
    }

    /**
     * 一轮**失败**收尾 —— 状态回 IDLE，并把原因写进事件流。
     *
     * <p>为什么不能只 endTurn()：那样前端看到的是"这轮正常结束了"，
     * 而模型失败/触顶这类失败就成了静默失败（用户以为跑过）。
     * 原因进 `turn_state` 事件的 `error` 字段，回放与实时推送都能看到。
     */
    public void fail(String reason) {
        setState(SessionStore.TurnState.IDLE,
            java.util.Map.of("error", reason == null ? "unknown" : reason));
    }

    /** 用户答复后恢复 —— 清掉挂起态。 */
    public void resume() {
        setState(SessionStore.TurnState.RUNNING);
    }

    /**
     * 打一次心跳（长任务期间由外层定时调用）。
     *
     * <p>为什么需要显式心跳：一次深挖诊断可能跑 2–5 分钟，期间**没有新事件**。
     * 若只靠"有事件才心跳"，{@code live} 会在第 60 秒变 false —— 前端会把正在跑的会话
     * 显示成"空闲"。心跳与事件是两件事。
     */
    public void heartbeat() {
        store.heartbeat(accountId, sessionId);
    }

    /**
     * 记一条**进度**事件（长任务的中间状态）。
     *
     * <p>与业务结果分开：进度只表示"到哪了"，客户端据此更新进度条，
     * 不会被误当成结论。写盘 + 广播，所以断线重连后能回放整段进度。
     *
     * @param type 事件类型（如 {@code diagnosis_node}）
     * @param data 载荷（只放值类型）
     */
    public void progress(String type, java.util.Map<String, Object> data) {
        try {
            store.appendNext(accountId, sessionId,
                s -> new EventProtocol.Envelope(EventProtocol.VERSION, s, type,
                    System.currentTimeMillis(), withTurnId(data)),
                onAppend);
            store.heartbeat(accountId, sessionId);
        } catch (RuntimeException e) {
            LOG.warn("进度事件写入失败（不影响任务，但事件缺失）: {}", e.getMessage());
        }
    }

    /**
     * 记一条对话消息（用户或助手）。
     *
     * <p>与 {@link #sink()} 里的 agent 事件同源同一计数器 —— 所以历史与事件流
     * **共享一条时间线**，不会出现"历史里有一句、事件流里没有"。
     */
    public void message(String role, String text) {
        message(role, text, java.util.List.of(), "", "", true);
    }

    /** 带引用的消息 —— assistant 的 [E#]/provider 来源随事件一起持久化，历史可回放。 */
    public void message(String role, String text,
                        java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations) {
        message(role, text, citations, "", "", true);
    }

    /**
     * 带状态的消息。
     *
     * @param stop  模型/循环停因（MODEL_DONE/MAX_TOKENS/REFUSAL/…）
     * @param kind  消息分类（ANSWER/INCOMPLETE/REFUSAL/ERROR/…）
     * @param usable 是否可作为下一轮上下文
     */
    public void message(String role, String text,
                        java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations,
                        String stop, String kind, boolean usable) {
        message(role, text, citations, stop, kind, usable, turnId);
    }

    /**
     * 带显式 turnId 的消息 —— 用于 TurnFactory 在轮次外拿到本轮 id（user/assistant
     * 在 TurnRunner 的 body 外写入时）。
     */
    public void message(String role, String text,
                        java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations,
                        String stop, String kind, boolean usable, String explicitTurnId) {
        try {
            appendMessage(role, text, citations, stop, kind, usable, explicitTurnId);
        } catch (RuntimeException e) {
            LOG.warn("消息写入失败（事件缺失）: {}", e.getMessage());
        }
    }

    /** 与 {@link #message} 相同但写盘失败会抛异常：调用方明确要求“落盘成功才算成功”时用。 */
    public void messageStrict(String role, String text,
                              java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations,
                              String stop, String kind, boolean usable, String explicitTurnId) {
        appendMessage(role, text, citations, stop, kind, usable, explicitTurnId);
    }

    private void appendMessage(String role, String text,
                               java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations,
                               String stop, String kind, boolean usable, String explicitTurnId) {
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("role", role == null ? "" : role);
        data.put("text", text == null ? "" : text);
        if (citations != null && !citations.isEmpty()) {
            data.put("citations",
                com.jujin.agent.runtime.core.AgentCitationRegistry.toMaps(citations));
        }
        if (stop != null && !stop.isBlank()) data.put("stop", stop);
        if (kind != null && !kind.isBlank()) data.put("kind", kind);
        if (!usable) data.put("usable", false);
        store.appendNext(accountId, sessionId,
            s -> new EventProtocol.Envelope(EventProtocol.VERSION, s, "message",
                System.currentTimeMillis(), withTurnId(data, explicitTurnId)),
            onAppend);
    }

    /** 没有 assistant 正文的失败/停止轮次：给历史过滤器一个明确的结束标记。 */
    public void assistantStatus(boolean usable, String stop, String kind) {
        assistantStatus(usable, stop, kind, turnId);
    }

    /** 显式 turnId 版本（轮次外的收尾）。 */
    public void assistantStatus(boolean usable, String stop, String kind, String explicitTurnId) {
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("role", "assistant");
        data.put("usable", usable);
        if (stop != null && !stop.isBlank()) data.put("stop", stop);
        if (kind != null && !kind.isBlank()) data.put("kind", kind);
        progressWithTurn("assistant_status", data, explicitTurnId);
    }

    /** 当前 turn 状态。 */
    public SessionStore.TurnState turnState() {
        return store.turnState(accountId, sessionId);
    }

    /** 完整事件流（回放/调试/审计）。 */
    public List<EventProtocol.Envelope> history() {
        return store.events(accountId, sessionId);
    }

    /** rewind 后的可见事件流；模型上下文、历史投影用这个。 */
    public List<EventProtocol.Envelope> visibleHistory() {
        return store.visibleEvents(accountId, sessionId);
    }

    /** 三态视图。 */
    public SessionStore.State state(long staleAfterMs) {
        return store.state(accountId, sessionId, staleAfterMs);
    }

    public String sessionId() {
        return sessionId;
    }

    /** 显式 turnId 的进度出口（收尾事件用）。 */
    private void progressWithTurn(String type, java.util.Map<String, Object> data,
                                  String explicitTurnId) {
        try {
            store.appendNext(accountId, sessionId,
                s -> new EventProtocol.Envelope(EventProtocol.VERSION, s, type,
                    System.currentTimeMillis(), withTurnId(data, explicitTurnId)),
                onAppend);
            store.heartbeat(accountId, sessionId);
        } catch (RuntimeException e) {
            LOG.warn("进度事件写入失败（不影响任务，但事件缺失）: {}", e.getMessage());
        }
    }

    /** 数据里补 turnId；记录器未绑定轮次时原样返回。 */
    private java.util.Map<String, Object> withTurnId(java.util.Map<String, Object> data) {
        return withTurnId(data, turnId);
    }

    private static java.util.Map<String, Object> withTurnId(java.util.Map<String, Object> data,
                                                            String id) {
        if (id == null || id.isBlank()) {
            return data == null ? java.util.Map.of() : data;
        }
        var out = new java.util.LinkedHashMap<String, Object>();
        if (data != null) out.putAll(data);
        out.put("turnId", id);
        return out;
    }

    private void setState(SessionStore.TurnState state) {
        setState(state, java.util.Map.of());
    }

    /** 带附加字段的状态事件（如挂起时的待批准工具清单）。 */
    private void setState(SessionStore.TurnState state, java.util.Map<String, Object> extra) {
        try {
            var data = new java.util.LinkedHashMap<String, Object>();
            data.put("state", state.name());
            if (extra != null) data.putAll(extra);
            store.appendNext(accountId, sessionId,
                s -> new EventProtocol.Envelope(
                    EventProtocol.VERSION, s, "turn_state", System.currentTimeMillis(),
                    withTurnId(data)),
                onAppend);
            if (state == SessionStore.TurnState.IDLE) {
                store.markDead(accountId, sessionId);      // 收尾即不活跃
            } else {
                store.heartbeat(accountId, sessionId);
            }
        } catch (RuntimeException e) {
            LOG.warn("turn 状态写入失败（状态可能不同步）: {}", e.getMessage());
        }
    }
}
