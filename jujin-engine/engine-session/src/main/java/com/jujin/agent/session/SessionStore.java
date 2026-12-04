package com.jujin.agent.session;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentCitationRegistry;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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

    /** 事件流文件名。 */
    private static final String EVENTS_FILE = "events.jsonl";
    /** 元数据文件名（可见性等）。 */
    private static final String META_FILE = "meta.json";
    /** 排队输入文件名（重启恢复用）。 */
    private static final String QUEUE_FILE = "queue.json";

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

    private final Path baseDir;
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
    public SessionStore(@Inject("homeDir") Path baseDir) {
        this.baseDir = baseDir;
    }

    // ═══════════════════════════════════════════════════════
    // 三态
    // ═══════════════════════════════════════════════════════

    /** `exists` —— 存储里读得到（事件文件存在）。 */
    @Override
    public boolean exists(String accountId, String sessionId) {
        return Files.isRegularFile(eventsFile(accountId, sessionId));
    }

    /** `visible` —— 列表里该看见（默认 true，归档后 false）。 */
    @Override
    public boolean visible(String accountId, String sessionId) {
        var meta = readMeta(accountId, sessionId);
        return meta == null || meta.visible();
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
            live.remove(key);   // 惰性清理：不靠后台任务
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
    public synchronized void append(String accountId, String sessionId,
                                    EventProtocol.Envelope envelope) {
        String key = accountId + "|" + sessionId;
        var seen = seenSeq.computeIfAbsent(key,
            k -> java.util.concurrent.ConcurrentHashMap.newKeySet());
        try {
            Path dir = sessionDir(accountId, sessionId);
            Files.createDirectories(dir);
            Path file = dir.resolve(EVENTS_FILE);

            // 首次接触该会话：把已有 seq 装进集合（之后只在内存判断）
            if (seen.isEmpty() && Files.isRegularFile(file)) {
                for (var e : events(accountId, sessionId)) seen.add(e.seq());
            }
            if (!seen.add(envelope.seq())) {
                LOG.debug("忽略重复事件 session={} seq={}", sessionId, envelope.seq());
                return;
            }
            String line = JsonUtils.toJson(envelope.toMap()) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            // **唯一的进展刷新点**：所有事件都经过这里，规则集中在事件类型上，
            // 不散落在各个写入方 —— 散落就一定会漏，漏了就会误报"卡住"
            if (com.jujin.agent.runtime.event.SessionEventType
                    .isProgressSignal(envelope.type(), envelope.data())) {
                touchProgress(accountId, sessionId);
            }
            touchMeta(accountId, sessionId, envelope);
        } catch (IOException e) {
            LOG.warn("会话事件写入失败 session={}: {}", sessionId, e.getMessage());
        }
    }

    /** 读整条事件流（按 seq 升序；坏行跳过）。 */
    @Override
    public List<EventProtocol.Envelope> events(String accountId, String sessionId) {
        Path file = eventsFile(accountId, sessionId);
        if (!Files.isRegularFile(file)) return List.of();
        var out = new ArrayList<EventProtocol.Envelope>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    out.add(parse(line));
                } catch (RuntimeException ignored) {
                    // 单行坏了跳过 —— 事件流是派生视图，不值得为一行崩掉整个会话
                }
            }
        } catch (IOException e) {
            LOG.warn("会话事件读取失败 session={}: {}", sessionId, e.getMessage());
            return List.of();
        }
        out.sort((a, b) -> Long.compare(a.seq(), b.seq()));
        return out;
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
        Path file = eventsFile(accountId, sessionId);
        try {
            if (!Files.isRegularFile(file)) return false;
            long size = Files.size(file);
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
            var sb = new StringBuilder();
            for (var e : kept) sb.append(com.jujin.freeway.commons.json.JsonUtils
                .toJson(e.toMap())).append('\n');
            Path tmp = file.resolveSibling(EVENTS_FILE + ".compact");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
            // 去重集合按新的内容重建（否则被删掉的 seq 会让下次同号写入被误判成重复）
            seenSeq.remove(accountId + "|" + sessionId);
            LOG.info("会话 {} 事件流压缩：{} → {} 条（丢弃 {} 条增量，{}MB → {}MB）",
                sessionId, all.size(), kept.size(), dropped,
                size / 1024 / 1024, Files.size(file) / 1024 / 1024);
            return true;
        } catch (IOException e) {
            LOG.warn("会话 {} 事件流压缩失败: {}", sessionId, e.getMessage());
            return false;
        }
    }

    /** 只返回某个 seq 之后的事件（断线重连用）。 */
    @Override
    public List<EventProtocol.Envelope> eventsAfter(String accountId, String sessionId, long seq) {
        return events(accountId, sessionId).stream().filter(e -> e.seq() > seq).toList();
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
        TurnState stored = storedTurnState(accountId, sessionId);
        // RUNNING 是唯一需要校正的状态：IDLE/AWAITING_USER 本来就没有活动实体占着。
        if (stored == TurnState.RUNNING && !live(accountId, sessionId, staleAfterMs)) {
            return TurnState.INTERRUPTED;
        }
        return stored;
    }

    /** 事件流里最后一条 turn_state（不做存活校正）。 */
    public TurnState storedTurnState(String accountId, String sessionId) {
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
        Path dir = baseDir.resolve(StoragePaths.accountPath(accountId, "sessions"));
        if (!Files.isDirectory(dir)) return List.of();
        var out = new ArrayList<Meta>();
        try (var s = Files.list(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isDirectory(p)) continue;
                String id = p.getFileName().toString();
                var meta = readMeta(accountId, id);
                if (meta != null) out.add(meta);
            }
        } catch (IOException e) {
            return List.of();
        }
        out.sort((a, b) -> b.updatedAt().compareTo(a.updatedAt()));
        return out;
    }

    /** 归档 = 置 visible=false（**不删除** —— 删了就没法恢复，而归档要能恢复）。 */
    @Override
    public void setVisible(String accountId, String sessionId, boolean visible) {
        try {
            Path dir = sessionDir(accountId, sessionId);
            Files.createDirectories(dir);
            var m = new LinkedHashMap<String, Object>();
            m.put("visible", visible);
            m.put("updatedAt", Instant.now().toString());
            Files.writeString(dir.resolve(META_FILE), JsonUtils.toJson(m), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("会话可见性写入失败 session={}: {}", sessionId, e.getMessage());
        }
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
        Path dir = sessionDir(accountId, sessionId);
        if (!Files.isDirectory(dir)) return false;
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            LOG.warn("会话永久删除失败 session={}: {}", sessionId, e.getMessage());
            return false;
        }
        String key = accountId + "|" + sessionId;
        seenSeq.remove(key);
        seqCounters.remove(accountId + "/" + sessionId);
        live.remove(SessionKey.of(accountId, sessionId));
        progress.remove(SessionKey.of(accountId, sessionId));
        return true;
    }

    /** 读元信息（不存在返回 null）。 */
    public Meta readMeta(String accountId, String sessionId) {
        Path dir = sessionDir(accountId, sessionId);
        if (!Files.isDirectory(dir)) return null;
        boolean visible = true;
        Instant updated = Instant.EPOCH;
        var f = dir.resolve(META_FILE);
        if (Files.isRegularFile(f)) {
            try {
                var o = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
                if (o != null) {
                    visible = !Boolean.FALSE.equals(o.getBoolean("visible"));
                    String u = o.getString("updatedAt");
                    if (u != null && !u.isBlank()) updated = Instant.parse(u);
                }
            } catch (Exception ignored) {
                // 元数据坏了用默认值（可见 + 早时间），不阻塞会话本身
            }
        }
        var events = events(accountId, sessionId);
        if (!events.isEmpty()) {
            var last = events.get(events.size() - 1);
            if (last.at() > updated.toEpochMilli()) updated = Instant.ofEpochMilli(last.at());
        }
        return new Meta(sessionId, null, updated, updated, visible,
            turnState(accountId, sessionId), events.size());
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
        Path dir = sessionDir(accountId, sessionId);
        Path file = dir.resolve(QUEUE_FILE);
        try {
            if (q == null || q.empty()) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(dir);
            var root = com.jujin.freeway.commons.json.JsonUtils.object();
            root.put("paused", q.paused());
            var arr = root.newArray("items");
            for (var it : q.items()) {
                var o = arr.addObject();
                o.put("message", it.message());
                o.put("hitl", it.hitl());
                o.put("at", it.at());
                o.put("written", it.messageWritten());
            }
            // 先写临时文件再原子替换：半个队列比没有队列更糟（恢复出半截顺序）
            Path tmp = dir.resolve(QUEUE_FILE + ".tmp");
            Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.warn("会话 {} 队列落盘失败: {}", sessionId, e.getMessage());
        }
    }

    /** 读该会话落盘的队列（没有就是 {@link SavedQueue#EMPTY}）。 */
    @Override
    public SavedQueue loadQueue(String accountId, String sessionId) {
        Path file = sessionDir(accountId, sessionId).resolve(QUEUE_FILE);
        if (!Files.isRegularFile(file)) return SavedQueue.EMPTY;
        try {
            var root = com.jujin.freeway.commons.json.JsonUtils
                .parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (root == null) return SavedQueue.EMPTY;
            var items = new java.util.ArrayList<QueuedItem>();
            var arr = root.getArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    if (o == null) continue;
                    String text = o.getString("message");
                    if (text == null || text.isBlank()) continue;
                    items.add(new QueuedItem(text,
                        Boolean.TRUE.equals(o.getBoolean("hitl")),
                        o.getLong("at") == null ? 0L : o.getLong("at"),
                        Boolean.TRUE.equals(o.getBoolean("written"))));
                }
            }
            return new SavedQueue(items, Boolean.TRUE.equals(root.getBoolean("paused")));
        } catch (IOException | RuntimeException e) {
            // 文件坏了不能让启动失败：队列是可丢的东西，事件流才是真相
            LOG.warn("会话 {} 队列读取失败（按空队列处理）: {}", sessionId, e.getMessage());
            return SavedQueue.EMPTY;
        }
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
        Path accounts = baseDir.resolve("accounts");
        if (!Files.isDirectory(accounts)) return out;
        try (var accts = Files.list(accounts)) {
            for (Path a : accts.toList()) {
                Path sessions = a.resolve("sessions");
                if (!Files.isDirectory(sessions)) continue;
                String accountId = a.getFileName().toString();
                try (var sess = Files.list(sessions)) {
                    for (Path sdir : sess.toList()) {
                        if (!Files.isRegularFile(sdir.resolve(QUEUE_FILE))) continue;
                        String sessionId = sdir.getFileName().toString();
                        var q = loadQueue(accountId, sessionId);
                        if (!q.empty()) out.add(new PendingQueue(accountId, sessionId, q));
                    }
                }
            }
        } catch (IOException e) {
            LOG.warn("扫描待恢复队列失败: {}", e.getMessage());
        }
        return out;
    }

    // ── 路径与解析 ──────────────────────────────────────────

    private Path sessionDir(String accountId, String sessionId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "sessions")).resolve(sessionId);
    }

    private Path eventsFile(String accountId, String sessionId) {
        return sessionDir(accountId, sessionId).resolve(EVENTS_FILE);
    }

    private static EventProtocol.Envelope parse(String line) {
        var o = JsonUtils.parseObject(line);
        int v = o.getInt("v") == null ? EventProtocol.VERSION : o.getInt("v");
        long seq = o.getLong("seq") == null ? 0 : o.getLong("seq");
        String type = o.getString("type");
        long at = o.getLong("at") == null ? 0 : o.getLong("at");
        // **坑**：JsonUtils.parseObject 返回 JsonObject，`get("data")` 拿到的也是
        // JsonObject（不是 java.util.Map）。用 instanceof Map 判断会静默得空 Map ——
        // 现象是"事件存下来了但 data 全丢"，排查会一路跑到协议层。用 getObject().toMap()。
        var dataObj = o.getObject("data");
        Map<String, Object> d = dataObj == null ? Map.of() : dataObj.toMap();
        return new EventProtocol.Envelope(v, seq, type, at, d);
    }

    private void touchMeta(String accountId, String sessionId, EventProtocol.Envelope e) {
        // 只有 visible 需要落盘；updatedAt 由事件自身时间推导，不额外写
        Path dir = sessionDir(accountId, sessionId);
        if (!Files.isRegularFile(dir.resolve(META_FILE))) {
            setVisible(accountId, sessionId, true);
        }
    }
}
