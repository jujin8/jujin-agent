package com.jujin.agent.session;

import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentCitationRegistry;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 会话存储 —— **事件流 + 三态**（`exists` / `visible` / `live`）。
 *
 * <p><b>三态为什么是三个字段而不是一个 status</b>：它们是三件独立的事 ——
 * 存储里读得到 / 列表里该看见 / 现在有活动实体占着。8 种组合全真实存在：
 * <pre>
 * exists ✓ visible ✗ live ✓   后台体检在跑，但用户不想在列表里看到它
 * exists ✗ visible — live ✓   记录已删，但运行还没停（必须先停再删）
 * exists ✓ visible ✓ live ✗   历史会话，能打开没在跑
 * </pre>
 * 压成一个枚举时，每加一个维度翻倍、状态迁移还会爆（"归档时正在跑"要单独一个值）。
 *
 * <p><b>存储格式就是协议格式</b>：一行一个 {@link EventProtocol.Envelope}。这样
 * "发给客户端的"和"存下来的"是同一形状 —— 不需要第二套序列化，回放与推送共用一套代码。
 *
 * <p><b>`live` 不落盘</b>：它是"现在有没有实体占着"，落盘只会说谎（进程崩溃后文件里还写着 live）。
 * 所以由内存注册表 + 心跳决定，重启后自然全为 false。
 */
public final class SessionStore implements SessionStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(SessionStore.class);

    /** 超过这个大小才考虑压缩（增量占绝大多数，阈值不必太小）。 */
    static final long COMPACT_THRESHOLD_BYTES = 2L * 1024 * 1024;

    /** turn 级状态 —— 与 session 级三态是**两层**，不合并。 */
    public enum TurnState {
        /** 等用户输入。 */
        IDLE,
        /** 循环在跑（模型/工具）。 */
        RUNNING,
        /** 主动挂起，等一个明确答复（如"要不要存档"）。 */
        AWAITING_USER,
        /**
         * 运行中断了 —— **不是写进去的状态，是读出来的派生状态**。
         *
         * <p>进程在轮次中途崩溃时，事件流里最后一条 {@code turn_state} 永远是 RUNNING。
         * 重启后 {@code live} 注册表是空的（它本来就不落盘），于是"库里说在跑、实际没人跑"，
         * 前端会一直转圈。这里在读的时候按"RUNNING + 无存活心跳 ⇒ 已中断"派生，
         * 不写盘、不改事件流：真相（没人跑）由 {@code live} 决定，写进文件反而会说谎。
         *
         * <p>前提是**单进程**持有会话（当前部署形态）。多实例各写同一库时这条不成立，
         * 那时得换成跨进程租约（心跳落库 + 过期回收）。
         */
        INTERRUPTED
    }

    /** 会话元信息。 */
    public record Meta(String sessionId, String title, Instant createdAt, Instant updatedAt,
                       boolean visible, TurnState turnState, int eventCount) {}

    private final SessionRepository repository;
    /**
     * 已写入的 seq 集合（按会话缓存），用于**精确去重**。
     *
     * <p>为什么不能"忽略 seq ≤ lastSeq"：并发下事件会**乱序到达**（线程 A 拿 100、B 拿 101，
     * B 先写），那条判断会把先拿号的 100 丢掉 —— 实测 180 条只剩 151 条。
     * 去重必须按"这个 seq 是否已写过"，而不是"比最大值小"。
     */
    private final Map<String, java.util.Set<Long>> seenSeq = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 每个会话的 **seq 分配器** —— seq 属于会话，不属于某个 recorder。
     *
     * <p>修复的缺陷：SessionRecorder 原先在构造时各自快照 lastEvent，于是同一会话存在多个
     * recorder 时（同步聊天自建一个、TurnRunner 再建一个、异步路径又用旧的那个）会各自从同一个
     * 起点计数 → **seq 重复**。而 SSE 的 `after=seq` 续传依赖 seq 单调，重复会让客户端永久漏事件。
     * 现在只有一个分配器，首次使用时从磁盘最大值续接。
     */
    private final Map<String, java.util.concurrent.atomic.AtomicLong> seqCounters =
        new java.util.concurrent.ConcurrentHashMap<>();
    /** 内存中的活跃会话：sessionId → 最后心跳时刻(epoch ms)。 */
    private final Map<SessionKey, Long> live = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * sessionId → 最后一次**实质进展**的时刻(epoch ms)。
     *
     * <p>与 {@link #live} 是两件事：心跳只证明"这一轮还在跑（线程没死）"，
     * 而一个卡在工具里的轮次照样有心跳。这里只由实质事件刷新（规则见
     * {@code SessionEventType.isProgressSignal}），用来发现"还活着但没进展"。
     */
    private final Map<SessionKey, Long> progress = new java.util.concurrent.ConcurrentHashMap<>();

    @Inject
    public SessionStore(SessionRepository repository) {
        this.repository = repository;
    }

    // ═══════════════════════════════════════════════════════
    // 三态
    // ═══════════════════════════════════════════════════════

    /** `exists` —— 存储里读得到（事件文件存在）。 */
    @Override
    public boolean exists(String accountId, String sessionId) {
        return repository.eventsExist(accountId, sessionId);
    }

    /** `visible` —— 列表里该看见（默认 true，归档后 false）。 */
    @Override
    public boolean visible(String accountId, String sessionId) {
        // 可见性只存 meta；这里不能再读整条事件流（state/sessions 会逐会话调用）。
        var stored = repository.loadMeta(accountId, sessionId);
        return stored == null || stored.visible();
    }

    /**
     * `live` —— 现在有活动实体占着。
     *
     * @param staleAfterMs 心跳超过这个时长即视为不活跃（进程崩溃后自动转 false）
     */
    @Override
    public boolean live(String accountId, String sessionId, long staleAfterMs) {
        var key = SessionKey.of(accountId, sessionId);
        Long beat = live.get(key);
        if (beat == null) return false;
        if (System.currentTimeMillis() - beat > staleAfterMs) {
            live.remove(key, beat);   // 条件删除：不能误删并发的新心跳
            return false;
        }
        return true;
    }

    /** 心跳过期阈值：3 个心跳周期（{@code TurnRunner} 每 15s 一跳）留够抖动余量。 */
    public static final long LIVE_STALE_MS = 45_000;

    /** 打一次心跳（循环在跑时周期性调用）。 */
    @Override
    public void heartbeat(String accountId, String sessionId) {
        live.put(SessionKey.of(accountId, sessionId), System.currentTimeMillis());
    }

    /** 主动结束活跃标记（正常收尾）。 */
    /**
     * 会话从什么时候开始**在等用户答复**（epoch ms；不在等待返回 -1）。
     *
     * <p>取最后一条 {@code turn_state}：是 AWAITING_USER 就返回它的时间戳，
     * 否则返回 -1（说明那一轮已经被后来的状态取代）。这样"等了多久"不需要额外记字段，
     * 事件流本身就是唯一事实。
     */
    @Override
    public long awaitingSinceMs(String accountId, String sessionId) {
        var summary = repository.summary(accountId, sessionId);
        if (!summary.hasRewind()) {
            return summary.turnState() == TurnState.AWAITING_USER
                ? summary.lastTurnStateAt() : -1;
        }
        // 只有 rewind 会话需要可见投影；正常会话走摘要，避免列表页全量解析。
        var all = visibleEvents(accountId, sessionId);
        for (int i = all.size() - 1; i >= 0; i--) {
            var e = all.get(i);
            if (!com.jujin.agent.runtime.event.SessionEventType.TURN_STATE.type().equals(e.type())) continue;
            Object st = e.data() == null ? null : e.data().get("state");
            return "AWAITING_USER".equalsIgnoreCase(String.valueOf(st)) ? e.at() : -1;
        }
        return -1;
    }

    /** 最后一次实质进展距今多少毫秒（从未有过进展返回 -1）。 */
    @Override
    public long idleMs(String accountId, String sessionId, long now) {
        var key = SessionKey.of(accountId, sessionId);
        Long at = progress.get(key);
        return at == null ? -1 : Math.max(0, now - at);
    }

    /** 这一轮是否"还活着但长时间没有进展"（卡住的候选）。 */
    public boolean stalled(String accountId, String sessionId, long thresholdMs, long now) {
        long idle = idleMs(accountId, sessionId, now);
        return idle >= 0 && idle >= thresholdMs && live(accountId, sessionId, LIVE_STALE_MS);
    }

    /** 记一次进展（事件写入路径统一调用）。 */
    void touchProgress(String accountId, String sessionId) {
        progress.put(SessionKey.of(accountId, sessionId), System.currentTimeMillis());
    }

    @Override
    public void markDead(String accountId, String sessionId) {
        live.remove(SessionKey.of(accountId, sessionId));
    }

    /** 当前活跃会话 id（观测/测试用）；只返回该账户的会话。 */
    public List<String> liveSessionIds(String accountId) {
        return live.keySet().stream()
            .filter(k -> k.accountId().equals(accountId))
            .map(SessionKey::sessionId)
            .toList();
    }

    /**
     * 这条会话事件流**自不自洽**（不变量检查，见 {@code SessionEventNormalizer}）。
     *
     * <p>只读诊断：不修流、不改状态。用于排查"客户端卡在某个状态"这类问题 ——
     * 没有它只能靠肉眼翻 jsonl。
     */
    public java.util.List<com.jujin.agent.runtime.event.SessionEventNormalizer.Violation>
            violations(String accountId, String sessionId) {
        return com.jujin.agent.runtime.event.SessionEventNormalizer.scan(events(accountId, sessionId));
    }

    /** 三态合并视图。 */
    public record State(boolean exists, boolean visible, boolean live) {}

    @Override
    public State state(String accountId, String sessionId, long staleAfterMs) {
        return new State(exists(accountId, sessionId), visible(accountId, sessionId),
            live(accountId, sessionId, staleAfterMs));
    }

    // ═══════════════════════════════════════════════════════
    // 事件流
    // ═══════════════════════════════════════════════════════

    /**
     * 追加一个事件。
     *
     * <p>**按 seq 幂等**：同一 seq 重复追加会被忽略 —— 重放/重试时不会把事件写两遍
     * （这是"回放式挂起-恢复"能成立的前提）。
     */
    @Override
    public synchronized boolean append(String accountId, String sessionId,
                                       EventProtocol.Envelope envelope) {
        String key = accountId + "|" + sessionId;
        var seen = seenSeq.computeIfAbsent(key,
            k -> java.util.concurrent.ConcurrentHashMap.newKeySet());
        // 首次接触该会话：把已有 seq 装进集合（之后只在内存判断）
        if (seen.isEmpty() && repository.eventsExist(accountId, sessionId)) {
            for (var e : events(accountId, sessionId)) seen.add(e.seq());
        }
        if (!seen.add(envelope.seq())) {
            LOG.debug("忽略重复事件 session={} seq={}", sessionId, envelope.seq());
            return false;
        }
        boolean persisted;
        try {
            persisted = repository.appendEvent(accountId, sessionId, envelope);
        } catch (RuntimeException e) {
            seen.remove(envelope.seq());
            throw e;
        }
        if (!persisted) {
            // 写失败不能留在 seen 里：否则进程内后续同号会被当成“已写”，
            // 而磁盘上根本没有；也不能推进进度/元数据或广播。
            seen.remove(envelope.seq());
            LOG.warn("事件未落盘，已撤销去重标记 session={} seq={} type={}",
                sessionId, envelope.seq(), envelope.type());
            return false;
        }
        // **唯一的进展刷新点**：所有事件都经过这里，规则集中在事件类型上，
        // 不散落在各个写入方 —— 散落就一定会漏，漏了就会误报"卡住"
        if (com.jujin.agent.runtime.event.SessionEventType
                .isProgressSignal(envelope.type(), envelope.data())) {
            touchProgress(accountId, sessionId);
        }
        touchMeta(accountId, sessionId);
        return true;
    }

    /** 读整条事件流（按 seq 升序；坏行跳过）。 */
    @Override
    public List<EventProtocol.Envelope> events(String accountId, String sessionId) {
        return repository.loadEvents(accountId, sessionId);
    }

    /**
     * 事件流的**保留策略**：只删可再生的东西。
     *
     * <h2>为什么需要</h2>
     * 流式增量（{@code model_delta}）是逐 token 写的 —— 一轮对话几百条，而它们的全部内容
     * 已经被同一轮结束时的那条 {@code message} 覆盖。文件只增不减，长会话会到几十 MB，
     * 而每次读事件流（历史、状态、体检）都是整文件加载。
     *
     * <h2>只删 {@code model_delta}</h2>
     * 别的都不动：{@code message} / {@code turn_state} / {@code tool_*} 是事实，
     * 进度类事件（如 {@code diagnosis_node}）是当时的诊断轨迹、不可再生。
     * 因此**语义事件永远不会丢** —— 客户端手里旧的 {@code after} 仍然接得上，
     * 不需要那种"我漏了多少"的缺口协议。
     *
     * <p>若删完仍在阈值以上（说明是语义事件本身多），只记一条 WARN，不做破坏性截断：
     * 那种情况该由人决定（归档 / 分库），而不是由清理逻辑替用户丢历史。
     *
     * @return 是否真的重写了文件
     */
    @Override
    public synchronized boolean compactIfNeeded(String accountId, String sessionId) {
        if (!repository.eventsExist(accountId, sessionId)) return false;
        long size = repository.eventsSize(accountId, sessionId);
        if (size < COMPACT_THRESHOLD_BYTES) return false;

        var all = events(accountId, sessionId);
        var kept = all.stream().filter(e -> e.type() == null
            || !com.jujin.agent.runtime.event.SessionEventType.MODEL_DELTA.type().equals(e.type()))
            .toList();
        long dropped = all.size() - kept.size();
        if (dropped == 0) {
            LOG.warn("会话 {} 事件文件 {}MB 且无可清理的增量（语义事件本身就多）—— 需要考虑归档",
                sessionId, size / 1024 / 1024);
            return false;
        }
        if (!repository.replaceEvents(accountId, sessionId, kept)) return false;
        // 去重集合按新的内容重建（否则被删掉的 seq 会让下次同号写入被误判成重复）
        seenSeq.remove(accountId + "|" + sessionId);
        LOG.info("会话 {} 事件流压缩：{} → {} 条（丢弃 {} 条增量，{}MB → {}MB）",
            sessionId, all.size(), kept.size(), dropped,
            size / 1024 / 1024, repository.eventsSize(accountId, sessionId) / 1024 / 1024);
        return true;
    }

    /**
     * 只返回某个 seq 之后的**可见**事件（断线重连/SSE 回放用）。
     *
     * <p>必须经过 rewind 投影：否则 `/rewind` 之后的连接会把被截断的消息重新推给客户端，
     * 而历史 API/模型上下文已经看不到它们，形成两套真相。
     */
    @Override
    public List<EventProtocol.Envelope> eventsAfter(String accountId, String sessionId, long seq) {
        return visibleEvents(accountId, sessionId).stream()
            .filter(e -> e.seq() > seq).toList();
    }

    // ═══════════════════════════════════════════════════════
    // turn 级状态
    // ═══════════════════════════════════════════════════════

    /** 写 turn 状态（作为事件落盘，所以重启后仍是"等待用户"）。 */
    public void setTurnState(String accountId, String sessionId, TurnState state, long seq, long at) {
        append(accountId, sessionId, new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, "turn_state", at, Map.of("state", state.name())));
    }

    /** 当前 turn 状态（取最后一条 turn_state；没有则 IDLE；RUNNING 但无心跳 ⇒ INTERRUPTED）。 */
    @Override
    public TurnState turnState(String accountId, String sessionId) {
        return turnState(accountId, sessionId, LIVE_STALE_MS);
    }

    /** 同上，可指定心跳过期阈值（测试用小时值）。 */
    public TurnState turnState(String accountId, String sessionId, long staleAfterMs) {
        var summary = repository.summary(accountId, sessionId);
        TurnState stored = summary.hasRewind()
            ? storedTurnState(accountId, sessionId) : summary.turnState();
        // RUNNING 是唯一需要校正的状态：IDLE/AWAITING_USER 本来就没有活动实体占着。
        if (stored == TurnState.RUNNING && !live(accountId, sessionId, staleAfterMs)) {
            return TurnState.INTERRUPTED;
        }
        return stored;
    }

    /** 事件流里最后一条 turn_state（不做存活校正）。 */
    public TurnState storedTurnState(String accountId, String sessionId) {
        var summary = repository.summary(accountId, sessionId);
        if (!summary.hasRewind()) return summary.turnState();
        TurnState state = TurnState.IDLE;
        for (var e : visibleEvents(accountId, sessionId)) {
            if (!"turn_state".equals(e.type())) continue;
            Object v = e.data().get("state");
            if (v != null) {
                try {
                    state = TurnState.valueOf(String.valueOf(v).toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ignored) {
                    // 不认识的状态值忽略（协议扩容容错）
                }
            }
        }
        return state;
    }

    // ═══════════════════════════════════════════════════════
    // 消息（对话正文）
    // ═══════════════════════════════════════════════════════

    /**
     * 一条对话消息。
     *
     * <p><b>为什么正文也进事件流</b>：事件流此前只记录"发生了什么"（turn/tool/进度），
     * 不记录"说了什么"。于是对话历史必须另存一份（旧的 `ChatMemory`），
     * 两套存储意味着两套时间线 —— 一旦不一致，「历史里有的、事件流里没有」就无从判断。
     * 把 `message` 作为事件类型后，**历史就是事件流的一个投影**，不再有第二个真相。
     *
     * @param role user / assistant
     */
    public record Message(String role, String text, long at,
                          List<AgentCitation> citations,
                          String stop, String kind, boolean usable, String turnId) {
        public Message {
            citations = citations == null ? List.of() : List.copyOf(citations);
            stop = stop == null ? "" : stop;
            kind = kind == null ? "" : kind;
            turnId = turnId == null ? "" : turnId;
        }

        public Message(String role, String text, long at, List<AgentCitation> citations) {
            this(role, text, at, citations, "", "", true, "");
        }

        public Message(String role, String text, long at) {
            this(role, text, at, List.of(), "", "", true, "");
        }
    }

    /** 记一条消息（写盘 + 广播由 {@code SessionRecorder} 负责；这里只写盘）。 */
    public void appendMessage(String accountId, String sessionId, String role, String text,
                              long seq, long at) {
        appendMessage(accountId, sessionId, role, text, List.of(), seq, at);
    }

    /** 带引用的消息（assistant 的 [E#]/provider 来源随消息一起回放）。 */
    public void appendMessage(String accountId, String sessionId, String role, String text,
                              List<AgentCitation> citations, long seq, long at) {
        var data = new LinkedHashMap<String, Object>();
        data.put("role", role);
        data.put("text", text == null ? "" : text);
        if (citations != null && !citations.isEmpty()) {
            data.put("citations", AgentCitationRegistry.toMaps(citations));
        }
        append(accountId, sessionId, new EventProtocol.Envelope(
            EventProtocol.VERSION, seq, "message", at, data));
    }

    /** 读该会话的全部消息（按 seq 升序）。 */
    @Override
    public List<Message> messages(String accountId, String sessionId) {
        var out = new ArrayList<Message>();
        for (var e : visibleEvents(accountId, sessionId)) {
            if (!"message".equals(e.type())) continue;
            Object role = e.data().get("role");
            Object text = e.data().get("text");
            Object usable = e.data().get("usable");
            boolean ok = !(usable instanceof Boolean b && !b)
                && !"false".equalsIgnoreCase(String.valueOf(usable));
            out.add(new Message(role == null ? "" : String.valueOf(role),
                text == null ? "" : String.valueOf(text), e.at(),
                AgentCitationRegistry.fromMaps(e.data().get("citations")),
                String.valueOf(e.data().getOrDefault("stop", "")),
                String.valueOf(e.data().getOrDefault("kind", "")), ok,
                String.valueOf(e.data().getOrDefault("turnId", ""))));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════
    // 列表与元数据
    // ═══════════════════════════════════════════════════════

    /** 某账户的会话列表（只列 exists 的；按 updatedAt 倒序）。 */
    @Override
    public List<Meta> sessions(String accountId) {
        var out = new ArrayList<Meta>();
        for (String id : repository.sessionIds(accountId)) {
            var meta = readMeta(accountId, id);
            if (meta != null) out.add(meta);
        }
        out.sort((a, b) -> b.updatedAt().compareTo(a.updatedAt()));
        return out;
    }

    /** 归档 = 置 visible=false（**不删除** —— 删了就没法恢复，而归档要能恢复）。 */
    @Override
    public void setVisible(String accountId, String sessionId, boolean visible) {
        repository.saveMeta(accountId, sessionId,
            new SessionRepository.StoredMeta(visible, Instant.now()));
    }

    /**
     * 永久删除会话目录（事件、meta、队列一起删）。
     *
     * <p>这是不可恢复操作，写入口/API 必须先完成“已归档、无运行、无排队”的检查。
     * 删除失败返回 false，不假装成功。
     */
    @Override
    public synchronized boolean purge(String accountId, String sessionId) {
        if (accountId == null || sessionId == null) return false;
        if (!repository.deleteSession(accountId, sessionId)) return false;
        String key = accountId + "|" + sessionId;
        seenSeq.remove(key);
        seqCounters.remove(accountId + "/" + sessionId);
        broadcastLocks.remove(accountId + "/" + sessionId);
        live.remove(SessionKey.of(accountId, sessionId));
        progress.remove(SessionKey.of(accountId, sessionId));
        return true;
    }

    /** 读元信息（不存在返回 null）。 */
    public Meta readMeta(String accountId, String sessionId) {
        var stored = repository.loadMeta(accountId, sessionId);
        var summary = repository.summary(accountId, sessionId);
        if (stored == null && summary.eventCount() == 0
            && !repository.eventsExist(accountId, sessionId)) {
            return null;
        }
        boolean visible = stored == null || stored.visible();
        Instant updated = stored == null ? Instant.EPOCH : stored.updatedAt();
        if (summary.updatedAt().isAfter(updated)) updated = summary.updatedAt();

        TurnState state = summary.hasRewind()
            ? storedTurnState(accountId, sessionId) : summary.turnState();
        if (state == TurnState.RUNNING
            && !live(accountId, sessionId, LIVE_STALE_MS)) {
            state = TurnState.INTERRUPTED;
        }
        return new Meta(sessionId, null, updated, updated, visible, state,
            summary.eventCount());
    }

    /** 最近一次事件（恢复用）。 */
    /** 取该会话的下一个 seq（线程安全；首次使用时从磁盘最大值续接）。 */
    @Override
    public long nextSeq(String accountId, String sessionId) {
        return seqCounter(accountId, sessionId).incrementAndGet();
    }

    /** 该会话当前已分配到的 seq（观测/测试用）。 */
    @Override
    public long currentSeq(String accountId, String sessionId) {
        return seqCounter(accountId, sessionId).get();
    }

    /**
     * 本地实现把 **seq 分配 + 落盘 + 广播** 串成原子段。
     *
     * <p>否则两个线程可能先拿号后落盘（A=100、B=101、B 先写），
     * SSE 直播顺序和断线游标都会错位。append 自身也是 synchronized，可重入。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> broadcastLocks =
        new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public EventProtocol.Envelope appendNext(String accountId, String sessionId,
            java.util.function.Function<Long, EventProtocol.Envelope> build,
            java.util.function.Consumer<EventProtocol.Envelope> broadcast) {
        Object sessionLock = broadcastLocks.computeIfAbsent(accountId + "/" + sessionId,
            k -> new Object());
        // 同一会话仍按 seq 顺序广播；但慢 SSE 客户端只阻塞本会话，不占全局 SessionStore 监视器。
        synchronized (sessionLock) {
            EventProtocol.Envelope envelope;
            synchronized (this) {
                envelope = build.apply(nextSeq(accountId, sessionId));
                if (!append(accountId, sessionId, envelope)) {
                    // 记录器会捕获并降级；这里必须让“没写成功”显式可见，不能假装广播了。
                    throw new IllegalStateException("会话事件落盘失败：session=" + sessionId
                        + " seq=" + envelope.seq() + " type=" + envelope.type());
                }
            }
            if (broadcast != null) broadcast.accept(envelope);
            return envelope;
        }
    }

    private java.util.concurrent.atomic.AtomicLong seqCounter(String accountId, String sessionId) {
        return seqCounters.computeIfAbsent(accountId + "/" + sessionId,
            k -> new java.util.concurrent.atomic.AtomicLong(
                lastEvent(accountId, sessionId).map(EventProtocol.Envelope::seq).orElse(0L)));
    }

    public Optional<EventProtocol.Envelope> lastEvent(String accountId, String sessionId) {
        var all = events(accountId, sessionId);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    // ── 排队输入（重启恢复） ────────────────────────────────

    /**
     * 一条排队中的用户输入。
     *
     * <p>为什么只存这三样：恢复后要重放的就只有"说了什么"和"当时是否允许审批"，
     * 其余（队列位置、时间）都从顺序推得出来。{@code at} 只用于排查（"重启时积压了多久"）。
     */
    public record QueuedItem(String message, boolean hitl, long at, boolean messageWritten) {
        /** 普通排队消息：轮到时才写 user 事件。 */
        public QueuedItem(String message, boolean hitl, long at) {
            this(message, hitl, at, false);
        }
    }

    /** 某会话的队列快照 —— 条目按**先进先出**顺序，{@code paused} 一起存。 */
    public record SavedQueue(List<QueuedItem> items, boolean paused) {
        public static final SavedQueue EMPTY = new SavedQueue(List.of(), false);

        public SavedQueue {
            items = items == null ? List.of() : List.copyOf(items);
        }

        /** 什么都没有 ⇒ 不该留文件。 */
        public boolean empty() {
            return items.isEmpty() && !paused;
        }
    }

    /** 启动恢复用：磁盘上还有排队输入的会话。 */
    public record PendingQueue(String accountId, String sessionId, SavedQueue queue) { }

    /**
     * 落盘该会话的队列（整体替换）。
     *
     * <p>为什么整体替换而不是追加：队列最多 8 条，一条条写只会多出一堆
     * "写到一半进程挂了、文件和内存不一致"的中间态。整体替换天然是幂等的。
     *
     * <p>为什么空就删文件：留着 {@code {"items":[],"paused":false}} 会让启动扫描
     * 每次都要读一遍所有历史会话 —— 而它们全都不是待恢复的。
     */
    @Override
    public synchronized void saveQueue(String accountId, String sessionId, SavedQueue q) {
        repository.saveQueue(accountId, sessionId, q);
    }

    /** 读该会话落盘的队列（没有就是 {@link SavedQueue#EMPTY}）。 */
    @Override
    public SavedQueue loadQueue(String accountId, String sessionId) {
        return repository.loadQueue(accountId, sessionId);
    }

    /**
     * 扫一遍磁盘上**还有排队输入**的会话（启动恢复用）。
     *
     * <p>按目录扫而不是按账户配置枚举：排队输入属于"用户已经说出口的话"，
     * 不能因为某个账户在当前配置里不存在就悄悄丢掉。
     */
    @Override
    public List<PendingQueue> pendingQueues() {
        List<PendingQueue> out = new java.util.ArrayList<>();
        for (SessionKey key : repository.sessionsWithQueues()) {
            var q = loadQueue(key.accountId(), key.sessionId());
            if (!q.empty()) out.add(new PendingQueue(key.accountId(), key.sessionId(), q));
        }
        return out;
    }

    private void touchMeta(String accountId, String sessionId) {
        // 只有 visible 需要落盘；updatedAt 由事件自身时间推导，不额外写
        if (repository.loadMeta(accountId, sessionId) == null) {
            repository.saveMeta(accountId, sessionId,
                new SessionRepository.StoredMeta(true, Instant.now()));
        }
    }
}
