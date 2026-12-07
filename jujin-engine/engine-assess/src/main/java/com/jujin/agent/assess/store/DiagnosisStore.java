package com.jujin.agent.assess.store;

import com.jujin.agent.storage.port.SentimentStance;
import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * JSONL storage for diagnosis history with per-stock partitioning + style-based index.
 *
 * <h3>Layout</h3>
 * <pre>
 * diagnosis/
 * ├── history/{MARKET}_{CODE}.jsonl   # Per-stock chronological diagnoses (all styles)
 * └── index/{MARKET}_{STYLE}.jsonl    # Per-style lightweight index (cross-stock queries)
 * </pre>
 *
 * <h3>Write pattern (both files appended atomically — order ensures recoverability)</h3>
 * <ol>
 *   <li>{@code history/{market}_{code}.jsonl} — full entry with reasoning</li>
 *   <li>{@code index/{market}_{style}.jsonl} — minimal entry for cross-stock queries</li>
 * </ol>
 *
 * <p>Reading a specific stock's history {@code → O(n)} where n is that stock's entries.
 * Reading all diagnoses for a style {@code → O(m)} where m is total index entries.
 *
 * <p>前身是单文件存储和"每市场每风格一个文件"的混装做法，两者都已退役。
 * 类名里不再带版本号：存储格式的版本走 {@link StoreFormat}（有独立字段），
 * 类名带 V2 只会在 V1 消失后变成一个没人能回答的问题。
 */
public final class DiagnosisStore implements DiagnosisStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisStore.class);

    /** 历史条目格式版本 — 记录字段语义变更时递增（见 {@link StoreFormat}）。 */
    public static final int HISTORY_FORMAT_VERSION = 1;

    /** 风格索引条目格式版本。 */
    public static final int INDEX_FORMAT_VERSION = 1;

    private static final String HISTORY_KIND = "diagnosis-history";
    private static final String INDEX_KIND = "diagnosis-index";

    /** 私有根 —— 历史/索引按账户落在 {@code accounts/<id>/diagnosis/…} 下。 */
    private final Path home;
    /** 取"今天"的唯一来源（缓存命中判断与 asOf 兜底都从这里取，测试可注入）。 */
    private final java.time.Clock clock;


    /** 归因账本（可空：无 DB 的场景 —— CLI 工具/单测 —— 只跳过账本写入）。 */
    private final com.jujin.agent.ledger.AttributionStorePort attribution;

    /** 无归因存储的便捷构造（工具/单测）：账本写入被跳过，其余行为不变。 */
    public DiagnosisStore(Path baseDir) {
        this(baseDir, null, java.time.Clock.systemDefaultZone());
    }

    public DiagnosisStore(@Inject("homeDir") Path baseDir,
                            @Inject com.jujin.agent.ledger.AttributionStorePort attribution,
                            java.time.Clock clock) {
        this.attribution = attribution;
        this.clock = clock;
        this.home = baseDir;
        // 旧数据（全局 history/index）搬进 local 账户；失败不影响新位置使用
        migrateLegacyToLocal();
    }

    // ═══════════════════════════════════════════════════════════════
    // Path helpers
    // ═══════════════════════════════════════════════════════════════

    Path historyFile(String accountId, Market market, String code) {
        return accountDir(StoragePaths.accountDiagnosisHistory(accountId))
            .resolve(market.name() + "_" + code + ".jsonl");
    }

    private Path indexFile(String accountId, Market market, String investStyle) {
        return accountDir(StoragePaths.accountDiagnosisIndex(accountId))
            .resolve(market.name() + "_" + investStyle + ".jsonl");
    }

    /** 账户目录（按需创建）—— 写路径上第一次落地时才建，读路径不产生空目录。 */
    private Path accountDir(String relative) {
        Path dir = home.resolve(relative);
        try { Files.createDirectories(dir); } catch (java.io.IOException ignored) {}
        return dir;
    }

    /**
     * 旧数据（全局 {@code store/diagnosis/{history,index}}）搬进 local 账户，只做一次。
     *
     * <p>与诊断记忆同一口径（{@code DiagnosisMemories.LEGACY_ACCOUNT}）：旧数据没有账户信息，
     * 机器级迁移只能选一个确定答案，选单用户安装的默认账户。目标已有数据就不动。
     */
    private void migrateLegacyToLocal() {
        moveTree(home.resolve(StoragePaths.STORE_DIAGNOSIS_HISTORY),
            home.resolve(StoragePaths.accountDiagnosisHistory(DiagnosisMemories.LEGACY_ACCOUNT)));
        moveTree(home.resolve(StoragePaths.STORE_DIAGNOSIS_INDEX),
            home.resolve(StoragePaths.accountDiagnosisIndex(DiagnosisMemories.LEGACY_ACCOUNT)));
    }

    private static void moveTree(Path legacy, Path target) {
        if (!Files.isDirectory(legacy)) return;
        try {
            if (Files.isDirectory(target) && Files.list(target).findAny().isPresent()) {
                LOG.info("[diagnosis] {} 已有账户数据，跳过旧数据迁移（旧目录保留：{}）", target, legacy);
                return;
            }
            Files.createDirectories(target);
            int moved = 0;
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    Path dest = target.resolve(f.getFileName());
                    if (Files.exists(dest)) continue;
                    Files.move(f, dest);
                    moved++;
                }
            }
            LOG.info("[diagnosis] 旧数据迁移 {} 个文件：{} → {}", moved, legacy, target);
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (java.io.IOException e) {
            LOG.warn("[diagnosis] 旧数据迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Save
    // ═══════════════════════════════════════════════════════════════

    /** Save diagnosis result with investStyle and optional fingerprint. */
    /** 实例锁：查重-追加是一段读改写，多并发同票保存曾交错重复/撕裂多 KB 行。 */
    private final Object saveLock = new Object();

    /**
     * 写一条决策账本。
     *
     * <p>{@code diagnosis_id} 用"市场:标的:风格:日期"稳定拼法 —— 同一天同风格重跑
     * 覆盖同一行，账本里不留重复（账本是用来统计准确率的，重复行会带偏统计）。
     * 无 {@code AttributionPort}（工具/单测）时静默跳过。
     */
    /**
     * 累计失效条件的**种类**（不存内容）。
     *
     * <p>目的只有一个：回答"这些条件里有多少是机器可自动判定的" ——
     * `price_below`/`price_above`/`metric` 带数值，可直接比对；
     * `event` 需要语义判断。这个比例决定后续该建**静态预警**还是**让 agent 定期复查**。
     *
     * <p>现在只建机制、不建消费方：先靠真实使用攒够样本再决策。
     */
    private void recordInvalidationKinds(String accountId, DiagnosisResult result) {
        if (attribution == null || !result.hasInvalidation()) return;
        try {
            attribution.recordInvalidationKinds(accountId, result.invalidation());
        } catch (RuntimeException e) {
            LOG.debug("失效条件计数跳过: {}", e.getMessage());
        }
    }

    private void recordDecisionLedger(String accountId, DiagnosisResult result, Market market,
                                      String style) {
        if (attribution == null) return;
        try {
            String asOf = result.date() != null ? result.date() : java.time.LocalDate.now(clock).toString();
            java.time.LocalDate date = java.time.LocalDate.parse(
                asOf.length() > 10 ? asOf.substring(0, 10) : asOf);
            String id = market.name() + ":" + result.ticker() + ":" + style + ":" + date;
            var quality = com.jujin.agent.assess.core.DecisionQuality.of(result);
            attribution.recordDecision(accountId, id, new com.jujin.agent.storage.port.Decision(
                date,
                market.name(),
                result.ticker(),
                style,
                style,                       // strategy 暂与 style 同源（策略由风格决定）
                result.decision() != null ? result.decision().name() : "HOLD",
                result.position() != null ? result.position().intValue() : 0,
                result.confidence() != null ? result.confidence().doubleValue() : null),
                "diagnosis", quality.quality(), quality.coverage(), quality.reason());
            recordRoleOpinions(accountId, id, result, market, date);
        } catch (RuntimeException e) {
            // 账本写入失败不得影响诊断落库
            LOG.debug("decision_ledger 记录失败: {}", e.getMessage());
        }
    }

    /**
     * 各分析师的观点落库（与账本同一个 `diagnosis_id`）。
     *
     * <p>为什么必须落库：角色观点原来只存在 `DiagnosisMemory` 的 `reportsJson` 里，
     * 那是**滚动子集**（超上限/过期就 rotate 掉）→ "技术面准不准"永远算不出来。
     */
    private void recordRoleOpinions(String accountId, String diagnosisId,
                                    DiagnosisResult result, Market market,
                                    java.time.LocalDate date) {
        if (result.analystReports() == null || result.analystReports().isEmpty()) return;
        for (var r : result.analystReports()) {
            if (r == null || r.role() == null) continue;
            try {
                attribution.recordRoleOpinions(accountId, diagnosisId,
                    new com.jujin.agent.storage.port.RoleOpinion(
                        date, market.name(), result.ticker(), r.role(),
                        SentimentStance.normalize(r.sentiment()), r.summary()));
            } catch (RuntimeException e) {
                LOG.debug("role_verdict 记录跳过 {}: {}", r.role(), e.getMessage());
            }
        }
    }

    /** 把各种情绪词归一成三档（判责只需要方向）。 */

    /**
     * 落库诊断结果（含决策账本）。
     *
     * <p>**accountId 必填**：账本是账户私有数据。原来是 `save(result, market, …)`，
     * 隐含"只有一个账户"，多账户下会把 A 的判断记到 B 的账上 —— 且不会报错。
     */
    public void save(String accountId, DiagnosisResult result, Market market,
                     String investStyle, String fingerprint) {
        String style = investStyle != null && !investStyle.isBlank() ? investStyle : "value";
        String code = result.ticker();

        synchronized (saveLock) {
            // Skip if last history entry for this stock has the same date+style+fingerprint
            Path histFile = historyFile(accountId, market, code);
            if (lastHistoryEntryMatches(histFile, code, result.date(), style, fingerprint)) {
                return;
            }
            // 决策账本：与"诊断落库"同点写入，且落在幂等闸之后 —— 重跑不重复记账
            recordDecisionLedger(accountId, result, market, style);
            // 失效条件种类累计：回答"这些条件里有多少是机器可自动判定的"。
            // 放在同一处（幂等闸之后）→ 同一份结果只记一次。
            recordInvalidationKinds(accountId, result);

            // 1. Per-stock history entry (full)
            var full = serializeFull(result, style, fingerprint);
            appendLine(histFile, HISTORY_KIND, HISTORY_FORMAT_VERSION, JsonUtils.toJson(full));

            // 2. Style index entry (minimal)
            var idx = serializeIndex(result, style, fingerprint);
            appendLine(indexFile(accountId, market, style), INDEX_KIND, INDEX_FORMAT_VERSION, JsonUtils.toJson(idx));
        }
    }

    /**
     * Check if the last history entry matches the given code+date+style+fingerprint.
     * Prevents duplicate entries from repeated diagnoses on the same day for the same stock.
     * When a new fingerprint is provided and differs from the cached one, the data has
     * changed — allow the save so the cache fingerprint stays current.
     */
    private boolean lastHistoryEntryMatches(Path file, String code, String date, String style,
                                            String fingerprint) {
        if (!Files.exists(file)) return false;
        try {
            var lines = Files.readAllLines(file);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                // Must match code, date, and style
                if (!code.equals(obj.getString("code"))
                    || !date.equals(obj.getString("date"))
                    || !style.equals(obj.getString("investStyle"))) {
                    return false;
                }
                // Same date+style, but new fingerprint means underlying data changed
                // (K-line/news/sector) — must save to refresh the cached fingerprint.
                if (fingerprint != null) {
                    String cachedFp = obj.getString("_fingerprint");
                    if (cachedFp != null && !cachedFp.equals(fingerprint)) {
                        return false;
                    }
                }
                return true;
            }
        } catch (IOException ignored) {}
        return false;
    }

    /** Save with fingerprint (convenience, ensures non-null style). */
    public void save(String accountId, DiagnosisResult result, Market market, String investStyle) {
        save(accountId, result, market, investStyle, null);
    }

    /** Save with default investStyle (backward compatible). */
    public void save(String accountId, DiagnosisResult result, Market market) {
        save(accountId, result, market, "value", null);
    }

    private void appendLine(Path file, String kind, int version, String line) {
        try {
            StoreFormat.writeMetaIfAbsent(file, kind, version);
            Files.writeString(file, line + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.error("Failed to append to {}: {}", file.getFileName(), e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Serialization
    // ═══════════════════════════════════════════════════════════════

    /** Full serialization for history files — includes reasoning. */
    public static Map<String, Object> serializeFull(DiagnosisResult r, String investStyle, String fingerprint) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("calibratedConfidence", r.calibratedConfidence() != null
            ? r.calibratedConfidence().intValue() : 0);
        m.put("calibrationApplied", r.calibrationApplied());
        m.put("calibrationSamples", r.calibrationSamples());
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("timestamp", Instant.now().toString());
        if (fingerprint != null) {
            m.put("_fingerprint", fingerprint);
        }
        // Analyst reports for per-role memory (serialized as JSON string)
        if (r.analystReports() != null && !r.analystReports().isEmpty()) {
            var reports = r.analystReports().stream()
                .map(ar -> {
                    var rm = new LinkedHashMap<String, Object>();
                    rm.put("role", ar.role());
                    rm.put("summary", ar.summary());
                    rm.put("sentiment", ar.sentiment());
                    rm.put("confidence", ar.confidence());
                    return rm;
                })
                .toList();
            m.put("analystReports", JsonUtils.toJson(reports));
        }
        // 完整结果字段（缓存命中时前端展示需要）
        if (r.debateSummary() != null) m.put("debateSummary", r.debateSummary());
        if (r.investmentPlan() != null) m.put("investmentPlan", r.investmentPlan());
        if (r.tradingPlan() != null) m.put("tradingPlan", r.tradingPlan());
        if (r.riskDebateSummary() != null) m.put("riskDebateSummary", r.riskDebateSummary());
        if (r.risk() != null && !r.risk().isBlank()) m.put("risk", r.risk());
        if (r.exitPlan() != null && !r.exitPlan().isBlank()) m.put("exitPlan", r.exitPlan());
        if (r.stockholdersPlan() != null && !r.stockholdersPlan().isBlank()) m.put("stockholdersPlan", r.stockholdersPlan());
        // 失效条件与降级标记 —— 必须落历史：条件文本若只在结果里，出了这次请求就没了，
        // 后续想统计"哪些条件可自动化"、想复盘"当时说什么条件下我会认错"都无从查起
        if (r.hasInvalidation()) m.put("invalidation", r.invalidation());
        if (r.degraded()) {
            m.put("degraded", true);
            if (r.degradedReason() != null && !r.degradedReason().isBlank()) {
                m.put("degradedReason", r.degradedReason());
            }
        }
        return m;
    }

    /** Minimal serialization for index files — key decision fields only. */
    public static Map<String, Object> serializeIndex(DiagnosisResult r, String investStyle, String fingerprint) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("calibratedConfidence", r.calibratedConfidence() != null
            ? r.calibratedConfidence().intValue() : 0);
        m.put("calibrationApplied", r.calibrationApplied());
        m.put("calibrationSamples", r.calibrationSamples());
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("timestamp", Instant.now().toString());
        if (fingerprint != null) {
            m.put("_fingerprint", fingerprint);
        }
        return m;
    }

    /** Parse a JSONL line into a Map. */
    public static Map<String, Object> parseEntry(JsonObject obj) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", obj.getString("code"));
        m.put("name", obj.getString("name"));
        m.put("date", obj.getString("date"));
        m.put("decision", obj.getString("decision"));
        m.put("confidence", obj.getInt("confidence"));
        Integer calibrated = obj.getInt("calibratedConfidence");
        m.put("calibratedConfidence", calibrated != null
            ? calibrated : obj.getInt("confidence"));
        Object applied = obj.get("calibrationApplied");
        m.put("calibrationApplied", applied != null ? applied : false);
        Integer samples = obj.getInt("calibrationSamples");
        m.put("calibrationSamples", samples != null ? samples : 0);
        m.put("position", obj.getInt("position"));
        m.put("reasoning", obj.getString("reasoning"));
        m.put("investStyle", obj.getString("investStyle"));
        m.put("timestamp", obj.getString("timestamp"));
        Object degraded = obj.get("degraded");
        if (degraded != null) m.put("degraded", degraded);
        String degradedReason = obj.getString("degradedReason");
        if (degradedReason != null && !degradedReason.isBlank()) {
            m.put("degradedReason", degradedReason);
        }
        // Preserve fingerprint for cache-hit detection (findCached)
        String fp = obj.getString("_fingerprint");
        if (fp != null) {
            m.put("_fingerprint", fp);
        }
        // 完整结果字段（与 serializeFull 对应；缓存命中时 isCompleteCache 校验需要）
        String ar = obj.getString("analystReports");
        if (ar != null) m.put("analystReports", ar);
        String ds = obj.getString("debateSummary");
        if (ds != null) m.put("debateSummary", ds);
        String ip = obj.getString("investmentPlan");
        if (ip != null) m.put("investmentPlan", ip);
        String tp = obj.getString("tradingPlan");
        if (tp != null) m.put("tradingPlan", tp);
        String rds = obj.getString("riskDebateSummary");
        if (rds != null) m.put("riskDebateSummary", rds);
        String risk = obj.getString("risk");
        if (risk != null) m.put("risk", risk);
        String ep = obj.getString("exitPlan");
        if (ep != null) m.put("exitPlan", ep);
        String sp = obj.getString("stockholdersPlan");
        if (sp != null) m.put("stockholdersPlan", sp);
        return m;
    }

    /** Read all lines from a JSONL file (newest last). Returns empty list if missing. */
    private List<String> readLines(Path file) {
        if (!Files.exists(file)) return List.of();
        try {
            var lines = StoreFormat.stripMeta(Files.readAllLines(file));
            // Validate each line is parseable JSON; log corruption once per file
            boolean warned = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                if (!line.startsWith("{")) {
                    if (!warned) {
                        LOG.warn("Corrupted JSONL entry at {} line {}: does not start with '{{'",
                            file.getFileName(), i + 1);
                        warned = true;
                    }
                    lines.set(i, ""); // mark for filtering
                }
            }
            if (warned) {
                lines.removeIf(String::isBlank);
            }
            return lines;
        } catch (IOException e) {
            LOG.warn("Failed to read {}: {}", file.getFileName(), e.getMessage());
            return List.of();
        }
    }


    // ═══════════════════════════════════════════════════════════════
    // Query: per-stock (from history)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Load the latest diagnosis for a specific stock and style.
     * Scans the per-stock history file from the end.
     */
    public Optional<Map<String, Object>> loadLatest(String accountId, String code, Market market, String investStyle) {
        Path file = historyFile(accountId, market, code);
        var lines = readLines(file);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String style = obj.getString("investStyle");
                if (investStyle == null || investStyle.equals(style)) {
                    return Optional.of(parseEntry(obj));
                }
            } catch (Exception e) {
                LOG.warn("Failed to parse line in {}: {}", file.getFileName(), e.getMessage());
            }
        }
        return Optional.empty();
    }

    /** StockIdentity overload. */
    public Optional<Map<String, Object>> loadLatest(String accountId, StockIdentity stock,
                                                    String investStyle) {
        return loadLatest(accountId, stock.code(), stock.market(), investStyle);
    }

    /**
     * Check if a diagnosis exists for today with matching fingerprint.
     * Returns cached result if both date and fingerprint match.
     */
    public Optional<Map<String, Object>> findCached(String accountId, String code, Market market,
                                                     String investStyle, String fingerprint) {
        String today = LocalDate.now(clock).format(DateTimeFormatter.ISO_DATE);
        Optional<Map<String, Object>> latest = loadLatest(accountId, code, market, investStyle);
        if (latest.isEmpty()) return Optional.empty();
        Map<String, Object> entry = latest.get();
        if (!today.equals(entry.get("date"))) return Optional.empty();
        String cachedFp = (String) entry.get("_fingerprint");
        if (cachedFp != null && cachedFp.equals(fingerprint)) {
            return latest;
        }
        return Optional.empty();
    }

    /**
     * Check if a diagnosis exists for today.
     */
    public boolean existsToday(String accountId, String code, Market market, String investStyle) {
        String today = LocalDate.now(clock).format(DateTimeFormatter.ISO_DATE);
        return loadLatest(accountId, code, market, investStyle)
            .map(e -> today.equals(e.get("date")))
            .orElse(false);
    }

    /**
     * Load recent diagnoses for a specific stock, most recent first.
     */
    public List<Map<String, Object>> loadRecent(String accountId, String code, Market market,
                                                String investStyle, int limit) {
        Path file = historyFile(accountId, market, code);
        var lines = readLines(file);
        var results = new ArrayList<Map<String, Object>>();
        for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String style = obj.getString("investStyle");
                if (investStyle == null || investStyle.equals(style)) {
                    results.add(parseEntry(obj));
                }
            } catch (Exception e) {
                LOG.warn("Failed to parse line in {}: {}", file.getFileName(), e.getMessage());
            }
        }
        return results;
    }

    public List<Map<String, Object>> loadRecent(String accountId, String code, Market market, int limit) {
        return loadRecent(accountId, code, market, null, limit);
    }

    // ═══════════════════════════════════════════════════════════════
    // Query: by style (from index)
    // ═══════════════════════════════════════════════════════════════




    // ═══════════════════════════════════════════════════════════════
    // V1 compatibility — scan across all style indexes
    // ═══════════════════════════════════════════════════════════════

    /** Query diagnosis history for a stock (scans across all styles, most recent first). */
    public List<Map<String, Object>> query(String accountId, String code, int limit) {
        if (limit <= 0) limit = 10;
        var results = new ArrayList<Map<String, Object>>();

        // Try per-stock history first (fast path)
        for (Market m : Market.values()) {
            Path file = historyFile(accountId, m, code);
            var lines = readLines(file);
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj != null) {
                        results.add(parseEntry(obj));
                    }
                } catch (Exception e) {
                    LOG.debug("Failed to parse history entry in {}: {}", file.getFileName(), e.getMessage());
                }
            }
            if (results.size() >= limit) break;
        }

        results.sort(Comparator.comparing(
            (Map<String, Object> m) -> (String) m.getOrDefault("timestamp", ""),
            Comparator.reverseOrder()));

        int keep = Math.min(results.size(), limit);
        return keep > 0 ? results.subList(0, keep) : List.of();
    }

    /** Query diagnoses across all styles by date range. */
    public List<Map<String, Object>> queryRange(String accountId, LocalDate from, LocalDate to, int limit) {
        var results = new ArrayList<Map<String, Object>>();

        // Scan all index files for the date range
        Path indexDir = home.resolve(StoragePaths.accountDiagnosisIndex(accountId));
        if (!Files.isDirectory(indexDir)) return List.of();
        try (var files = Files.list(indexDir)) {
            files.filter(f -> f.toString().endsWith(".jsonl")).forEach(f -> {
                if (results.size() >= limit) return;
                var lines = readLines(f);
                for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                    String line = lines.get(i).strip();
                    if (line.isBlank()) continue;
                    try {
                        JsonObject obj = JsonUtils.parseObject(line);
                        if (obj == null) continue;
                        LocalDate d = LocalDate.parse(obj.getString("date"));
                        if (!d.isBefore(from) && !d.isAfter(to)) {
                            results.add(parseEntry(obj));
                        }
                    } catch (Exception e) {
                        LOG.debug("Failed to parse entry in {}: {}", f.getFileName(), e.getMessage());
                    }
                }
            });
        } catch (IOException e) {
            LOG.warn("Failed to list index dir: {}", e.getMessage());
        }

        results.sort(Comparator.comparing(
            (Map<String, Object> m) -> (String) m.getOrDefault("timestamp", ""),
            Comparator.reverseOrder()));

        int keep = Math.min(results.size(), limit);
        return keep > 0 ? results.subList(0, keep) : List.of();
    }
}
