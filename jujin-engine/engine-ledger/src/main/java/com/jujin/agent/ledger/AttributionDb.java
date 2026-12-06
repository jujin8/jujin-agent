package com.jujin.agent.ledger;

import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.db.Database;

import java.time.LocalDate;
import java.util.List;

/**
 * 归因账本的库解析与列值归一 —— 从 {@link AttributionStore} 抽出的共享底座。
 *
 * <p>三张表（role_verdict / node_attribution / decision_ledger）都走同一套
 * "账户 id 校验 → 取账户库 → 列值归一"，而 SQLite 与 H2 的日期/时间列表示不同，
 * 容错只写一份才不会各表漂移。
 */
final class AttributionDb {

    private final AccountDatabasePort accounts;

    AttributionDb(AccountDatabasePort accounts) {
        this.accounts = accounts;
    }

    /** 某账户的库连接（表与列由迁移保证）。 */
    Database of(String accountId) {
        requireAccount(accountId);
        return accounts.forAccount(accountId);
    }

    /** 账户 id 校验 —— 编程错误，不能靠默认值兜。 */
    static void requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不能为空（跨账户读写在语义上不成立）");
        }
    }

    static java.time.Instant asInstant(Object v) {
        if (v == null) return null;
        if (v instanceof java.time.Instant i) return i;
        String s = String.valueOf(v).strip();
        try {
            return java.time.Instant.parse(s);
        } catch (java.time.format.DateTimeParseException e) {
            return java.time.LocalDateTime
                .parse(s.replace(' ', 'T'), java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .atZone(java.time.ZoneOffset.UTC).toInstant();
        }
    }

    static LocalDate asDate(Object v) {
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        String s = String.valueOf(v);
        return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
    }

    static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    static Double dbl(Object v) {
        return v == null ? null : ((Number) v).doubleValue();
    }

    /**
     * 置信度归一：&gt;1 视为 0–100 口径除以 100。
     *
     * <p>为什么不在写侧一次改干净：历史行两种口径并存，读侧归一才能同时兼容；
     * 写侧新数据统一写 0–100（与诊断一致），归一只会把它换算成 0–1。
     */
    static String qualityOf(Object raw) {
        String q = raw == null ? "" : String.valueOf(raw).strip();
        return q.isEmpty() ? "UNKNOWN" : q;
    }

    static String defaultQuality(String source) {
        // 旧 API 没有质量信息：只有回测规则可视为 OK；诊断历史/导入保持 UNKNOWN。
        return "backtest".equals(source) ? "OK" : "UNKNOWN";
    }

    static Integer defaultCoverage(String source) {
        return "backtest".equals(source) ? 7 : null;
    }

    static Double normalizeConfidence(Object raw) {
        if (raw == null) return null;
        double v = ((Number) raw).doubleValue();
        return v > 1.0 ? v / 100.0 : v;
    }

    /**
     * 抽取 kinds（去重、规整）。
     *
     * <p>**解析失败就返回空**而不是猜一个 `event`：猜出来的数据会污染"可自动化比例"，
     * 而那个比例正是要用来做决策的依据 —— 宁可少算，不能错算。
     */
    static List<String> parseInvalidationKinds(String invalidationJson) {
        var out = new java.util.LinkedHashSet<String>();
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(
                invalidationJson.strip().startsWith("[") ? invalidationJson.strip()
                    : "[]");
            for (int i = 0; i < arr.size(); i++) {
                var obj = arr.getObject(i);
                String kind = obj == null ? null : obj.getString("kind");
                if (kind != null && !kind.isBlank()) out.add(kind.strip().toLowerCase());
            }
        } catch (RuntimeException e) {
            return List.of();
        }
        return List.copyOf(out);
    }

    /**
     * 情境分桶（SQL 表达式）。分界点写在这里，改口径只影响展示，**不影响已存原始值**。
     */
    static String bucketExpr(String slice) {
        return switch (slice == null ? "none" : slice) {
            case "pos" -> "CASE WHEN ctx_pos_pct IS NULL THEN 'na'"
                + " WHEN ctx_pos_pct >= 70 THEN 'high'"
                + " WHEN ctx_pos_pct <= 30 THEN 'low' ELSE 'mid' END";
            case "trend" -> "CASE WHEN ctx_trend20 IS NULL THEN 'na'"
                + " WHEN ctx_trend20 > 0.05 THEN 'up'"
                + " WHEN ctx_trend20 < -0.05 THEN 'down' ELSE 'flat' END";
            case "vol" -> "CASE WHEN ctx_vol20 IS NULL THEN 'na'"
                + " WHEN ctx_vol20 >= 0.03 THEN 'high'"
                + " WHEN ctx_vol20 <= 0.015 THEN 'low' ELSE 'mid' END";
            case "mkt" -> "CASE WHEN ctx_mkt_trend20 IS NULL THEN 'na'"
                + " WHEN ctx_mkt_trend20 > 0.03 THEN 'bull'"
                + " WHEN ctx_mkt_trend20 < -0.03 THEN 'bear' ELSE 'range' END";
            default -> "''";
        };
    }
}
