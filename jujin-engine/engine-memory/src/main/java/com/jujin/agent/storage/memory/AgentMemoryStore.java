package com.jujin.agent.storage.memory;

import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * **跨会话的长期记忆** —— agent 记得住"你是谁、你在意什么、我们一起下过什么结论"。
 *
 * <h2>为什么必须补这一块</h2>
 * 在此之前，一次会话结束就等于失忆：{@code TurnRunner} 的历史只从会话事件流里读
 * {@code message} 事件，换个 sessionId 就是一张白纸。用户每次都要重新交代
 * "我做中线、不碰 ST、别给我讲道理只要结论" —— 这不是记性问题，是**产品形态**问题：
 * 一次性问答工具和长期助手的分界线就在这条。
 *
 * <h2>为什么住在 storage</h2>
 * 记忆要同时被三处读写：harness（每轮注入）、abilities（工具读写）、app（回合末抽取）。
 * storage 是全仓唯一"谁都依赖、自己不依赖任何人"的模块，把它放这里才不会制造反向依赖。
 *
 * <h2>为什么是"文本条目"而不是知识图谱</h2>
 * 条目小（≤{@value #MAX_TEXT_CHARS} 字）、条数少（≤{@value #MAX_ENTRIES} 条）、
 * 检索靠字面匹配就够用。这个量级上，任何向量库/图数据库都是在给一个 300 行的文件
 * 加运维负担。**先让它真的被用起来**，不够用再谈检索质量。
 *
 * <h2>作用域</h2>
 * {@code accounts/<id>/agent-memory/memory.json} —— 换账户即换记忆。
 * 单条记忆还有 {@code account / portfolio / symbol / session} 的角色（见
 * {@link MemoryEntryScope}），以及来源观察时间与可选过期时间。
 * 已在 {@link MemoryCatalog} 登记（{@code agent-memory}），漏登记会被
 * {@code MemoryCatalogTest} 点名。
 */
public final class AgentMemoryStore implements AgentMemoryPort {

    private static final Logger LOG = LoggerFactory.getLogger(AgentMemoryStore.class);

    /** 文件格式版本（见 {@link StoreFormat}），顶层 {@code "v": 1}。 */
    public static final int FORMAT_VERSION = 1;

    /** 条目数上限。超了按 {@code updatedAt} 淘汰最旧的 —— 记忆不是日志，不该无限长。 */
    public static final int MAX_ENTRIES = 300;

    /** 单条正文上限。长了就不是"记得住的事实"，是一段文档。 */
    public static final int MAX_TEXT_CHARS = MemoryText.MAX_TEXT_CHARS;

    // 公共常量保留在 store（API/测试引用）；实现在 MemoryPromptRenderer。
    public static final int DIGEST_ENTRIES = MemoryPromptRenderer.DIGEST_ENTRIES;
    public static final int DIGEST_MAX_CHARS = MemoryPromptRenderer.DIGEST_MAX_CHARS;
    public static final int INJECT_CORE_ENTRIES = MemoryPromptRenderer.INJECT_CORE_ENTRIES;
    public static final int INJECT_CORE_CHARS = MemoryPromptRenderer.INJECT_CORE_CHARS;
    public static final int INJECT_FOUNDING = MemoryPromptRenderer.INJECT_FOUNDING;
    public static final int INJECT_RECENT_ENTRIES = MemoryPromptRenderer.INJECT_RECENT_ENTRIES;
    public static final int INJECT_RECENT_CHARS = MemoryPromptRenderer.INJECT_RECENT_CHARS;
    public static final int INDEX_MAX_LINES = MemoryPromptRenderer.INDEX_MAX_LINES;
    public static final int INDEX_LINE_CHARS = MemoryPromptRenderer.INDEX_LINE_CHARS;
    public static final int INDEX_MAX_CHARS = MemoryPromptRenderer.INDEX_MAX_CHARS;

    /** 单字在打分里的权重（二元组是 1.0）：召回更宽，但精度低，只在二元组全空时兜底。 */
    private static final double UNIGRAM_WEIGHT = 0.3;

    /** 相对阈值：低于最高分这个比例的结果不返回（避免"命中一个虚词也算相关"）。 */
    private static final double RELATIVE_FLOOR = 0.5;

    /** 候选池阈值：给语义 rerank 的放宽版，宁多勿漏（最终由模型筛）。 */
    private static final double CANDIDATE_FLOOR = 0.25;

    /** 合法的记忆种类（未知值一律落成 {@link #KIND_NOTE}，不拒绝写入）。 */
    public static final String KIND_PREFERENCE = MemoryText.KIND_PREFERENCE;
    public static final String KIND_FACT = MemoryText.KIND_FACT;
    public static final String KIND_DECISION = MemoryText.KIND_DECISION;
    public static final String KIND_NOTE = MemoryText.KIND_NOTE;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 一条记忆。
     *
     * @param id        稳定标识（{@code memory_forget} 用它删）
     * @param kind      种类：preference / fact / decision / note
     * @param text      正文（用户/模型都能读的一句话）
     * @param createdAt 首次写入时间（展示用）
     * @param updatedAt 最后更新时间（淘汰与排序用）
     * @param source    谁写的：{@code tool} / {@code turn-end} / {@code manual}
     */
    public record Entry(String id, String kind, String text,
                        String createdAt, String updatedAt, String source,
                        String scope, String symbol, String observedAt, String expiresAt) {

        /** 兼容旧数据/旧测试：默认账户级、无标的、无时效。 */
        public Entry(String id, String kind, String text,
                     String createdAt, String updatedAt, String source) {
            this(id, kind, text, createdAt, updatedAt, source, "account", "", "", "");
        }

        public Entry {
            if (kind == null || kind.isBlank()) kind = KIND_NOTE;
            if (source == null) source = "manual";
            scope = MemoryEntryScope.normalize(scope);
            symbol = symbol == null ? "" : symbol.strip().toUpperCase(Locale.ROOT);
            observedAt = observedAt == null ? "" : observedAt.strip();
            expiresAt = expiresAt == null ? "" : expiresAt.strip();
        }

        public MemoryEntryScope scopeType() {
            return MemoryEntryScope.from(scope);
        }

        /** 是否已过时效；旧条目（无 expiresAt）永远不过期。 */
        public boolean expired(Instant now) {
            if (expiresAt == null || expiresAt.isBlank()) return false;
            try {
                return !Instant.parse(expiresAt).isAfter(now);
            } catch (RuntimeException e) {
                // 坏时间戳不能把一条记忆变成永久有效；按过期处理并留痕由调用方决定
                return true;
            }
        }

        /** 序列化字段的唯一实现 — 文件/Postgres 两个仓储共用，避免 schema 漂移。 */
        public void writeJson(JsonObject o) {
            o.put("id", id);
            o.put("kind", kind);
            o.put("text", text);
            o.put("createdAt", createdAt);
            o.put("updatedAt", updatedAt);
            o.put("source", source);
            o.put("scope", scope);
            if (symbol != null && !symbol.isBlank()) o.put("symbol", symbol);
            if (observedAt != null && !observedAt.isBlank()) o.put("observedAt", observedAt);
            if (expiresAt != null && !expiresAt.isBlank()) o.put("expiresAt", expiresAt);
        }
    }

    /**
     * 一次存量合并的结果（dry-run 时 {@code before == after}、文件不动）。
     *
     * @param mergedAway 被并掉的正文（按原顺序），给 dry-run 报告用
     */
    public record Consolidation(boolean dryRun, int before, int after, int merged,
                                List<String> mergedAway) {
        public Consolidation {
            mergedAway = mergedAway == null ? List.of() : List.copyOf(mergedAway);
        }
    }

    private final Path home;
    private final AgentMemoryRepository repository;

    /** 跨副本缓存最多 5s 陈旧；写入仍以 DB 版本 CAS 为准。 */
    private static final long CACHE_TTL_MS = 5_000;
    private record Cached(AgentMemoryRepository.Versioned value, long at) { }

    /** accountId → 条目表（有 TTL 的读缓存；写时同步回盘并刷新版本）。 */
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    /** 写锁：读-改-写整份文件必须串行，否则并发 remember 会互相覆盖（丢记忆且不报错）。 */
    private final Object lock = new Object();

    @Inject
    public AgentMemoryStore(@Inject("homeDir") Path home) {
        this.home = home;
        this.repository = new FileAgentMemoryRepository(home);
    }

    /** 端口实现（cloud Postgres/测试）：记忆规则完全复用。 */
    public AgentMemoryStore(AgentMemoryRepository repository) {
        this.home = null;
        this.repository = repository;
    }

    /** 本地记忆文件；cloud 端口实现没有文件路径（返回 null）。 */
    public Path file(String accountId) {
        return home == null ? null
            : home.resolve(StoragePaths.accountAgentMemory(accountId)).resolve("memory.json");
    }

    // ═══════════════════════════════════════════════════════════
    // 读
    // ═══════════════════════════════════════════════════════════

    /**
     * 全部条目：**最近写入的在前**。
     *
     * <p>按文件顺序倒排，而不是按 {@code updatedAt} 排 —— 时间戳只有毫秒精度，
     * 同一毫秒内写两条时排序会退化，表现为"刚记的排到了后面"（以及淘汰时删错人）。
     * 文件是 append-only 的，插入顺序就是年龄顺序，这个事实比时钟可靠。
     */
    public List<Entry> all(String accountId) {
        var list = new ArrayList<>(load(accountId));
        java.util.Collections.reverse(list);
        return List.copyOf(list);
    }

    /** 未过期条目（检索/注入只看这批；过期条目仍可由 memory_read 审计）。 */
    private List<Entry> active(String accountId) {
        Instant now = Instant.now();
        return load(accountId).stream().filter(e -> !e.expired(now)).toList();
    }

    @Override
    public int count(String accountId) {
        return load(accountId).size();
    }

    @Override
    public boolean isEmpty(String accountId) {
        return load(accountId).isEmpty();
    }

    /**
     * 按关键词检索。
     *
     * <p>中文没有空格，所以"分词"用**字符二元组**：{@code 高股息} → {@code 高股}、{@code 股息}。
     * 这在本项目的量级（几百条短句）上比任何现成分词器都稳 —— 没有词典就不存在"词典里没这个词"。
     *
     * <h2>为什么不能"命中一个二元组就算相关"</h2>
     * 第一版是"任一二元组命中 + 按命中长度求和"，实测精确率只有 50%：
     * "仓位上限"会把"今年计划把仓位降到 60%"也带出来（只共享"仓位"），
     * "5%"会命中"15% / 500 亿 / 600519"（数字被当成可匹配的子串）。
     * 现在按四条规则收敛：
     * <ol>
     *   <li><b>IDF</b>：全库都出现的词（"用户"）权重降到 1，稀有词权重高；</li>
     *   <li><b>相对阈值</b>：低于最高分 50% 的结果不返回 —— 命中一个虚词不再算相关；</li>
     *   <li><b>数字边界</b>：{@code 5%} 不再匹配 {@code 15%} / {@code 500 亿}；</li>
     *   <li><b>单字兜底只在必要时</b>：二元组全空才退到单字（"亏多少"这类跨词边界的查询），
     *       且忽略虚词单字 —— 否则"用户说过什么"会返回一批随机记忆，看起来像检索成功。</li>
     * </ol>
     *
     * <p>措辞别名（见 {@code MemoryText.ALIASES}）只作用于**匹配视图**，不改存储正文。
     *
     * @param query 查询词（空 = 返回最近的）
     * @param limit 上限（≤0 用 8）
     */
    @Override
    public List<Entry> search(String accountId, String query, int limit) {
        return search(accountId, query, limit, null, null);
    }

    /** 带 scope/symbol 过滤的检索；scope=null 表示全部（过期条目永不返回）。 */
    public List<Entry> search(String accountId, String query, int limit,
                              MemoryEntryScope scope, String symbol) {
        int cap = limit > 0 ? limit : 8;
        var entries = active(accountId).stream().filter(e -> matchScope(e, scope, symbol)).toList();
        if (query == null || query.isBlank()) {
            return entries.stream().limit(cap).toList();
        }
        if (entries.isEmpty()) return List.of();

        String normalized = MemoryText.normalizeText(query);
        var terms = MemoryText.queryTerms(normalized);
        var primary = terms.stream()
            .filter(t -> t.kind() != MemoryText.TermKind.UNIGRAM)
            .toList();
        var hits = rank(entries, primary, cap, RELATIVE_FLOOR);
        if (hits.isEmpty() && (primary.isEmpty() || normalized.length() >= 4)) {
            // 二元组全空 → 才退到单字；"美股"这种两字查询不退（"美"/"股"会命中一切带"股"的记忆）
            var unigrams = terms.stream()
                .filter(t -> t.kind() == MemoryText.TermKind.UNIGRAM
                    && MemoryText.STOP_UNIGRAMS.indexOf(t.text().charAt(0)) < 0)
                .toList();
            hits = rank(entries, unigrams, cap, RELATIVE_FLOOR);
        }
        return hits;
    }

    @Override
    public String digest(String accountId, int maxEntries, int maxChars) {
        return MemoryPromptRenderer.digest(active(accountId), maxEntries, maxChars);
    }

    /**
     * 给语义补漏的候选池（最多 {@code cap} 条）—— **只收 decision**（用户已经定下的规则）。
     *
     * <p>词法检索在"换个说法"上会漏（"止损" 查不到 "跌破就减半"），补漏需要先看到候选。
     * 候选 = **放宽阈值的词法命中**（只留 decision）+ **decision**，按这个顺序去重填充。
     *
     * <p>preference / fact / note 都不进来：实测 preference 虽然也是核心约束，但补进来
     * 多半是"话题相关"（"ST 股能买吗" → 「不接受保本稳赚」）；decision 是用户明确定过的规则，
     * 补错的空间最小。标注集上：核心候选 P@5 0.73 → 只补 decision 0.76。
     */
    @Override
    public List<Entry> rerankCandidates(String accountId, String query, int cap) {
        int n = cap > 0 ? cap : 20;
        var entries = active(accountId);
        if (entries.isEmpty()) return List.of();
        if (query == null || query.isBlank()) return entries.size() <= n ? entries : entries.subList(0, n);

        String normalized = MemoryText.normalizeText(query);
        var terms = MemoryText.queryTerms(normalized);
        var primary = terms.stream().filter(t -> t.kind() != MemoryText.TermKind.UNIGRAM).toList();
        var hits = rank(entries, primary, n, CANDIDATE_FLOOR);
        if (hits.isEmpty()) {
            var unigrams = terms.stream()
                .filter(t -> t.kind() == MemoryText.TermKind.UNIGRAM
                    && MemoryText.STOP_UNIGRAMS.indexOf(t.text().charAt(0)) < 0)
                .toList();
            hits = rank(entries, unigrams, n, CANDIDATE_FLOOR);
        }

        var out = new ArrayList<Entry>();
        var ids = new HashSet<String>();
        for (var e : hits) {
            if (MemoryPromptRenderer.isDecision(e) && ids.add(e.id())) out.add(e);
        }
        // decision 填充：最早的 4 条 + 最新的若干条（与注入同一套选法）。
        // 只按"最新"填会把最早定下的规则挤出候选 —— 而语义漏召回最容易漏的正是它们。
        for (var e : MemoryPromptRenderer.decisionSelection(entries, n)) {
            if (out.size() >= n) break;
            if (ids.add(e.id())) out.add(e);
        }
        return List.copyOf(out);
    }

    @Override
    public String injectForPrompt(String accountId) {
        return MemoryPromptRenderer.injectForPrompt(active(accountId));
    }

    public String injectIndexForPrompt(String accountId) {
        return MemoryPromptRenderer.injectIndexForPrompt(active(accountId));
    }

    /** 按 id 取一条（不过滤过期：审计/删除需要看到它；调用方展示时标注过期）。 */
    public java.util.Optional<Entry> find(String accountId, String id) {
        if (id == null || id.isBlank()) return java.util.Optional.empty();
        return load(accountId).stream().filter(e -> id.equals(e.id())).findFirst();
    }

    private static boolean matchScope(Entry e, MemoryEntryScope scope, String symbol) {
        if (scope != null && e.scopeType() != scope) return false;
        if (symbol != null && !symbol.isBlank()
            && !symbol.strip().equalsIgnoreCase(e.symbol())) return false;
        return true;
    }

    // ═══════════════════════════════════════════════════════════
    // 写
    // ═══════════════════════════════════════════════════════════

    /**
     * 记一条。
     *
     * @return 新条目；正文为空、或与已有条目**去重后相同**时返回 {@code null}
     *         （重复写入不是错误，只是不需要第二次）
     */
    @Override
    public Entry remember(String accountId, String kind, String text, String source) {
        return remember(accountId, kind, text, source, MemoryEntryScope.ACCOUNT,
            "", "", "");
    }

    /**
     * 带 scope/来源时效的写入。
     *
     * @param scope     account / portfolio / symbol / session
     * @param symbol    symbol scope 的标的代码（其它 scope 可为空）
     * @param observedAt 数据观察时间（ISO-8601，空 = 当前）；不是写入时间
     * @param expiresAt  过期时间（ISO-8601，空 = 不过期）
     */
    public Entry remember(String accountId, String kind, String text, String source,
                          MemoryEntryScope scope, String symbol,
                          String observedAt, String expiresAt) {
        return write(accountId, () -> rememberOnce(accountId, kind, text, source,
            scope, symbol, observedAt, expiresAt));
    }

    private Entry rememberOnce(String accountId, String kind, String text, String source,
                               MemoryEntryScope scope, String symbol,
                               String observedAt, String expiresAt) {
        String clean = clean(text);
        if (clean.isEmpty()) return null;
        String k = normalizeKind(kind);
        String src = source == null || source.isBlank() ? "manual" : source.strip();
        MemoryEntryScope sc = scope == null ? MemoryEntryScope.ACCOUNT : scope;
        String sym = symbol == null ? "" : symbol.strip().toUpperCase(Locale.ROOT);
        if (sc == MemoryEntryScope.SYMBOL && sym.isBlank()) sc = MemoryEntryScope.ACCOUNT;
        String observed = observedAt == null || observedAt.isBlank()
            ? Instant.now().toString() : observedAt.strip();
        String expires = expiresAt == null ? "" : expiresAt.strip();
        Instant nowInstant = Instant.now();

        synchronized (lock) {
            var list = new ArrayList<>(load(accountId));
            String norm = MemoryText.normalizeForCompare(clean);
            for (var existing : list) {
                if (existing.expired(nowInstant)) continue;
                if (!sameSubject(existing, sc, sym)) continue;
                if (MemoryText.normalizeForCompare(existing.text()).equals(norm)) {
                    return null;   // 同一 scope+标的的相同正文已经记住了
                }
            }
            String now = LocalDateTime.now().format(TS);
            // 数字修正：同一句式、不同数值（"上限 20%" → "上限 10%"）是**改主意**，不是两条约束。
            // 不覆盖的话，注入会同时带上 20% 和 10%，模型可能引用旧值。
            var corrected = supersedeNumeric(list, clean, k, src, now, sc, sym, observed, expires);
            if (corrected != null) {
                save(accountId, list);
                return corrected;
            }
            // 同一件事换个说法（"1–3 个月" vs "1 到 3 个月"）不该各占一条：
            // 并进已有条目，保留较长的那份正文（信息更全），id/createdAt 不变。
            for (int i = 0; i < list.size(); i++) {
                var existing = list.get(i);
                if (existing.expired(nowInstant) || !sameSubject(existing, sc, sym)) continue;
                if (!MemoryText.nearDuplicate(existing.text(), clean)) continue;
                var merged = mergeEntries(existing, clean, k, src, now, observed, expires);
                list.set(i, merged);
                save(accountId, list);
                LOG.info("[memory] 近义条目合并：{} ← {}", existing.text(), clean);
                return merged;
            }
            var entry = new Entry("m-" + UUID.randomUUID().toString().substring(0, 8),
                k, clean, now, now, src, sc.wire(), sym, observed, expires);
            list.add(entry);
            if (list.size() > MAX_ENTRIES) {
                // 文件是 append-only：删除"最前面"的一段 = 删最旧的。不按时间戳排，
                // 因为同一毫秒内的多条会并列，并列时的排序结果不可依赖。
                list = new ArrayList<>(list.subList(list.size() - MAX_ENTRIES, list.size()));
            }
            save(accountId, list);
            return entry;
        }
    }

    /**
     * 存量近义合并（一次性清理用）。
     *
     * <p>新写入在 {@link #remember} 里已经会合并；这里处理**历史数据**。
     * {@code dryRun=true} 只出报告、不动文件 —— 先在真实库上跑 dry-run，看清楚要并哪些，
     * 再决定是否 apply。
     */
    public Consolidation consolidate(String accountId, boolean dryRun) {
        return write(accountId, () -> consolidateOnce(accountId, dryRun));
    }

    private Consolidation consolidateOnce(String accountId, boolean dryRun) {
        synchronized (lock) {
            var list = new ArrayList<>(load(accountId));
            var kept = new ArrayList<Entry>();
            var mergedAway = new ArrayList<String>();
            for (var e : list) {
                int at = -1;
                for (int i = 0; i < kept.size(); i++) {
                    if (sameSubject(kept.get(i), e.scopeType(), e.symbol())
                        && MemoryText.nearDuplicate(kept.get(i).text(), e.text())) {
                        at = i;
                        break;
                    }
                }
                if (at < 0) {
                    kept.add(e);
                    continue;
                }
                kept.set(at, mergeEntries(kept.get(at), e));
                mergedAway.add(e.text());
            }

            // 第二遍：数字修正（同一句式、不同数值）只留最新一条
            var byMask = new LinkedHashMap<String, List<Integer>>();
            for (int i = 0; i < kept.size(); i++) {
                var e = kept.get(i);
                if (!MemoryText.isConstraintKind(e.kind())) continue;
                String canon = MemoryText.canonicalForSupersede(e.text());
                if (MemoryText.numbers(canon).isEmpty()) continue;
                String key = e.scope() + "|" + e.symbol() + "|" + MemoryText.maskNumbers(canon);
                byMask.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
            }
            var superseded = new HashSet<Integer>();
            for (var group : byMask.values()) {
                if (group.size() < 2) continue;
                var distinct = new HashSet<java.util.Set<String>>();
                for (int i : group) distinct.add(MemoryText.numbers(MemoryText.canonicalForSupersede(kept.get(i).text())));
                if (distinct.size() < 2) continue;   // 同一数值的不同说法，交给上面的近义合并
                int keep = group.get(group.size() - 1);   // 文件顺序 = 写入顺序，最后一条最新
                for (int i : group) {
                    if (i == keep) continue;
                    superseded.add(i);
                    mergedAway.add(kept.get(i).text());
                }
            }
            if (!superseded.isEmpty()) {
                var filtered = new ArrayList<Entry>(kept.size() - superseded.size());
                for (int i = 0; i < kept.size(); i++) {
                    if (!superseded.contains(i)) filtered.add(kept.get(i));
                }
                kept = filtered;
            }

            if (!dryRun && !mergedAway.isEmpty()) save(accountId, kept);
            return new Consolidation(dryRun, list.size(), kept.size(), mergedAway.size(),
                mergedAway);
        }
    }

    /** 等价于 {@code consolidate(accountId, false)}。 */
    public Consolidation consolidate(String accountId) {
        return consolidate(accountId, false);
    }

    /** 删一条。返回是否真的删掉了。 */
    @Override
    public boolean forget(String accountId, String id) {
        return write(accountId, () -> forgetOnce(accountId, id));
    }

    private boolean forgetOnce(String accountId, String id) {
        if (id == null || id.isBlank()) return false;
        synchronized (lock) {
            var list = new ArrayList<>(load(accountId));
            boolean removed = list.removeIf(e -> e.id().equals(id));
            if (removed) save(accountId, list);
            return removed;
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════

    private List<Entry> load(String accountId) {
        if (accountId == null || accountId.isBlank()) return List.of();
        var cached = cache.get(accountId);
        if (cached != null && System.currentTimeMillis() - cached.at() < CACHE_TTL_MS) {
            return cached.value().entries();
        }
        var loaded = repository.loadVersioned(accountId);
        cache.put(accountId, new Cached(loaded, System.currentTimeMillis()));
        return loaded.entries();
    }

    private void save(String accountId, List<Entry> list) {
        long next = repository.save(accountId, List.copyOf(list), version(accountId));
        cache.put(accountId, new Cached(new AgentMemoryRepository.Versioned(List.copyOf(list), next), System.currentTimeMillis()));
    }

    private long version(String accountId) {
        var cached = cache.get(accountId);
        if (cached != null && System.currentTimeMillis() - cached.at() < CACHE_TTL_MS) {
            return cached.value().version();
        }
        var loaded = repository.loadVersioned(accountId);
        cache.put(accountId, new Cached(loaded, System.currentTimeMillis()));
        return loaded.version();
    }

    /** 跨副本 CAS 冲突时丢掉本地快照并重放整个 mutation。 */
    private <T> T write(String accountId, java.util.function.Supplier<T> op) {
        for (int attempt = 0; attempt < 8; attempt++) {
            try {
                return op.get();
            } catch (MemoryConflictException conflict) {
                cache.remove(accountId);
                LOG.info("[memory] CAS 冲突，重载后重试（account={}，attempt={}）", accountId, attempt + 1);
            }
        }
        throw new IllegalStateException("记忆并发更新冲突，请稍后重试（account=" + accountId + "）");
    }

    /** 去掉换行与多余空白，并截断到 {@link #MAX_TEXT_CHARS}。 */
    public static String clean(String text) {
        return MemoryText.clean(text);
    }

    /** 未知种类一律落成 {@code note}（不拒绝写入）。 */
    public static String normalizeKind(String kind) {
        return MemoryText.normalizeKind(kind);
    }

    /**
     * 数字修正：同一句式、不同数值 → **覆盖旧条目**（保留旧 id / createdAt，正文与 kind 用新的）。
     *
     * <p>例："单票仓位不超过 20%" → "单票仓位不超过 10%"、"持仓周期 1–3 个月" → "3–6 个月"。
     * 这是"改主意"，不是两条并列的约束；不覆盖的话注入会同时带上新旧值。
     *
     * <p>只对 preference / decision 生效：fact 里的数字可能是不同标的（"持有 600519" / "持有 000858"），
     * 不能因为句式相同就互相覆盖。句式不同（"单票 20%" vs "总仓位 60%"）也不会命中 ——
     * 抹掉数字后必须完全相等。
     *
     * @return 覆盖后的条目；不是数字修正时返回 null（继续走近义合并/新增）
     */
    private static Entry supersedeNumeric(List<Entry> list, String clean,
                                          String kind, String source, String now,
                                          MemoryEntryScope scope, String symbol,
                                          String observedAt, String expiresAt) {
        if (!MemoryText.isConstraintKind(kind)) return null;
        String canonical = MemoryText.canonicalForSupersede(clean);
        var newNumbers = MemoryText.numbers(canonical);
        if (newNumbers.isEmpty()) return null;
        String mask = MemoryText.maskNumbers(canonical);

        var matches = new ArrayList<Integer>();
        boolean anyDifferent = false;
        for (int i = 0; i < list.size(); i++) {
            var e = list.get(i);
            if (e.expired(Instant.now())) continue;
            if (!MemoryText.isConstraintKind(e.kind()) || !sameSubject(e, scope, symbol)) continue;
            String existing = MemoryText.canonicalForSupersede(e.text());
            if (!MemoryText.maskNumbers(existing).equals(mask)) continue;
            matches.add(i);
            if (!MemoryText.numbers(existing).equals(newNumbers)) anyDifferent = true;
        }
        if (matches.isEmpty() || !anyDifferent) return null;

        // 保留最新一条的 id/createdAt（文件顺序 = 写入顺序），其余历史修正一并清掉
        var base = list.get(matches.get(matches.size() - 1));
        var drop = new HashSet<>(matches);
        var remaining = new ArrayList<Entry>(list.size() - drop.size() + 1);
        for (int i = 0; i < list.size(); i++) {
            if (!drop.contains(i)) remaining.add(list.get(i));
        }
        String stored = MemoryText.stripAnnotations(clean);
        if (stored.isEmpty()) stored = clean;
        var updated = new Entry(base.id(), kind, stored, base.createdAt(), now, source,
            scope.wire(), symbol, observedAt, expiresAt);
        remaining.add(updated);
        list.clear();
        list.addAll(remaining);
        LOG.info("[memory] 数字修正覆盖旧约束：{} → {}", base.text(), clean);
        return updated;
    }

    /** 合并两条：保留较长正文（信息更全），id/createdAt 用 base 的。 */
    private static Entry mergeEntries(Entry base, String text, String kind, String source,
                                      String now, String observedAt, String expiresAt) {
        boolean useNew = text.length() >= base.text().length();
        return new Entry(base.id(),
            useNew ? kind : base.kind(),
            useNew ? text : base.text(),
            base.createdAt(),
            now,
            source,
            base.scope(),
            base.symbol(),
            observedAt == null || observedAt.isBlank() ? base.observedAt() : observedAt,
            expiresAt == null || expiresAt.isBlank() ? base.expiresAt() : expiresAt);
    }

    /** 存量合并用：两条已有条目的合并（updatedAt 取较新、source 取后者）。 */
    private static Entry mergeEntries(Entry base, Entry other) {
        boolean useOther = other.text().length() >= base.text().length();
        String updated = other.updatedAt().compareTo(base.updatedAt()) >= 0
            ? other.updatedAt() : base.updatedAt();
        return new Entry(base.id(),
            useOther ? other.kind() : base.kind(),
            useOther ? other.text() : base.text(),
            base.createdAt(),
            updated,
            other.source(),
            base.scope(),
            base.symbol(),
            other.observedAt().isBlank() ? base.observedAt() : other.observedAt(),
            other.expiresAt().isBlank() ? base.expiresAt() : other.expiresAt());
    }

    /** 同一 scope + 同一标的的记忆才允许去重/合并/数字修正。 */
    private static boolean sameSubject(Entry e, MemoryEntryScope scope, String symbol) {
        if (e.scopeType() != scope) return false;
        String a = e.symbol() == null ? "" : e.symbol();
        String b = symbol == null ? "" : symbol;
        return a.equalsIgnoreCase(b);
    }

    // ═══════════════════════════════════════════════════════════
    // 检索：归一化 / 切词 / 打分
    // ═══════════════════════════════════════════════════════════

    /**
     * 打分并截断。
     *
     * <p>IDF 让"用户"这种全库都有的词失去区分度；相对阈值让"只命中一个常见词"的结果出局。
     * 同分保持传入顺序（entries 已是新的在前）。
     */
    private static List<Entry> rank(List<Entry> entries, List<MemoryText.Term> terms, int cap, double floor) {
        if (terms.isEmpty()) return List.of();
        int n = entries.size();
        var texts = new String[n];
        for (int i = 0; i < n; i++) texts[i] = MemoryText.normalizeText(entries.get(i).text());

        var df = new LinkedHashMap<MemoryText.Term, Integer>();
        for (var t : terms) {
            int c = 0;
            for (var text : texts) if (MemoryText.containsTerm(text, t.text())) c++;
            // 全库都有 = 没有区分度；一条都没有 = 不参与打分（但也不该让查询直接失败）。
            // n==1 时"全库都有"就是"唯一一条"，不能丢 —— 否则单条记忆永远搜不到自己。
            if (c > 0 && (n == 1 || c < n)) df.put(t, c);
        }
        if (df.isEmpty()) return List.of();

        record Hit(Entry entry, double score) { }
        var hits = new ArrayList<Hit>();
        for (int i = 0; i < n; i++) {
            double score = 0;
            for (var t : df.entrySet()) {
                if (!MemoryText.containsTerm(texts[i], t.getKey().text())) continue;
                double idf = Math.log((n + 1.0) / (t.getValue() + 1.0)) + 1.0;
                score += idf * (t.getKey().kind() == MemoryText.TermKind.UNIGRAM ? UNIGRAM_WEIGHT : 1.0);
            }
            if (score > 0) hits.add(new Hit(entries.get(i), score));
        }
        if (hits.isEmpty()) return List.of();

        double max = hits.stream().mapToDouble(Hit::score).max().orElse(0);
        return hits.stream()
            .filter(h -> h.score() >= max * floor)
            .sorted(Comparator.comparingDouble(Hit::score).reversed())
            .limit(cap)
            .map(Hit::entry)
            .toList();
    }

    /** 给模型/界面看的中文标签。 */
    public static String kindLabel(String kind) {
        return MemoryText.kindLabel(kind);
    }
}
