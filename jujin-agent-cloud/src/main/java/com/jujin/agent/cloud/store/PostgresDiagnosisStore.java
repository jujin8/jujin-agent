package com.jujin.agent.cloud.store;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.store.DiagnosisStore;
import com.jujin.agent.assess.store.DiagnosisStorePort;
import com.jujin.agent.ledger.AttributionStorePort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 诊断历史/索引的 Postgres 实现；序列化与查询投影复用 DiagnosisStore 的静态规则。 */
public final class PostgresDiagnosisStore implements DiagnosisStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresDiagnosisStore.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_DATE;

    private final Database db;
    private final AttributionStorePort attribution;
    private final Clock clock;

    public PostgresDiagnosisStore(CloudDatabase database, AttributionStorePort attribution, Clock clock) {
        this.db = database.db();
        this.attribution = attribution;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    @Override
    public void save(String accountId, DiagnosisResult result, Market market,
                     String investStyle, String fingerprint) {
        String style = investStyle == null || investStyle.isBlank() ? "value" : investStyle;
        var latest = latestRow(accountId, market.name(), result.ticker(), style);
        if (latest != null && result.date().equals(latest.get("date"))
                && (fingerprint == null || fingerprint.equals(latest.get("_fingerprint")))) {
            return;
        }
        recordSideEffects(accountId, result, market, style);
        String full = JsonUtils.toJson(DiagnosisStore.serializeFull(result, style, fingerprint));
        String index = JsonUtils.toJson(DiagnosisStore.serializeIndex(result, style, fingerprint));
        long now = System.currentTimeMillis();
        insert(accountId, market, result, style, fingerprint, "history", full, now);
        insert(accountId, market, result, style, fingerprint, "index", index, now);
    }

    @Override public void save(String accountId, DiagnosisResult result, Market market, String investStyle) {
        save(accountId, result, market, investStyle, null);
    }

    @Override public void save(String accountId, DiagnosisResult result, Market market) {
        save(accountId, result, market, "value", null);
    }

    private void insert(String accountId, Market market, DiagnosisResult result, String style,
                        String fingerprint, String kind, String payload, long now) {
        db.execute("INSERT INTO cloud_diagnosis(account_id, market, code, style, date, fingerprint, "
                + "kind, payload, ts) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            accountId, market.name(), result.ticker(), style, result.date(), fingerprint,
            kind, payload, now);
    }

    private Map<String, Object> latestRow(String accountId, String market, String code, String style) {
        return db.query("SELECT payload FROM cloud_diagnosis WHERE account_id = ? AND market = ? "
                + "AND code = ? AND style = ? AND kind = 'history' ORDER BY ts DESC LIMIT 1",
                accountId, market, code, style)
            .one(Row.class)
            .map(r -> DiagnosisStore.parseEntry(JsonUtils.parseObject(r.asString("payload"))))
            .orElse(null);
    }

    @Override
    public Optional<Map<String, Object>> loadLatest(String accountId, String code, Market market,
                                                    String investStyle) {
        String sql = "SELECT payload FROM cloud_diagnosis WHERE account_id = ? AND market = ? "
            + "AND code = ? AND kind = 'history' "
            + (investStyle == null ? "" : "AND style = ? ")
            + "ORDER BY ts DESC LIMIT 1";
        var q = investStyle == null
            ? db.query(sql, accountId, market.name(), code)
            : db.query(sql, accountId, market.name(), code, investStyle);
        return q.one(Row.class)
            .map(r -> DiagnosisStore.parseEntry(JsonUtils.parseObject(r.asString("payload"))));
    }

    @Override
    public Optional<Map<String, Object>> loadLatest(String accountId, StockIdentity stock,
                                                    String investStyle) {
        return loadLatest(accountId, stock.code(), stock.market(), investStyle);
    }

    @Override
    public Optional<Map<String, Object>> findCached(String accountId, String code, Market market,
                                                    String investStyle, String fingerprint) {
        String today = LocalDate.now(clock).format(ISO);
        return loadLatest(accountId, code, market, investStyle).filter(e -> {
            if (!today.equals(e.get("date"))) return false;
            Object cached = e.get("_fingerprint");
            return cached == null || cached.equals(fingerprint);
        });
    }

    @Override
    public boolean existsToday(String accountId, String code, Market market, String investStyle) {
        String today = LocalDate.now(clock).format(ISO);
        return loadLatest(accountId, code, market, investStyle)
            .map(e -> today.equals(e.get("date"))).orElse(false);
    }

    @Override
    public List<Map<String, Object>> loadRecent(String accountId, String code, Market market,
                                                String investStyle, int limit) {
        String sql = "SELECT payload FROM cloud_diagnosis WHERE account_id = ? AND market = ? "
            + "AND code = ? AND kind = 'history' "
            + (investStyle == null ? "" : "AND style = ? ")
            + "ORDER BY ts DESC LIMIT ?";
        var q = investStyle == null
            ? db.query(sql, accountId, market.name(), code, limit)
            : db.query(sql, accountId, market.name(), code, investStyle, limit);
        return q.list(Row.class).stream()
            .map(r -> DiagnosisStore.parseEntry(JsonUtils.parseObject(r.asString("payload"))))
            .toList();
    }

    @Override
    public List<Map<String, Object>> loadRecent(String accountId, String code, Market market, int limit) {
        return loadRecent(accountId, code, market, null, limit);
    }

    @Override
    public List<Map<String, Object>> query(String accountId, String code, int limit) {
        int n = limit > 0 ? limit : 10;
        return db.query("SELECT payload FROM cloud_diagnosis WHERE account_id = ? AND code = ? "
                + "AND kind = 'history' ORDER BY ts DESC LIMIT ?", accountId, code, n)
            .list(Row.class).stream()
            .map(r -> DiagnosisStore.parseEntry(JsonUtils.parseObject(r.asString("payload"))))
            .toList();
    }

    @Override
    public List<Map<String, Object>> queryRange(String accountId, LocalDate from, LocalDate to, int limit) {
        int n = limit > 0 ? limit : 100;
        return db.query("SELECT payload FROM cloud_diagnosis WHERE account_id = ? AND kind = 'index' "
                + "AND date >= ? AND date <= ? ORDER BY ts DESC LIMIT ?",
                accountId, from.format(ISO), to.format(ISO), n)
            .list(Row.class).stream()
            .map(r -> DiagnosisStore.parseEntry(JsonUtils.parseObject(r.asString("payload"))))
            .toList();
    }

    /** 决策账本/失效计数/角色观点与本地落库同一时点（幂等闸之后）。 */
    private void recordSideEffects(String accountId, DiagnosisResult result, Market market, String style) {
        if (attribution == null) return;
        try {
            if (result.hasInvalidation()) {
                attribution.recordInvalidationKinds(accountId, result.invalidation());
            }
            String asOf = result.date() != null ? result.date() : LocalDate.now(clock).toString();
            LocalDate date = LocalDate.parse(asOf.length() > 10 ? asOf.substring(0, 10) : asOf);
            String id = market.name() + ":" + result.ticker() + ":" + style + ":" + date;
            var quality = com.jujin.agent.assess.core.DecisionQuality.of(result);
            attribution.recordDecision(accountId, id, new com.jujin.agent.storage.port.Decision(
                date, market.name(), result.ticker(), style, style,
                result.decision() != null ? result.decision().name() : "HOLD",
                result.position() != null ? result.position().intValue() : 0,
                result.confidence() != null ? result.confidence().doubleValue() : null),
                "diagnosis", quality.quality(), quality.coverage(), quality.reason());
            if (result.analystReports() != null) {
                for (var r : result.analystReports()) {
                    if (r == null || r.role() == null) continue;
                    attribution.recordRoleOpinions(accountId, id,
                        new com.jujin.agent.storage.port.RoleOpinion(date, market.name(),
                            result.ticker(), r.role(), normalizeStance(r.sentiment()), r.summary()));
                }
            }
        } catch (RuntimeException e) {
            LOG.debug("cloud 诊断账本写入跳过: {}", e.getMessage());
        }
    }

    private static String normalizeStance(String sentiment) {
        if (sentiment == null) return "NEUTRAL";
        String s = sentiment.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("bull") || s.contains("看多") || s.contains("positive")) return "BULLISH";
        if (s.contains("bear") || s.contains("看空") || s.contains("negative")) return "BEARISH";
        return "NEUTRAL";
    }
}
