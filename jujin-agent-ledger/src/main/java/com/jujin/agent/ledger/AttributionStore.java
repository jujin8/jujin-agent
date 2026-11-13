package com.jujin.agent.ledger;

import com.jujin.agent.storage.db.AccountDatabasePort;
import com.jujin.agent.storage.db.WriteGate;
import com.jujin.agent.storage.port.Decision;
import com.jujin.agent.storage.port.NodeRun;
import com.jujin.agent.storage.port.RoleOpinion;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Map;

/**
 * 归因埋点存储 —— 两张表，回答两个不同的问题。
 *
 * <table>
 *   <tr><th>表</th><th>回答什么</th><th>谁写</th></tr>
 *   <tr><td>{@code node_attribution}</td><td>"这次诊断哪一步慢/哪一步失败"</td>
 *       <td>DAG 节点拦截器（与有无 SSE 监听器无关）</td></tr>
 *   <tr><td>{@code decision_ledger}</td><td>"我当时的判断，后来对不对"</td>
 *       <td>诊断落库时写一行；收益回填在 Phase 3</td></tr>
 * </table>
 *
 * <p><b>为什么要单独一张账本表而不是从诊断历史推算</b>：诊断历史是 append-only 的
 * 结论快照，而账本要能被**回填**（写入 T+N 的真实走势）并长期累积统计 ——
 * 两种写模式（只追加 vs 原地回填）不该混在一张表里。
 *
 * <p><b>回填字段先留空是刻意的</b>：诊断当天不可能知道未来收益。表结构与写入
 * 在 Phase 1 就位，Phase 3 只补回填任务，避免那时再改表（0.x 不承诺回滚）。
 */
public final class AttributionStore implements AttributionStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(AttributionStore.class);

    /** 表结构版本（见 {@link com.jujin.agent.storage.StoreFormat}）。 */
    public static final int SCHEMA_VERSION = 1;

    /** 账户库解析器 —— 每个 accountId 一个独立 sqlite 文件。 */
    private final AccountDatabasePort accounts;

    @Inject
    public AttributionStore(AccountDatabasePort accounts) {
        this.accounts = accounts;
        // 只做"默认账户"的建库+迁移；其余账户在首次访问时惰性建（不留空库）
        accounts.forAccount(DEFAULT_ACCOUNT);
    }

    /** 单账户部署下的默认账户 id（与 `Accounts` 的 local 一致）。 */
    public static final String DEFAULT_ACCOUNT = com.jujin.agent.storage.AccountContext.LOCAL_ID;

    /**
     * 某账户的库连接。
     *
     * <p>调用方**必须**传真实 accountId：跨账户读写是数据事故，不能靠默认值兜。
     */
    private Database db(String accountId) {
        requireAccount(accountId);
        // 表与列由迁移保证（db/schema/account/V600__init.sql）
        return accounts.forAccount(accountId);
    }

    /** 账户 id 校验 —— **在任何 try/catch 之前**，因为它是编程错误不是瞬时故障。 */
    private static void requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不能为空（跨账户读写在语义上不成立）");
        }
    }

    // ═══════════════════════════════════════════════════════════
    // role_verdict —— 各分析师当时的观点（事后判责）
    // ═══════════════════════════════════════════════════════════

    /** 一个角色在某次诊断里的立场。`stance` 归一成 BULLISH / BEARISH / NEUTRAL。 */
    

    /**
     * 记录各角色观点（与账本同一个 `diagnosis_id`）。
     *
     * <p>幂等：同一诊断重跑会覆盖同 `(diagnosis_id, role)` 的立场与摘要，
     * 不会堆重复行 —— 重复行会把命中率带偏。
     */
    public void recordRoleOpinions(String accountId, String diagnosisId, RoleOpinion o) {
        requireAccount(accountId);
        try {
            var db = db(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO role_verdict (account_id, diagnosis_id, role, as_of, market,"
                        + " ticker, stance, summary)"
                        + " VALUES (:a, :d, :r, :as_of, :m, :t, :s, :sum)"
                        + db.dialect().upsertClause(List.of("account_id", "diagnosis_id", "role"),
                            List.of("stance", "summary", "as_of")))
                .param("a", accountId).param("d", diagnosisId)
                .param("r", o.role())
                .param("as_of", o.asOf()).param("m", nullToEmpty(o.market()))
                .param("t", o.ticker()).param("s", nullToEmpty(o.stance()))
                .param("sum", truncate(o.summary(), 500))
                .execute());
        } catch (RuntimeException e) {
            LOG.debug("role_verdict 记录失败: {}", e.getMessage());
        }
    }

    /** 待判责的角色行（尚未回填）。 */
    public record PendingRole(String diagnosisId, String role, LocalDate asOf,
                              String market, String ticker, String stance) {}

    /**
     * 判责时的情境（**只用 as_of 当时的数据**）。
     *
     * <p>存原始值而不是档位：档位口径（高位算 70 还是 75）以后大概率要改，
     * 存原始值可以在查询时任意分桶，不必重算历史。
     */
    public record RoleContext(Double posPct, Double trend20, Double mktTrend20, Double vol20) {
        public static final RoleContext EMPTY = new RoleContext(null, null, null, null);
    }

    public List<PendingRole> pendingRoleVerdicts(String accountId, LocalDate before, int limit) {
        requireAccount(accountId);
        try {
            return db(accountId).query("SELECT diagnosis_id, role, as_of, market, ticker, stance"
                    + " FROM role_verdict WHERE account_id = :a AND backfilled_at IS NULL"
                    + " AND as_of <= :b ORDER BY as_of LIMIT :n")
                .param("a", accountId).param("b", before).param("n", limit)
                .list(com.jujin.freeway.db.Row.class)
                .stream()
                .map(r -> new PendingRole(r.string("diagnosis_id"), r.string("role"),
                    r.date("as_of"), r.string("market"), r.string("ticker"), r.string("stance")))
                .toList();
        } catch (RuntimeException e) {
            LOG.debug("待判责查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 回填一条角色判责。
     *
     * @param directionHit 方向是否站对（null = 数据不足，判不了）
     * @param score       0.7×方向 + 0.3×幅度（方向为主，见用户裁决）
     */
    public void backfillRoleVerdict(String accountId, String diagnosisId, String role,
                                    int horizon, Double ret, Boolean directionHit,
                                    Double score, String verdict, RoleContext ctx) {
        requireAccount(accountId);
        try {
            var db = db(accountId);
            WriteGate.shared().write(() -> db.query("UPDATE role_verdict SET"
                    + " horizon_days = :h, ret_at_horizon = :ret, direction_hit = :hit,"
                    + " score = :sc, verdict = :vd, backfilled_at = :now,"
                    + " ctx_pos_pct = :pos, ctx_trend20 = :tr,"
                    + " ctx_mkt_trend20 = :mtr, ctx_vol20 = :vol"
                    + " WHERE account_id = :a AND diagnosis_id = :d AND role = :r")
                .param("h", horizon).param("ret", ret)
                .param("hit", directionHit == null ? null : (directionHit ? 1 : 0))
                .param("sc", score).param("vd", verdict)
                .param("pos", ctx == null ? null : ctx.posPct())
                .param("tr", ctx == null ? null : ctx.trend20())
                .param("mtr", ctx == null ? null : ctx.mktTrend20())
                .param("vol", ctx == null ? null : ctx.vol20())
                .param("now", java.time.LocalDateTime.now())
                .param("a", accountId).param("d", diagnosisId).param("r", role)
                .execute());
        } catch (RuntimeException e) {
            LOG.debug("role_verdict 回填失败: {}", e.getMessage());
        }
    }

    /** 单条角色判责样本（心法生成/时间外检验用）。 */
    public record RoleSample(String diagnosisId, LocalDate asOf, double ret, boolean hit) {}

    /** 某角色某立场的全部已判样本（按日期升序 —— 时间外检验要求有序）。 */
    public List<RoleSample> roleSamples(String accountId, String role, String stance) {
        requireAccount(accountId);
        var out = new java.util.ArrayList<RoleSample>();
        try {
            for (var r : db(accountId).query(
                    "SELECT diagnosis_id, as_of, ret_at_horizon, direction_hit"
                        + " FROM role_verdict WHERE account_id = :a AND role = :r"
                        + " AND stance = :s AND direction_hit IS NOT NULL"
                        + " ORDER BY as_of")
                .param("a", accountId).param("r", role).param("s", stance)
                .list(com.jujin.freeway.db.Row.class)) {
                Double ret = r.get("ret_at_horizon", Double.class);
                Integer hit = r.integer("direction_hit");
                out.add(new RoleSample(r.string("diagnosis_id"), r.date("as_of"),
                    ret == null ? 0 : ret, hit != null && hit == 1));
            }
        } catch (RuntimeException e) {
            LOG.debug("角色样本查询失败: {}", e.getMessage());
        }
        return out;
    }

    /** 角色判责汇总（按角色 × 立场）。 */
    /**
     * @param kind {@code directional} = 多/空方向判断（真正的"准不准"）；
     *             {@code neutral-band} = 中性立场的"噪声带"命中（衡量的是市场平静度，
     *             **不是角色的判断准确率** —— 混进同一个命中率会把统计带偏，实测中性组只有 7–22%）
     */
    public record RoleStats(String role, String stance, String kind, int samples, int hits,
                            double hitRate, double avgRet, boolean sufficient) {}

    public List<RoleStats> roleStats(String accountId) {
        return roleStats(accountId, "none");
    }

    /**
     * @param slice {@code none} / {@code pos}（250日位置）/ {@code trend}（20日趋势）/
     *              {@code vol}（20日波动）
     *
     * <p>分桶在查询时做而不是写入时：口径会变，原始值不该被档位锁死。
     */
    public List<RoleStats> roleStats(String accountId, String slice) {
        requireAccount(accountId);
        var out = new java.util.ArrayList<RoleStats>();
        try {
            for (var r : db(accountId).query(
                    "SELECT role, stance, " + bucketExpr(slice) + " AS ctx, COUNT(*) AS n,"
                        + " SUM(CASE WHEN direction_hit = 1 THEN 1 ELSE 0 END) AS hits,"
                        + " AVG(ret_at_horizon) AS avg_ret"
                        + " FROM role_verdict WHERE account_id = :a AND direction_hit IS NOT NULL"
                        + " GROUP BY role, stance, ctx ORDER BY role, stance, ctx")
                .param("a", accountId)
                .list(com.jujin.freeway.db.Row.class)) {
                int n = r.integer("n") == null ? 0 : r.integer("n");
                int hits = r.integer("hits") == null ? 0 : r.integer("hits");
                Double avg = r.get("avg_ret", Double.class);
                String stance = r.string("stance");
                String ctx = r.string("ctx");
                String kind = "NEUTRAL".equals(stance) ? "neutral-band" : "directional";
                String role = r.string("role");
                if (ctx != null && !ctx.isBlank()) role = role + "@" + ctx;
                out.add(new RoleStats(role, stance, kind, n, hits,
                    n == 0 ? 0 : (double) hits / n, avg == null ? 0 : avg, n >= 8));
            }
        } catch (RuntimeException e) {
            LOG.debug("角色统计失败: {}", e.getMessage());
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════
    // node_attribution —— 一次节点执行的记录
    // ═══════════════════════════════════════════════════════════

    /** 单节点记录。 */


    /**
     * 记录一次节点执行（同 {@code (as_of, market, ticker, style, node)} 覆盖 —— 重跑幂等）。
     *
     * <p>失败不抛出：埋点绝不能因为写盘问题影响诊断本身。
     */
    public void recordNode(String accountId, NodeRun run) {
        requireAccount(accountId);   // 校验在 try 之外：空账户是 bug，不该被"埋点不抛"吞掉
        try {
            var db = db(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO node_attribution (account_id, as_of, market, ticker, style, node,"
                        + " label, elapsed_ms, ok, error) VALUES (:account_id, :as_of, :market,"
                        + " :ticker, :style, :node, :label, :elapsed_ms, :ok, :error)"
                        + db.dialect().upsertClause(
                            List.of("account_id", "as_of", "market", "ticker", "style", "node"),
                            List.of("label", "elapsed_ms", "ok", "error")))
                .param("account_id", accountId)
                .param("as_of", run.asOf())
                .param("market", run.market())
                .param("ticker", nullToEmpty(run.ticker()))
                .param("style", nullToEmpty(run.style()))
                .param("node", run.node())
                .param("label", run.label())
                .param("elapsed_ms", run.elapsedMs())
                .param("ok", run.ok() ? 1 : 0)
                .param("error", truncate(run.error(), 512))
                .execute());
        } catch (Exception e) {
            LOG.debug("node_attribution 写入失败（不影响诊断）: {}", e.getMessage());
        }
    }

    /** 某次诊断的节点明细（按耗时降序 —— 直接回答"哪一步慢"）。 */
    public List<NodeRun> slowestNodes(String accountId, LocalDate asOf, String market,
                                      String ticker, String style, int limit) {
        return db(accountId).query("SELECT as_of, market, ticker, style, node, label, elapsed_ms, ok, error"
                + " FROM node_attribution WHERE account_id = :account_id"
                + " AND as_of = :as_of AND market = :market"
                + " AND ticker = :ticker AND style = :style ORDER BY elapsed_ms DESC LIMIT :limit")
            .param("account_id", accountId)
            .param("as_of", asOf).param("market", market)
            .param("ticker", nullToEmpty(ticker)).param("style", nullToEmpty(style))
            .param("limit", limit)
            // freeway 的 Query 只有 list(Class) —— 传 lambda 会编译不过（不是运行时才发现）
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(AttributionStore::toNodeRun)
            .toList();
    }

    /** 一次诊断的四个定位键（同一次诊断的节点共享它）。 */
    public record RunKey(LocalDate asOf, String market, String ticker, String style) {}

    /**
     * **最近一次**诊断的定位键。
     *
     * <p>为什么需要它：{@link #slowestNodes} 要四个精确键，而用户问"上次为什么慢"
     * 时只知道"上次"或某只票 —— 必须先把"上次"翻译成键。
     *
     * @param ticker 只看某只票；null/空 = 全局最近一次
     */
    public Optional<RunKey> latestRun(String accountId, String ticker) {
        String filter = ticker == null || ticker.isBlank() ? "" : ticker;
        return db(accountId).query("SELECT as_of, market, ticker, style FROM node_attribution"
                + " WHERE account_id = :account_id AND (:ticker = '' OR ticker = :ticker)"
                + " ORDER BY as_of DESC, created_at DESC LIMIT 1")
            .param("account_id", accountId).param("ticker", filter)
            .one(com.jujin.freeway.db.Row.class)
            .map(row -> new RunKey(asDate(row.raw("as_of")),
                str(row.raw("market")), str(row.raw("ticker")), str(row.raw("style"))));
    }

    /** 单个节点的跨诊断均值。 */
    public record NodeCost(String node, String label, double avgMs, long runs, long failures) {}

    /**
     * **跨诊断**的节点平均耗时（降序）。
     *
     * <p>回答的是另一个问题：`slowestNodes` 说"这一次哪步慢"，
     * 这里说"**一直**慢在哪"。两者都要看 —— 单次异常与系统性瓶颈的处置完全不同。
     */
    public List<NodeCost> avgNodeCost(String accountId, int limit) {
        return db(accountId).query("SELECT node, MAX(label) AS label, AVG(elapsed_ms) AS avg_ms,"
                + " COUNT(*) AS runs, SUM(CASE WHEN ok = 0 THEN 1 ELSE 0 END) AS failures"
                + " FROM node_attribution WHERE account_id = :account_id"
                + " GROUP BY node ORDER BY avg_ms DESC LIMIT :limit")
            .param("account_id", accountId).param("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(row -> new NodeCost(
                str(row.raw("node")),
                str(row.raw("label")),
                ((Number) row.raw("avg_ms")).doubleValue(),
                ((Number) row.raw("runs")).longValue(),
                row.raw("failures") == null ? 0 : ((Number) row.raw("failures")).longValue()))
            .toList();
    }

    /** 诊断次数（观测/测试用）。 */
    public int runCount(String accountId) {
        return db(accountId).query("SELECT COUNT(DISTINCT as_of || '|' || market || '|' || ticker || '|' || style)"
                + " FROM node_attribution WHERE account_id = :account_id")
            .param("account_id", accountId).one(Integer.class).orElse(0);
    }

    // ═══════════════════════════════════════════════════════════
    // decision_ledger —— 决策账本
    // ═══════════════════════════════════════════════════════════

    /**
     * 最近的决策（含回填结果），按日期倒序；兼容旧调用，默认只看真实诊断
     * （回测判断不该混进 PM 校准）。
     *
     * <p>回填字段**原样透出 null**：未回填 ≠ 收益 0。统计侧必须分开算，
     * 否则"刚下的判断"会被当成"零收益"拉低平均。
     */
    public java.util.List<com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord>
            recentDecisions(String accountId, String style, int limit) {
        return recentDecisions(accountId, style, "diagnosis", limit);
    }

    @Override
    public java.util.List<com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord>
            recentDecisions(String accountId, String style, String source, int limit) {
        requireAccount(accountId);
        // 上限取自端口常量：**展示**按调用方给的 limit 收敛，**统计**（校准/效果/样本外）
        // 传 MAX_ROWS 拿全量。写死 500 时，全市场跨年回测的校准曲线只反映最后几百条，
        // 而且随新数据滚动 —— 看上去像全量拟合，其实每天都在换样本。
        int cap = limit <= 0
            ? com.jujin.agent.storage.port.DecisionHistoryPort.DEFAULT_ROWS
            : Math.min(limit, com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS);
        java.util.List<com.jujin.freeway.db.Row> rows;
        try {
            var db = db(accountId);
            // 多取一行：只有"取到 cap+1 行"才说明真被截断，正好 cap 行不算
            var q = db.query("SELECT * FROM decision_ledger WHERE account_id = :a"
                    + " AND (:s IS NULL OR style = :s)"
                    + " AND (:src IS NULL OR source = :src)"
                    + " ORDER BY as_of DESC, ticker ASC LIMIT " + (cap + 1))
                .param("a", accountId)
                .param("s", style == null || style.isBlank() ? null : style)
                .param("src", source == null || source.isBlank() ? null : source);
            rows = q.list(com.jujin.freeway.db.Row.class);
        } catch (RuntimeException e) {
            LOG.warn("读取决策账本失败 account={} style={}: {}", accountId, style, e.getMessage());
            return java.util.List.of();
        }

        // 映射在 try 之外：一行脏数据（例如 backfilled_at 格式不认识）不该让整页
        // 静默变短 —— 那正是这个类反复强调"统计不能被静默截断"要防的事。
        var out = new java.util.ArrayList<
            com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord>();
        for (var r : rows) {
            try {
                out.add(new com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord(
                    java.time.LocalDate.parse(String.valueOf(r.raw("as_of"))),
                    str(r.raw("market")), str(r.raw("ticker")), str(r.raw("style")),
                    str(r.raw("strategy")), str(r.raw("decision")),
                    r.raw("position") == null ? 0 : ((Number) r.raw("position")).intValue(),
                    // **口径归一**：列里两种都存过（诊断 0–100、回测曾写 0–1）。
                    // 端口契约是 0–1（见 DecisionRecord#confidence），只在这里归一一次，
                    // 别让每个消费方各猜一遍 —— 猜错的表现是"校准桶永远为空但不报错"。
                    normalizeConfidence(r.raw("confidence")),
                    r.raw("horizon_days") == null ? null : ((Number) r.raw("horizon_days")).intValue(),
                    r.raw("ret_at_horizon") == null ? null
                        : ((Number) r.raw("ret_at_horizon")).doubleValue(),
                    r.raw("excess_at_horizon") == null ? null
                        : ((Number) r.raw("excess_at_horizon")).doubleValue(),
                    r.raw("mae") == null ? null : ((Number) r.raw("mae")).doubleValue(),
                    asInstant(r.raw("backfilled_at")),
                    qualityOf(r.raw("quality")), r.integer("coverage")));
            } catch (RuntimeException e) {
                LOG.warn("决策账本有一行读不出来，已跳过（as_of={} ticker={}）: {}",
                    r.raw("as_of"), r.raw("ticker"), e.getMessage());
            }
        }
        boolean truncated = out.size() > cap;
        if (truncated) out.remove(out.size() - 1);      // 多取的那一行只是探针
        if (truncated && cap == com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS) {
            // 真触顶 = 统计窗口被截断，曲线会悄悄只反映一部分历史。现在至少留一条日志。
            LOG.warn("决策账本读取触顶 {} 条（account={}, style={}, source={}）——"
                + "统计口径被截断，考虑分批或放宽 MAX_ROWS", cap, accountId, style, source);
        }
        return java.util.List.copyOf(out);
    }

    /**
     * 置信度归一：&gt;1 视为 0–100 口径除以 100。
     *
     * <p>为什么不在写侧一次改干净：历史行两种口径并存，读侧归一才能同时兼容；
     * 写侧新数据统一写 0–100（与诊断一致），归一只会把它换算成 0–1。
     */
    private static String qualityOf(Object raw) {
        String q = raw == null ? "" : String.valueOf(raw).strip();
        return q.isEmpty() ? "UNKNOWN" : q;
    }

    private static String defaultQuality(String source) {
        // 旧 API 没有质量信息：只有回测规则可视为 OK；诊断历史/导入保持 UNKNOWN。
        return "backtest".equals(source) ? "OK" : "UNKNOWN";
    }

    private static Integer defaultCoverage(String source) {
        return "backtest".equals(source) ? 7 : null;
    }

    static Double normalizeConfidence(Object raw) {
        if (raw == null) return null;
        double v = ((Number) raw).doubleValue();
        return v > 1.0 ? v / 100.0 : v;
    }

    /** 一条决策（诊断落库时写入；收益字段当天为空，Phase 3 回填）。 */
    

    /**
     * 记录一次决策（同 {@code diagnosis_id} 幂等）。
     *
     * <p>{@code diagnosis_id} 由调用方给（通常是"市场+标的+风格+日期"的稳定拼法），
     * 这样同一天重跑不会在账本里堆重复行 —— 账本是用来统计准确率的，重复行会把统计带偏。
     */
    public void recordDecision(String accountId, String diagnosisId, Decision d) {
        recordDecision(accountId, diagnosisId, d, "diagnosis");
    }

    /**
     * 批量写决策（回测用）—— 一次事务写一批。
     *
     * <p>回测一次能产生几千条判断，逐条 {@code INSERT} 会让整轮回测被 I/O 拖垮。
     * 幂等口径不变：同一 {@code diagnosisId} 覆盖。
     */
    public void recordDecisions(String accountId, String source,
                                java.util.List<RecordedDecision> batch) {
        if (batch == null || batch.isEmpty()) return;
        requireAccount(accountId);
        var db = db(accountId);
        WriteGate.shared().write(() -> {
            for (var r : batch) {
                insertDecision(db, accountId, r.diagnosisId(), r.decision(), source);
            }
        });
    }

    /** 一条待写入的决策（{@code diagnosisId} 由调用方保证唯一）。 */
    public record RecordedDecision(String diagnosisId, Decision decision) { }

    private static void insertDecision(com.jujin.freeway.db.Database db, String accountId,
                                       String diagnosisId, Decision d, String source) {
        insertDecision(db, accountId, diagnosisId, d, source,
            defaultQuality(source), defaultCoverage(source), "");
    }

    private static void insertDecision(com.jujin.freeway.db.Database db, String accountId,
                                       String diagnosisId, Decision d, String source,
                                       String quality, Integer coverage, String qualityReason) {
        var dd = d;
        db.query("INSERT INTO decision_ledger (account_id, diagnosis_id, as_of, market,"
                + " ticker, style, strategy, decision, position, confidence, source,"
                + " quality, coverage, quality_reason)"
                + " VALUES (:a, :id, :as_of, :market, :ticker, :style, :strategy, :decision,"
                + " :position, :confidence, :source, :quality, :coverage, :quality_reason)"
                + db.dialect().upsertClause(List.of("account_id", "diagnosis_id"),
                    List.of("as_of", "market", "ticker", "style", "strategy", "decision",
                        "position", "confidence", "source", "quality", "coverage",
                        "quality_reason")))
            .param("a", accountId).param("id", diagnosisId).param("as_of", dd.asOf().toString())
            .param("market", dd.market()).param("ticker", dd.ticker()).param("style", dd.style())
            .param("strategy", dd.strategy()).param("decision", dd.decision())
            .param("position", dd.position()).param("confidence", dd.confidence())
            .param("source", source).param("quality", quality)
            .param("coverage", coverage).param("quality_reason", qualityReason).execute();
    }

    public void recordDecision(String accountId, String diagnosisId, Decision d, String source) {
        recordDecision(accountId, diagnosisId, d, source,
            defaultQuality(source), defaultCoverage(source), "");
    }

    /** 带质量/覆盖度的写入（诊断路径用；失败诊断保留审计但不进胜率）。 */
    public void recordDecision(String accountId, String diagnosisId, Decision d, String source,
                               String quality, Integer coverage, String qualityReason) {
        requireAccount(accountId);
        try {
            var db = db(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO decision_ledger (account_id, diagnosis_id, as_of, market, ticker,"
                        + " style, strategy, decision, position, confidence, source, quality,"
                        + " coverage, quality_reason)"
                        + " VALUES (:account_id, :id, :as_of, :market, :ticker, :style, :strategy,"
                        + " :decision, :position, :confidence, :source, :quality, :coverage,"
                        + " :quality_reason)"
                        + db.dialect().upsertClause(List.of("account_id", "diagnosis_id"),
                            List.of("decision", "position", "confidence", "source", "quality",
                                "coverage", "quality_reason")))
                .param("account_id", accountId)
                .param("id", diagnosisId)
                .param("as_of", d.asOf())
                .param("market", d.market())
                .param("ticker", d.ticker())
                .param("style", nullToEmpty(d.style()))
                .param("strategy", nullToEmpty(d.strategy()))
                .param("decision", d.decision())
                .param("position", d.position())
                .param("confidence", d.confidence())
                .param("source", source)
                .param("quality", quality)
                .param("coverage", coverage)
                .param("quality_reason", qualityReason)
                .execute());
        } catch (Exception e) {
            LOG.debug("decision_ledger 写入失败（不影响诊断）: {}", e.getMessage());
        }
    }

    /**
     * 待回填的一条决策。
     *
     * <p>强类型而非 {@code Map}：回填是**累积型数据**，字段名写错不会报错，
     * 只会把一批统计悄悄算错（然后就一直是错的）。
     *
     * @param horizonDays 到期天数；null 表示尚未确定（由回填任务按策略决定并写回）
     */
    /**
     * 待回填的一条决策。
     *
     * <p><b>confidence 口径：0–100</b>（与诊断侧 {@code Integer 0-100} 一致）。
     * 历史上曾有 0–1 的写入，真实库里两种并存过 —— 统计侧已做归一兼容，
     * 新代码一律 0–100。
     */
    public record PendingDecision(String diagnosisId, LocalDate asOf, String market,
                                  String ticker, String strategy, String decision,
                                  int position, Double confidence, Integer horizonDays,
                                  String quality, Integer coverage) {
        /** 兼容旧构造。 */
        public PendingDecision(String diagnosisId, LocalDate asOf, String market,
                               String ticker, String strategy, String decision,
                               int position, Double confidence, Integer horizonDays) {
            this(diagnosisId, asOf, market, ticker, strategy, decision, position,
                confidence, horizonDays, "UNKNOWN", null);
        }
    }

    /**
     * 待回填的决策。
     *
     * @param before 只取 {@code asOf <= before} 的（确保已过最短观察期）
     */
    public List<PendingDecision> pendingBackfill(String accountId, LocalDate before, int limit) {
        return db(accountId).query("SELECT diagnosis_id, as_of, market, ticker, strategy, decision,"
                + " position, confidence, horizon_days, quality, coverage"
                + " FROM decision_ledger WHERE account_id = :account_id"
                + " AND backfilled_at IS NULL AND as_of <= :before"
                + " ORDER BY as_of LIMIT :limit")
            .param("account_id", accountId).param("before", before).param("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(AttributionStore::toPending)
            .toList();
    }

    private static PendingDecision toPending(com.jujin.freeway.db.Row row) {
        Object h = row.raw("horizon_days");
        Object c = row.raw("confidence");
        return new PendingDecision(
            str(row.raw("diagnosis_id")),
            asDate(row.raw("as_of")),
            str(row.raw("market")),
            str(row.raw("ticker")),
            str(row.raw("strategy")),
            str(row.raw("decision")),
            ((Number) row.raw("position")).intValue(),
            c == null ? null : ((Number) c).doubleValue(),
            h == null ? null : ((Number) h).intValue(),
            qualityOf(row.raw("quality")), row.integer("coverage"));
    }

    /**
     * 回填一条决策的结果。
     *
     * <p><b>只写"能算出来的"</b>：{@code ret}/{@code excess}/{@code mae} 允许为 null，
     * 表示"数据不足"。**绝不填 0** —— 0 会被统计读成"持平"，把"不知道"变成"确定"。
     *
     * <p>幂等：同 {@code diagnosis_id} 覆盖；`backfilled_at` 也一并刷新，
     * 便于"发现口径错误后重跑"（重跑等于显式覆盖，而不是往库里塞第二行）。
     */
    public void backfillDecision(String accountId, String diagnosisId, int horizonDays,
                                 Double ret, Double excess, Double mae) {
        requireAccount(accountId);
        try {
            var db = db(accountId);
            WriteGate.shared().write(() -> db.query(
                    "UPDATE decision_ledger SET horizon_days = :h, ret_at_horizon = :ret,"
                        + " excess_at_horizon = :excess, mae = :mae, backfilled_at = :at"
                        + " WHERE account_id = :account_id AND diagnosis_id = :id")
                .param("h", horizonDays)
                .param("ret", ret)
                .param("excess", excess)
                .param("mae", mae)
                .param("at", java.time.Instant.now().toString())
                .param("account_id", accountId)
                .param("id", diagnosisId)
                .execute());
        } catch (Exception e) {
            LOG.debug("decision_ledger 回填失败 {}: {}", diagnosisId, e.getMessage());
        }
    }

    /**
     * 一条**已回填**的决策（统计用）。
     *
     * <p>与 {@link PendingDecision} 分开：待回填关心"还没算的"，
     * 统计关心"算完的"，字段集也不同（这里必须有结果字段）。
     */
    public record LedgerRow(String diagnosisId, LocalDate asOf, String market, String ticker,
                            String strategy, String decision, int position, Double confidence,
                            int horizonDays, Double ret, Double excess, Double mae,
                            String quality, Integer coverage, String source) {
        /** 兼容旧构造（测试/旧调用）：默认按诊断样本、可用质量。 */
        public LedgerRow(String diagnosisId, LocalDate asOf, String market, String ticker,
                         String strategy, String decision, int position, Double confidence,
                         int horizonDays, Double ret, Double excess, Double mae) {
            this(diagnosisId, asOf, market, ticker, strategy, decision, position, confidence,
                horizonDays, ret, excess, mae, "OK", 7, "diagnosis");
        }

        /** 兼容质量语义之前的 14 参数构造。 */
        public LedgerRow(String diagnosisId, LocalDate asOf, String market, String ticker,
                         String strategy, String decision, int position, Double confidence,
                         int horizonDays, Double ret, Double excess, Double mae,
                         String quality, Integer coverage) {
            this(diagnosisId, asOf, market, ticker, strategy, decision, position, confidence,
                horizonDays, ret, excess, mae, quality, coverage, "diagnosis");
        }
    }

    /** 已回填的决策（按 asOf 升序，最多 {@code limit} 条）。 */
    public List<LedgerRow> backfilledDecisions(String accountId, int limit) {
        return backfilledDecisions(accountId, null, limit);
    }

    /** 按来源读取已回填决策；source 为 null = 全部（真实诊断 + 回测）。 */
    public List<LedgerRow> backfilledDecisions(String accountId, String source, int limit) {
        return db(accountId).query("SELECT diagnosis_id, as_of, market, ticker, strategy, decision,"
                + " position, confidence, horizon_days, ret_at_horizon, excess_at_horizon, mae,"
                + " quality, coverage, source FROM decision_ledger WHERE account_id = :account_id"
                + " AND backfilled_at IS NOT NULL"
                + " AND (:src IS NULL OR source = :src)"
                + " ORDER BY as_of LIMIT :limit")
            .param("account_id", accountId)
            .param("src", source == null || source.isBlank() ? null : source)
            .param("limit", limit)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(AttributionStore::toLedgerRow)
            .toList();
    }

    private static LedgerRow toLedgerRow(com.jujin.freeway.db.Row row) {
        return new LedgerRow(
            str(row.raw("diagnosis_id")),
            asDate(row.raw("as_of")),
            str(row.raw("market")),
            str(row.raw("ticker")),
            str(row.raw("strategy")),
            str(row.raw("decision")),
            ((Number) row.raw("position")).intValue(),
            dbl(row.raw("confidence")),
            row.raw("horizon_days") == null ? 0 : ((Number) row.raw("horizon_days")).intValue(),
            dbl(row.raw("ret_at_horizon")),
            dbl(row.raw("excess_at_horizon")),
            dbl(row.raw("mae")), qualityOf(row.raw("quality")), row.integer("coverage"),
            str(row.raw("source")));
    }

    private static Double dbl(Object v) {
        return v == null ? null : ((Number) v).doubleValue();
    }

    /** 失效条件种类计数的一行。 */
    public record KindCount(String kind, long n) {}

    /**
     * 累计一次诊断的失效条件种类。
     *
     * @param invalidationJson PM 给的 JSON 数组文本，如 {@code [{"kind":"price_below",...}]}
     */
    public void recordInvalidationKinds(String accountId, String invalidationJson) {
        requireAccount(accountId);
        if (invalidationJson == null || invalidationJson.isBlank()) return;
        var kinds = parseInvalidationKinds(invalidationJson);
        if (kinds.isEmpty()) return;
        try {
            var db = db(accountId);
            // 读改写而不是 upsertClause：后者生成 `n = EXCLUDED.n`（覆盖为 1），
            // 计数器需要的是 `n = n + 1`。账户库单账户单写，冲突面极小。
            for (String kind : kinds) {
                WriteGate.shared().write(() -> {
                    int cur = db.query("SELECT n FROM invalidation_kinds"
                            + " WHERE account_id = :account_id AND kind = :kind")
                        .param("account_id", accountId).param("kind", kind)
                        .one(Integer.class).orElse(0);
                    if (cur == 0) {
                        db.query("INSERT INTO invalidation_kinds (account_id, kind, n)"
                                + " VALUES (:account_id, :kind, 1)")
                            .param("account_id", accountId).param("kind", kind).execute();
                    } else {
                        db.query("UPDATE invalidation_kinds SET n = :n"
                                + " WHERE account_id = :account_id AND kind = :kind")
                            .param("n", cur + 1)
                            .param("account_id", accountId).param("kind", kind).execute();
                    }
                });
            }
        } catch (Exception e) {
            LOG.debug("invalidation_kinds 写入失败（不影响诊断）: {}", e.getMessage());
        }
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

    /** 某账户的失效条件种类分布（按次数降序）。 */
    public List<KindCount> invalidationKinds(String accountId) {
        return db(accountId).query("SELECT kind, n FROM invalidation_kinds"
                + " WHERE account_id = :account_id ORDER BY n DESC")
            .param("account_id", accountId)
            .list(com.jujin.freeway.db.Row.class).stream()
            .map(r -> new KindCount(str(r.raw("kind")), ((Number) r.raw("n")).longValue()))
            .toList();
    }

    /** 全部账户合计（跨账户只统计**种类与次数**，不含任何内容）。 */
    public List<KindCount> invalidationKindsAll(String[] accountIds) {
        var merged = new java.util.LinkedHashMap<String, Long>();
        if (accountIds != null) {
            for (String a : accountIds) {
                if (a == null || a.isBlank()) continue;
                for (var kc : invalidationKinds(a)) {
                    merged.merge(kc.kind(), kc.n(), Long::sum);
                }
            }
        }
        return merged.entrySet().stream()
            .map(e -> new KindCount(e.getKey(), e.getValue()))
            .sorted((x, y) -> Long.compare(y.n(), x.n()))
            .toList();
    }

    /** 已回填条数（观测/测试用）。 */
    public int backfilledCount(String accountId) {
        return db(accountId).query("SELECT COUNT(*) FROM decision_ledger WHERE backfilled_at IS NOT NULL")
            .one(Integer.class).orElse(0);
    }

    /** 已记录决策数（诊断/健康检查用）。 */
    public int decisionCount(String accountId) {
        return db(accountId).query("SELECT COUNT(*) FROM decision_ledger"
                + " WHERE account_id = :account_id")
            .param("account_id", accountId).one(Integer.class).orElse(0);
    }

    private static NodeRun toNodeRun(com.jujin.freeway.db.Row row) {
        return new NodeRun(
            asDate(row.raw("as_of")),
            str(row.raw("market")),
            str(row.raw("ticker")),
            str(row.raw("style")),
            str(row.raw("node")),
            row.raw("label") == null ? null : str(row.raw("label")),
            ((Number) row.raw("elapsed_ms")).longValue(),
            ((Number) row.raw("ok")).intValue() != 0,
            row.raw("error") == null ? null : str(row.raw("error")));
    }

    // ── helpers ─────────────────────────────────────────────

    /** 时间列：ISO 与 {@code yyyy-MM-dd HH:mm:ss} 两种形态都要能吃（H2/SQLite 各写各的）。 */
    private static java.time.Instant asInstant(Object v) {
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

    /** 日期列：SQLite 存 TEXT，H2 存 DATE —— 两种表示都要能吃。 */
    private static LocalDate asDate(Object v) {
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        String s = String.valueOf(v);
        return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /**
     * 情境分桶（SQL 表达式）。分界点写在这里，改口径只影响展示，**不影响已存原始值**。
     */
    public static String bucketExpr(String slice) {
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

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
