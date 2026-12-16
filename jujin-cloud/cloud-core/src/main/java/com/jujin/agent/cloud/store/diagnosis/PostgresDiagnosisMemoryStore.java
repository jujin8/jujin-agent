package com.jujin.agent.cloud.store.diagnosis;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemoryStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** cloud 诊断记忆：共享 Postgres，按 account_id + ticker + invest_style 分区。 */
public final class PostgresDiagnosisMemoryStore implements DiagnosisMemoryStore {

    private final CloudDatabase database;

    public PostgresDiagnosisMemoryStore(CloudDatabase database) {
        this.database = database;
    }

    @Override
    public MemoryIO forAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException(
                "诊断记忆必须指定账户（没有 accountId 就无法回答这条经验属于谁）");
        }
        return new PostgresMemoryIO(accountId);
    }

    @Override
    public List<String> accounts() {
        return database.db().query("SELECT DISTINCT account_id FROM cloud_diagnosis_memory "
                + "ORDER BY account_id")
            .list(String.class);
    }

    private final class PostgresMemoryIO implements MemoryIO {
        private final String accountId;

        private PostgresMemoryIO(String accountId) {
            this.accountId = accountId;
        }

        @Override
        public Map<String, DiagnosisMemory.PastEntry> loadAll() {
            var out = new LinkedHashMap<String, DiagnosisMemory.PastEntry>();
            var rows = database.db().query("SELECT ticker, invest_style, market, as_of, decision, "
                    + "confidence, position, reasoning, pending, raw_return, alpha_return, "
                    + "holding_days, reflection, reports_json, importance, expires_at, caliber "
                    + "FROM cloud_diagnosis_memory WHERE account_id = ?", accountId)
                .list(Row.class);
            for (Row r : rows) {
                String ticker = r.asString("ticker");
                String style = r.asString("invest_style");
                if (style != null && style.isBlank()) style = null;
                var entry = new DiagnosisMemory.PastEntry(
                    ticker, style, r.asString("market"), r.asString("as_of"), r.asString("decision"),
                    intOr(r, "confidence", 0), intOr(r, "position", 0), r.asString("reasoning"),
                    Boolean.TRUE.equals(r.asBoolean("pending")),
                    r.asString("raw_return"), r.asString("alpha_return"), r.asString("holding_days"),
                    r.asString("reflection"), r.asString("reports_json"),
                    intOr(r, "importance", DiagnosisMemory.DEFAULT_IMPORTANCE),
                    r.asString("expires_at"), r.asString("caliber") == null ? "" : r.asString("caliber"));
                out.put(DiagnosisMemoryStore.key(ticker, style), entry);
            }
            return out;
        }

        @Override
        public Map<String, String> loadLastReflections() {
            return database.db().query("SELECT payload FROM cloud_diagnosis_reflection "
                    + "WHERE account_id = ?", accountId)
                .one(String.class)
                .map(this::parseReflections)
                .orElseGet(LinkedHashMap::new);
        }

        @Override
        public void save(DiagnosisMemory.PastEntry entry) {
            database.db().execute("""
                INSERT INTO cloud_diagnosis_memory(account_id, ticker, invest_style, market, as_of,
                    decision, confidence, position, reasoning, pending, raw_return, alpha_return,
                    holding_days, reflection, reports_json, importance, expires_at, caliber)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (account_id, ticker, invest_style) DO UPDATE SET
                    market = EXCLUDED.market, as_of = EXCLUDED.as_of,
                    decision = EXCLUDED.decision, confidence = EXCLUDED.confidence,
                    position = EXCLUDED.position, reasoning = EXCLUDED.reasoning,
                    pending = EXCLUDED.pending, raw_return = EXCLUDED.raw_return,
                    alpha_return = EXCLUDED.alpha_return, holding_days = EXCLUDED.holding_days,
                    reflection = EXCLUDED.reflection, reports_json = EXCLUDED.reports_json,
                    importance = EXCLUDED.importance, expires_at = EXCLUDED.expires_at,
                    caliber = EXCLUDED.caliber, updated_at = CURRENT_TIMESTAMP
                """, accountId, entry.ticker(), safe(entry.investStyle()), entry.market(),
                entry.date(), entry.decision(), entry.confidence(), entry.position(),
                entry.reasoning(), entry.pending(), entry.rawReturn(), entry.alphaReturn(),
                entry.holdingDays(), entry.reflection(), entry.reportsJson(), entry.importance(),
                entry.expiresAt(), entry.caliber());
        }

        @Override
        public void delete(String ticker, String investStyle) {
            database.db().execute("DELETE FROM cloud_diagnosis_memory "
                    + "WHERE account_id = ? AND ticker = ? AND invest_style = ?",
                accountId, ticker, safe(investStyle));
        }

        @Override
        public void saveLastReflections(Map<String, String> reflections) {
            var obj = JsonUtils.object();
            reflections.forEach(obj::put);
            database.db().execute("""
                INSERT INTO cloud_diagnosis_reflection(account_id, payload)
                VALUES (?, ?)
                ON CONFLICT (account_id)
                DO UPDATE SET payload = EXCLUDED.payload, updated_at = CURRENT_TIMESTAMP
                """, accountId, JsonUtils.toJson(obj));
        }

        @Override
        public void saveLastReflection(String key, String reflection) {
            if (key == null || key.isBlank() || reflection == null) return;
            database.db().transaction(() -> {
                var merged = lockReflections();
                merged.put(key, reflection);
                writeReflections(merged);
            });
        }

        @Override
        public void deleteLastReflection(String key) {
            if (key == null || key.isBlank()) return;
            database.db().transaction(() -> {
                String payload = database.db().query("SELECT payload FROM cloud_diagnosis_reflection "
                        + "WHERE account_id = ? FOR UPDATE", accountId).one(String.class).orElse(null);
                if (payload == null) return;
                var merged = parseReflections(payload);
                if (merged.remove(key) == null) return;
                writeReflections(merged);
            });
        }

        /** 事务内锁定当前账户反思行（不存在则先占位插入），返回基于锁内最新 payload 的映射。 */
        private Map<String, String> lockReflections() {
            String payload = database.db().query("SELECT payload FROM cloud_diagnosis_reflection "
                    + "WHERE account_id = ? FOR UPDATE", accountId).one(String.class).orElse(null);
            if (payload == null) {
                database.db().execute("INSERT INTO cloud_diagnosis_reflection(account_id, payload) "
                        + "VALUES (?, '{}') ON CONFLICT (account_id) DO NOTHING", accountId);
                payload = database.db().query("SELECT payload FROM cloud_diagnosis_reflection "
                        + "WHERE account_id = ? FOR UPDATE", accountId).one(String.class).orElse("{}");
            }
            return parseReflections(payload);
        }

        private void writeReflections(Map<String, String> reflections) {
            var obj = JsonUtils.object();
            reflections.forEach(obj::put);
            database.db().execute("UPDATE cloud_diagnosis_reflection SET payload = ?, "
                    + "updated_at = CURRENT_TIMESTAMP WHERE account_id = ?",
                JsonUtils.toJson(obj), accountId);
        }

        private Map<String, String> parseReflections(String json) {
            var out = new LinkedHashMap<String, String>();
            JsonObject obj = JsonUtils.parseObject(json);
            if (obj == null) return out;
            for (String key : obj.keySet()) {
                String value = obj.getString(key);
                if (value != null) out.put(key, value);
            }
            return out;
        }
    }

    private static int intOr(Row row, String column, int fallback) {
        Integer value = row.asInt(column);
        return value == null ? fallback : value;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
