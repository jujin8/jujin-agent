package com.jujin.agent.assess.store;

import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.core.MemoryCaliber;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * File-based diagnosis memory with Phase B deferred reflection.
 *
 * <p>Phase A (store): after diagnosis, mark decision as pending.
 * Phase B (resolve): on next same-ticker diagnosis, fetch actual returns,
 *   generate LLM reflection, store resolved entry.
 *
 * <p>Memory is keyed by ticker + investStyle so decisions made under
 * different investment styles (momentum, value, etc.) are
 * stored and reflected independently.
 */
public final class DiagnosisMemory {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisMemory.class);

    /** 记忆文件格式版本 — 字段语义变更时递增（见 {@link StoreFormat}）。 */
    public static final int MEMORY_FORMAT_VERSION = 1;

    private final int maxEntries;
    private final java.time.Clock clock;
    final Path baseDir;   // package-visible for MemoryFileIO
    final Map<String, PastEntry> cache = new ConcurrentHashMap<>();   // shared with MemoryFileIO
    final Map<String, String> lastReflections = new ConcurrentHashMap<>();   // shared with MemoryFileIO
    private final MemoryFileIO io;

    /**
     * 一条决策记忆。
     *
     * <h2>importance / expiresAt（2026-11-06 加）</h2>
     * 原来只有 `date`，于是"**模型的一句猜测**"和"**回填验证过的定论**"同权同寿命，
     * 都活到被年龄轮转挤掉。现在按 solon-ai `MemoryTalent` 的分级思路补上权重与过期，
     * 但**定级依据换成回填结果**（模型自评在这里不可信 —— 它正是被检验的对象）。
     *
     * <table>
     *   <tr><th>重要度</th><th>语义</th><th>TTL</th></tr>
     *   <tr><td>1–4</td><td>待验证（pending 或弱结果）</td><td>7 天</td></tr>
     *   <tr><td>5–6</td><td>可信可复用</td><td>30 天</td></tr>
     *   <tr><td>7–9</td><td>稳定认知（超额显著）</td><td>30 天</td></tr>
     *   <tr><td>10</td><td>用户确认的定论</td><td>永久</td></tr>
     * </table>
     *
     * @param importance 1–10
     * @param expiresAt  ISO 日期；空串 = 永久
     * @param caliber    写入时的**口径指纹**（见 {@link MemoryCaliber}）；空串 = 旧数据未标注。
     *                   失效判断在读取时做（`entry.caliber != current(style)` 即失效），
     *                   所以改口径不需要迁移历史文件。
     */
    public record PastEntry(
        String ticker, String investStyle, String market, String date, String decision,
        int confidence, int position, String reasoning,
        boolean pending, String rawReturn, String alphaReturn, String holdingDays,
        String reflection, String reportsJson,
        int importance, String expiresAt, String caliber
    ) {
        /** 旧构造（无权重）—— 给测试与历史调用留一条不撒谎的路：默认待验证级。 */
        public PastEntry(String ticker, String investStyle, String market, String date,
                         String decision, int confidence, int position, String reasoning,
                         boolean pending, String rawReturn, String alphaReturn,
                         String holdingDays, String reflection, String reportsJson) {
            this(ticker, investStyle, market, date, decision, confidence, position, reasoning,
                pending, rawReturn, alphaReturn, holdingDays, reflection, reportsJson,
                DEFAULT_IMPORTANCE, "", "");
        }

        /** 是否已过期（expiresAt 为空 = 永久）。 */
        public boolean expired(java.time.LocalDate today) {
            if (expiresAt == null || expiresAt.isBlank()) return false;
            try {
                return java.time.LocalDate.parse(expiresAt).isBefore(today);
            } catch (RuntimeException e) {
                return false;   // 坏日期不当作过期 —— 宁可多留，不静默丢记忆
            }
        }
    }

    /**
     * 这条记忆此刻是否可见（未过期）。
     *
     * <p>**过期 = 不注入、不进校准统计**。漏一处就会让"已过期的经验"继续影响判断，
     * 而那正是加 TTL 要解决的问题 —— 所以判据集中在这里，而不是拷在五个循环里。
     */
    static boolean visible(PastEntry e, java.time.LocalDate today) {
        return e != null && !e.expired(today);
    }

    /** 这条记忆的口径是否已变（派生判断，见 {@link MemoryCaliber}）。 */
    static String staleReason(PastEntry e) {
        return e == null ? "" : MemoryCaliber.staleReason(e.caliber(), e.investStyle());
    }

    /** 能不能进**统计**：过期或口径失效都不算 —— 两者都会把准确率带偏。 */
    public static boolean countable(PastEntry e, java.time.LocalDate today) {
        return visible(e, today) && staleReason(e).isEmpty();
    }

    /** 无权重信息的条目（旧数据 / 刚写入待验证）的默认重要度。 */
    public static final int DEFAULT_IMPORTANCE = 3;

    /** 各重要度对应的存活天数（0 = 永久）。 */
    public static int ttlDaysFor(int importance) {
        if (importance >= 10) return 0;
        if (importance >= 5) return 30;
        return 7;
    }

    /** 由重要度算过期日（空串 = 永久）。 */
    public static String expiresAtFor(int importance, java.time.LocalDate from) {
        int days = ttlDaysFor(importance);
        return days <= 0 ? "" : from.plusDays(days).toString();
    }

    /**
     * **由回填结果定级** —— 不让模型自评。
     *
     * <p>这是 jujin 相对 solon-ai 原版的改动：它的 importance 由模型在写入时自报，
     * 而这里的记忆**正是要被检验的判断**，自评没有说服力。我们手里有 T+N 的真实收益，
     * 用它定级才是把"结果记忆"用起来。
     *
     * <p>判据（简单到可以解释）：
     * <ul>
     *   <li>超额 ≥5% → 9；≥2% → 7；>0.5% → 6（封顶 9 —— 10 只留给用户确认）</li>
     *   <li>无超额但**方向对** → 5（"看对了但没能力"，最常见的一档）</li>
     *   <li>方向错 → 1–2（很快过期，但**不立刻删**：错的经验也有价值）</li>
     * </ul>
     *
     * <p><b>为什么必须传 decision</b>：第一版用 {@code rawReturn * alphaReturn > 0} 判"方向对"，
     * 而两者**同为负**时乘积为正 —— 于是"跌了且跑输"被判成方向对（实测被测试抓到）。
     * 方向对错只能按决策语义判：BUY 期望涨、SELL 期望跌、HOLD 期望不大动。
     */
    public static int importanceFrom(String decision, double rawReturn, double alphaReturn) {
        if (alphaReturn >= 0.05) return 9;
        if (alphaReturn >= 0.02) return 7;
        if (alphaReturn > 0.005) return 6;
        if (directionOk(decision, rawReturn)) return 5;
        return alphaReturn <= -0.05 ? 1 : 2;
    }

    /** 方向是否看对（按决策语义，不按正负号乘积）。 */
    static boolean directionOk(String decision, double rawReturn) {
        String d = decision == null ? "" : decision.toUpperCase(java.util.Locale.ROOT);
        return switch (d) {
            case "BUY", "OVERWEIGHT" -> rawReturn > 0;
            case "SELL", "UNDERWEIGHT" -> rawReturn < 0;
            // HOLD：期望"没有大行情"，±3% 内算看对
            default -> Math.abs(rawReturn) <= 0.03;
        };
    }

    /** 今天的日期（**唯一取时入口**：过期/统计口径都从这里取，测试可注入固定时钟）。 */
    private java.time.LocalDate today() {
        return java.time.LocalDate.now(clock);
    }

    /** Outcome of a resolved decision. */
    public record Outcome(double rawReturn, double alphaReturn, int holdingDays, String reflection) {}

    /** 便捷构造（单测 / CLI）：用系统时钟。 */
    public DiagnosisMemory(Path accountMemoryDir, int maxEntries) {
        this(accountMemoryDir, maxEntries, java.time.Clock.systemDefaultZone());
    }

    /**
     * 一个账户的记忆。
     *
     * <p><b>账户维度由目录承载</b>（{@code accounts/<id>/diagnosis/memory}），类内不再判断
     * "这是全局还是账户的"—— 那种判断一旦留在实现里，就必然有人绕过它。
     * 装配与迁移在 {@link DiagnosisMemories}。
     *
     * @param accountMemoryDir 该账户的记忆目录
     * @param clock            取"今天"的唯一来源 —— 过期判断是业务决策，不是时间戳：
     *                         拿系统时钟算 TTL，测试只能靠等待，回放也无从复现
     */
    public DiagnosisMemory(Path accountMemoryDir, int maxEntries, java.time.Clock clock) {
        this.maxEntries = maxEntries;
        this.clock = clock;
        this.baseDir = accountMemoryDir;
        try { Files.createDirectories(this.baseDir); } catch (IOException ignored) {}
        this.io = new MemoryFileIO(this.baseDir, this.cache, this.lastReflections, clock);
        io.migrateLegacyFiles();
        io.loadAll();
        io.loadLastReflections();
    }

    /** 更老的位置（{@code market/memory}）迁移 —— 由 {@link DiagnosisMemories} 触发（它才知道私有根）。 */
    void migrateFromMarketMemory(Path homeDir) {
        io.migrateFromOldLocation(homeDir);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase A: Store
    // ═══════════════════════════════════════════════════════════════

    /** Store a pending decision with analyst reports for per-role memory. */
    /** StockIdentity 重载。 */
    public void markPending(StockIdentity stock, DiagnosisResult result) {
        markPending(stock.code(), null, stock.market(), result);
    }

    public void markPending(String ticker, Market market, DiagnosisResult result) {
        markPending(ticker, null, market, result);
    }

    /** Store a pending decision with investStyle tag. */
    public void markPending(String ticker, String investStyle, Market market, DiagnosisResult result) {
        if (result == null) return;
        // Serialize analyst reports for per-role memory
        String reportsJson = null;
        if (result.analystReports() != null && !result.analystReports().isEmpty()) {
            try {
                var list = result.analystReports().stream()
                    .map(r -> {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("role", r.role()); m.put("summary", r.summary());
                        m.put("sentiment", r.sentiment());
                        return m;
                    })
                    .toList();
                reportsJson = JsonUtils.stringify(list);
            } catch (Exception e) {
                LOG.debug("Failed to serialize analyst reports: {}", e.getMessage());
            }
        }
        // Snapshot previous resolved reflection before overwriting (for self-assessment)
        var old = cache.get(MemoryFileIO.key(ticker, investStyle));
        if (old != null && !old.pending() && old.reflection() != null) {
            lastReflections.put(MemoryFileIO.key(ticker, investStyle), old.reflection());
            io.saveLastReflections();
        }

        var entry = new PastEntry(
            ticker, investStyle, market != null ? market.name() : "CN", result.date(), result.decision().name(),
            result.confidence() != null ? result.confidence().intValue() : 0,
            result.position() != null ? result.position().intValue() : 0,
            result.reasoning(),
            true, null, null, null, null, reportsJson,
            DEFAULT_IMPORTANCE,
            expiresAtFor(DEFAULT_IMPORTANCE, asOfDate(result.date())),
            MemoryCaliber.current(investStyle)
        );
        cache.put(MemoryFileIO.key(ticker, investStyle), entry);
        io.save(ticker, entry);
        rotate();
    }

    /**
     * 轮转：**先清过期，再按「低重要度优先、同权度取更老」淘汰**。
     *
     * <p>原来是"只按日期砍最老的已结算条目" —— 于是
     * **一句未被验证的猜测（Imp 3）会挤掉一条验证过的高置信经验（Imp 9）**，
     * 只因为它更新。改成两级判据后，过期与重要度先起作用，年龄只是同权度时的次序。
     *
     * <p>过期清理是安全的：账本（`decision_ledger`）保留了全部决策与结果，
     * 这里删的只是"进 prompt 的记忆"，统计口径不受影响。
     */
    private void rotate() {
        java.time.LocalDate today = today();

        // 第一级：清过期（pending 也一样 —— 7 天没结算说明数据拿不到了）
        int expired = 0;
        for (var e : new ArrayList<>(cache.values())) {
            if (e.expired(today)) {
                cache.remove(MemoryFileIO.key(e.ticker(), e.investStyle()));
                io.deleteFile(e.ticker(), e.investStyle());
                expired++;
            }
        }

        // 第二级：仍超上限 → 低重要度先走，同权度取更老
        var entries = new ArrayList<>(cache.values());
        long resolvedCount = entries.stream().filter(e -> !e.pending()).count();
        int dropped = 0;
        if (resolvedCount > maxEntries) {
            var resolved = entries.stream().filter(e -> !e.pending())
                .sorted(Comparator.comparingInt(PastEntry::importance)
                    .thenComparing(PastEntry::date))
                .toList();
            int toDrop = (int) (resolvedCount - maxEntries);
            for (int i = 0; i < toDrop && i < resolved.size(); i++) {
                var e = resolved.get(i);
                cache.remove(MemoryFileIO.key(e.ticker(), e.investStyle()));
                io.deleteFile(e.ticker(), e.investStyle());
                dropped++;
            }
        }
        if (expired + dropped > 0) {
            LOG.info("Memory rotation: expired={} lowImportance={}, {} remain",
                expired, dropped, cache.size());
        }
    }

    private java.time.LocalDate asOfDate(String date) {
        try {
            String d = date == null ? "" : date.strip();
            return d.length() >= 10
                ? java.time.LocalDate.parse(d.substring(0, 10))
                : today();
        } catch (RuntimeException e) {
            return today();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: Resolve (called before next diagnosis)
    // ═══════════════════════════════════════════════════════════════

    /** Get pending entries that need resolution (searches all invest styles). */
    public Optional<PastEntry> getPending(String ticker) {
        String k = MemoryFileIO.key(ticker);
        for (var e : cache.values()) {
            if (MemoryFileIO.key(e.ticker()).equals(k) && e.pending()) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /**
     * Resolve a pending entry with actual outcomes. Thread-safe.
     * @param outcome raw return, alpha, holding days, and reflection text
     */
    public void resolve(String ticker, Outcome outcome) {
        resolve(ticker, null, outcome);
    }

    /** Resolve a pending entry for a specific investStyle. */
    public void resolve(String ticker, String investStyle, Outcome outcome) {
        var old = cache.get(MemoryFileIO.key(ticker, investStyle));
        if (old == null || !old.pending()) return;
        String rawFmt = String.format("%+.1f%%", outcome.rawReturn() * 100);
        String alphaFmt = String.format("%+.1f%%", outcome.alphaReturn() * 100);
        // 结算即定级：这时才知道判断准不准，用真实结果而不是模型自评
        int importance = importanceFrom(old.decision(), outcome.rawReturn(), outcome.alphaReturn());
        var resolved = new PastEntry(
            old.ticker(), investStyle, old.market(), old.date(), old.decision(),
            old.confidence(), old.position(), old.reasoning(),
            false, rawFmt, alphaFmt, outcome.holdingDays() + "d",
            outcome.reflection(), old.reportsJson(),
            importance,
            // 从**结算日**起算 TTL：7 天/30 天的意义是"这条经验还能用多久"，
            // 从判断日算会把结算耗时也算进寿命里，等于凭 TTL 吃掉观察期
            expiresAtFor(importance, today()),
            // 口径指纹取**结算当时**的：这条经验是在那套口径下被验证的
            MemoryCaliber.current(investStyle)
        );
        cache.put(MemoryFileIO.key(ticker, investStyle), resolved);
        io.save(ticker, resolved);
        // Also snapshot for self-assessment continuity
        if (outcome.reflection() != null) {
            lastReflections.put(MemoryFileIO.key(ticker, investStyle), outcome.reflection());
            io.saveLastReflections();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Prompt injection
    // ═══════════════════════════════════════════════════════════════

    /** Get past context for PM prompt — includes resolved reflections, filtered by investStyle. */
    public String getPastContextForPrompt(String ticker) {
        return getPastContextForPrompt(ticker, null);
    }

    /** Get past context for PM prompt — same investStyle preferred, cross-style as fallback. */
    public String getPastContextForPrompt(String ticker, String investStyle) {
        var today = today();
        var entry = cache.get(MemoryFileIO.key(ticker, investStyle));
        if (entry != null && entry.expired(today)) entry = null;   // 过期的不进 prompt
        if (entry == null && investStyle != null) {
            // Fallback: check any entry for this ticker
            String k = MemoryFileIO.key(ticker);
            for (var e : cache.values()) {
                if (MemoryFileIO.key(e.ticker()).equals(k) && !e.pending()
                    && visible(e, today)) {
                    entry = e;
                    break;
                }
            }
            if (entry == null) return "";
            // Cross-style fallback with tag
            String styleTag = entry.investStyle() != null
                ? " (投资风格: " + entry.investStyle() + ")" : "";
            return formatEntry(entry, styleTag + staleNote(entry));
        }
        if (entry == null) return "";

        if (entry.pending()) {
            return "上次决策 (" + entry.date() + "): **" + entry.decision()
                + "** (置信度 " + entry.confidence() + "%) — 结果尚未揭晓\n";
        }
        return formatEntry(entry, staleNote(entry));
    }

    /**
     * 失效标注（进 prompt 的一行提醒）。
     *
     * <p>**不删条目**：口径变了不代表经验没价值 —— 它仍是"当时那套口径下的结论"。
     * 但不能让模型把它当成"与本次同类可比"的历史。
     */
    private static String staleNote(PastEntry entry) {
        String why = staleReason(entry);
        return why.isEmpty() ? "" : "\n⚠️ 口径提示: " + why;
    }

    private String formatEntry(PastEntry entry, String tag) {
        return """
        **Lessons from prior decisions and outcomes:**%s
        上次分析 %s (%s): **%s** (置信度 %d%%)
        实际收益: %s | Alpha: %s | 持仓: %s
        反思: %s

        请结合上次的经验教训做出本次决策。
        """.formatted(esc(tag), entry.ticker(), entry.date(), entry.decision(), entry.confidence(),
            esc(entry.rawReturn()), esc(entry.alphaReturn()), esc(entry.holdingDays()),
            esc(entry.reflection() != null ? entry.reflection() : "无"));
    }

    /** Get past context with cross-ticker lessons. Same-ticker (up to 3) + cross-ticker (up to 3). */
    public String getPastContextFull(String ticker) {
        return getPastContextFull(ticker, null);
    }

    /** Get past context filtered by investStyle. Same-style primary, cross-style tagged. */
    public String getPastContextFull(String ticker, String investStyle) {
        var allEntries = loadAllEntries();
        if (allEntries.isEmpty()) return "";

        // Four-way split
        var sameTickerSameStyle = new ArrayList<PastEntry>();
        var sameTickerDiffStyle = new ArrayList<PastEntry>();
        var crossTickerSameStyle = new ArrayList<PastEntry>();
        var crossTickerDiffStyle = new ArrayList<PastEntry>();
        String k = MemoryFileIO.key(ticker);

        var todayFull = today();
        for (var e : allEntries) {
            if (e.pending() || !visible(e, todayFull)) continue;
            boolean sameTicker = MemoryFileIO.key(e.ticker()).equals(k);
            boolean sameStyle = investStyle != null && investStyle.equals(e.investStyle());
            if (sameTicker && sameStyle) sameTickerSameStyle.add(e);
            else if (sameTicker) sameTickerDiffStyle.add(e);
            else if (sameStyle) crossTickerSameStyle.add(e);
            else crossTickerDiffStyle.add(e);
        }

        // Reverse: most recent first
        sameTickerSameStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));
        sameTickerDiffStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));
        crossTickerSameStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));
        crossTickerDiffStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));

        StringBuilder sb = new StringBuilder();
        if (!sameTickerSameStyle.isEmpty()) {
            sb.append("**Prior analyses of ").append(ticker).append(" (same style, most recent first):**\n");
            for (int i = 0; i < Math.min(sameTickerSameStyle.size(), 3); i++)
                sb.append(formatFull(sameTickerSameStyle.get(i))).append("\n");
        }
        if (!sameTickerDiffStyle.isEmpty()) {
            sb.append("**Prior analyses of ").append(ticker).append(" (different style):**\n");
            for (int i = 0; i < Math.min(sameTickerDiffStyle.size(), 2); i++)
                sb.append(formatFullWithStyle(sameTickerDiffStyle.get(i))).append("\n");
        }
        if (!crossTickerSameStyle.isEmpty()) {
            sb.append("**Cross-ticker lessons (same style):**\n");
            for (int i = 0; i < Math.min(crossTickerSameStyle.size(), 2); i++)
                sb.append(formatReflectionOnly(crossTickerSameStyle.get(i))).append("\n");
        }
        if (!crossTickerDiffStyle.isEmpty()) {
            sb.append("**Cross-ticker lessons (different style):**\n");
            for (int i = 0; i < Math.min(crossTickerDiffStyle.size(), 1); i++)
                sb.append(formatReflectionOnly(crossTickerDiffStyle.get(i))).append("\n");
        }
        return sb.toString();
    }

    /**
     * Get the previous diagnosis report for a specific analyst role.
     * Returns formatted context with what the analyst predicted and what actually happened.
     * Analyst memory is NOT filtered by investStyle (analysts are style-agnostic).
     * Now includes invest style annotation for context.
     */
    public String getAnalystContextForPrompt(String ticker, String role) {
        // Find most recent resolved entry across all invest styles
        String k = MemoryFileIO.key(ticker);
        PastEntry best = null;
        var todayAnalyst = today();
        for (var e : cache.values()) {
            if (!MemoryFileIO.key(e.ticker()).equals(k) || e.pending()) continue;
            if (!visible(e, todayAnalyst)) continue;
            if (best == null || cmpDateDesc(e.date(), best.date()) > 0) best = e;
        }
        if (best == null || best.reportsJson() == null) return "";

        try {
            var reports = JsonUtils.parseArray(best.reportsJson());
            if (reports == null) return "";
            for (int i = 0; i < reports.size(); i++) {
                var r = reports.getObject(i);
                if (r == null) continue;
                if (!role.equals(r.getString("role"))) continue;
                String summary = r.getString("summary");
                String sentiment = r.getString("sentiment");
                String rawRet = best.rawReturn() != null ? best.rawReturn() : "未知";
                String summaryPreview = summary != null && summary.length() > 120
                    ? summary.substring(0, 120) + "..." : summary;
                String styleNote = best.investStyle() != null
                    ? " (当时投资风格: " + best.investStyle() + ")"
                    : "";
                return String.format("""
                    【你上次的分析回顾】%s
                    上次分析 %s (%s):
                    判断: %s
                    情绪: %s
                    实际收益: %s
                    反思: %s
                    请参考上次的判断结果, 做本次分析时保持一致性或修正错误。
                    """.stripIndent(),
                    esc(styleNote), ticker, best.date(),
                    esc(summaryPreview != null ? summaryPreview : "无"),
                    esc(sentiment != null ? sentiment : "neutral"),
                    esc(rawRet),
                    esc(best.reflection() != null ? best.reflection() : "无"));
            }
        } catch (Exception e) {
            LOG.debug("Failed to parse analyst reports for {} {}: {}", ticker, role, e.getMessage());
        }
        return "";
    }

    /** Get the last resolved reflection for a ticker+investStyle (for self-assessment continuity). */
    public String getLastReflection(String ticker) {
        return lastReflections.get(MemoryFileIO.key(ticker));
    }

    /** Get the last resolved reflection for a specific investStyle. */
    public String getLastReflection(String ticker, String investStyle) {
        return lastReflections.get(MemoryFileIO.key(ticker, investStyle));
    }

    /** Escape % in LLM-generated text to prevent String.format() from choking. */
    private static String esc(Object s) {
        return s != null ? s.toString().replace("%", "%%") : "";
    }

    private String formatFull(PastEntry e) {
        return String.format("[%s | %s | %s | %s | %s | %s | %s]\n决策: %s\n反思: %s",
            e.date(), e.ticker(), e.investStyle() != null ? e.investStyle() : "-",
            e.decision(), esc(e.rawReturn() != null ? e.rawReturn() : "pending"),
            esc(e.alphaReturn() != null ? e.alphaReturn() : "-"),
            esc(e.holdingDays() != null ? e.holdingDays() : "-"),
            esc(e.reasoning() != null && e.reasoning().length() > 200
                ? e.reasoning().substring(0, 200) + "..." : e.reasoning()),
            esc(e.reflection() != null ? e.reflection() : "无"));
    }

    private String formatFullWithStyle(PastEntry e) {
        String tag = e.investStyle() != null
            ? " [投资风格: " + e.investStyle() + "]"
            : "";
        return String.format("[%s | %s%s | %s | %s | %s | %s]\n决策: %s\n反思: %s",
            e.date(), e.ticker(), tag,
            e.decision(), esc(e.rawReturn() != null ? e.rawReturn() : "pending"),
            esc(e.alphaReturn() != null ? e.alphaReturn() : "-"),
            esc(e.holdingDays() != null ? e.holdingDays() : "-"),
            esc(e.reasoning() != null && e.reasoning().length() > 200
                ? e.reasoning().substring(0, 200) + "..." : e.reasoning()),
            esc(e.reflection() != null ? e.reflection() : "无"));
    }

    private String formatReflectionOnly(PastEntry e) {
        String tag = String.format("[%s | %s | %s | %s | %s]",
            e.date(), e.ticker(), e.decision(),
            esc(e.rawReturn() != null ? e.rawReturn() : "pending"),
            esc(e.investStyle() != null ? e.investStyle() : "-"));
        if (e.reflection() != null) return tag + "\n" + e.reflection();
        String preview = e.reasoning() != null ? e.reasoning() : "";
        return tag + "\n" + (preview.length() > 200 ? preview.substring(0, 200) + "..." : preview);
    }

    private List<PastEntry> loadAllEntries() {
        return new ArrayList<>(cache.values());
    }

    // ═══════════════════════════════════════════════════════════════
    // API queries
    // ═══════════════════════════════════════════════════════════════

    /** List all entries (copy of current cache). Thread-safe. */
    public List<PastEntry> listEntries() {
        return List.copyOf(new ArrayList<>(cache.values()));
    }

    /** List all entries for a ticker across all invest styles. */
    public List<PastEntry> listEntries(String ticker) {
        String k = MemoryFileIO.key(ticker);
        return cache.values().stream()
            .filter(e -> MemoryFileIO.key(e.ticker()).equals(k))
            .toList();
    }

    /** Get a single entry by ticker (returns any style match). */
    public PastEntry getEntry(String ticker) {
        return getEntry(ticker, null);
    }

    /** Get a single entry by ticker + investStyle. */
    public PastEntry getEntry(String ticker, String investStyle) {
        if (investStyle != null) {
            var e = cache.get(MemoryFileIO.key(ticker, investStyle));
            if (e != null) return e;
        }
        // Fallback: any entry for this ticker
        String k = MemoryFileIO.key(ticker);
        for (var e : cache.values()) {
            if (MemoryFileIO.key(e.ticker()).equals(k)) return e;
        }
        return null;
    }

    /** Delete an entry by ticker. Returns true if existed and deleted. */
    public boolean deleteEntry(String ticker) {
        return deleteEntry(ticker, null);
    }

    /** Delete an entry by ticker + investStyle. */
    public boolean deleteEntry(String ticker, String investStyle) {
        String removalKey;
        PastEntry removed;
        if (investStyle != null) {
            removalKey = MemoryFileIO.key(ticker, investStyle);
            removed = cache.remove(removalKey);
            if (removed != null) {
                io.deleteFile(removed.ticker(), removed.investStyle());
                lastReflections.remove(removalKey);
                io.saveLastReflections();
            }
            return removed != null;
        } else {
            // Delete all entries for this ticker
            String k = MemoryFileIO.key(ticker);
            boolean any = false;
            var iter = cache.entrySet().iterator();
            while (iter.hasNext()) {
                var e = iter.next();
                if (MemoryFileIO.key(e.getValue().ticker()).equals(k)) {
                    iter.remove();
                    io.deleteFile(e.getValue().ticker(), e.getValue().investStyle());
                    lastReflections.remove(e.getKey());
                    any = true;
                }
            }
            if (any) io.saveLastReflections();
            return any;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Confidence calibration
    // ═══════════════════════════════════════════════════════════════

    /**
     * Compute historical accuracy statistics for a ticker from resolved entries.
     */
    public Map<String, Object> accuracyStats(String ticker) {
        return accuracyStats(ticker, null);
    }

    /** Compute accuracy stats filtered by investStyle. */
    public Map<String, Object> accuracyStats(String ticker, String investStyle) {
        String k = MemoryFileIO.key(ticker);
        int wins = 0, losses = 0, total = 0, confSum = 0;
        var todayStats = today();
        for (var e : cache.values()) {
            if (!MemoryFileIO.key(e.ticker()).equals(k) || e.pending()) continue;
            // 过期 / 口径失效都不进校准：校准回答的是"**现在这一版**判断可不可信"
            if (!countable(e, todayStats)) continue;
            if (investStyle != null && !investStyle.equals(e.investStyle())) continue;
            total++;
            confSum += e.confidence();
            if (e.rawReturn() != null) {
                double ret = parseReturn(e.rawReturn());
                boolean isBuy = "BUY".equals(e.decision()) || "OVERWEIGHT".equals(e.decision());
                boolean isSell = "SELL".equals(e.decision()) || "UNDERWEIGHT".equals(e.decision());
                if ((isBuy && ret > 0) || (isSell && ret < 0) || "HOLD".equals(e.decision()))
                    wins++;
                else
                    losses++;
            }
        }
        double rate = total > 0 ? (double) wins / total : 0;
        double avgConf = total > 0 ? (double) confSum / total : 0;
        double calError = total > 0 ? Math.abs(rate - avgConf / 100.0) : 0;
        return Map.of(
            "wins", wins, "losses", losses, "total", total,
            "accuracyRate", String.format("%.0f%%", rate * 100),
            "avgConfidence", String.format("%.0f%%", avgConf),
            "calibrationError", String.format("%.0f%%", calError * 100));
    }

    /** Build calibration context string for PM prompt injection. */
    public String getCalibrationContext(String ticker) {
        return getCalibrationContext(ticker, null);
    }

    /** Build calibration context filtered by investStyle. */
    public String getCalibrationContext(String ticker, String investStyle) {
        var stats = accuracyStats(ticker, investStyle);
        int total = (int) stats.get("total");
        if (total == 0) return "";
        String scope = investStyle != null
            ? " (投资风格: " + investStyle + ")"
            : "";
        return String.format("""
            历史决策校准%s (积累 %d 次):
            准确率: %s | 平均置信度: %s | 校准误差: %s
            在过往 %d 次决策中, 实际区间收益为正的比例为 %s。
            请根据这一历史记录调整本次置信度, 避免过度自信或不足。
            """,
            scope, total, stats.get("accuracyRate"), stats.get("avgConfidence"),
            stats.get("calibrationError"), total, stats.get("accuracyRate"));
    }

    /** Null-safe descending date comparator for sort(). */
    private static int cmpDateDesc(String a, String b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }

    private static double parseReturn(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            return Double.parseDouble(raw.replace("%", "").replace("+", ""));
        } catch (NumberFormatException e) { return 0; }
    }

}
