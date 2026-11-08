package com.jujin.agent.data.db;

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
public final class AttributionStore {

    private static final Logger LOG = LoggerFactory.getLogger(AttributionStore.class);

    /** 表结构版本（见 {@link com.jujin.agent.data.StoreFormat}）。 */
    public static final int SCHEMA_VERSION = 1;

    private static final String DDL_NODE = """
        CREATE TABLE IF NOT EXISTS node_attribution (
            account_id  VARCHAR(64)  NOT NULL,
            as_of       DATE         NOT NULL,
            market      VARCHAR(8)   NOT NULL,
            ticker      VARCHAR(16)  NOT NULL DEFAULT '',
            style       VARCHAR(32)  NOT NULL DEFAULT '',
            node        VARCHAR(64)  NOT NULL,
            label       VARCHAR(128),
            elapsed_ms  INTEGER      NOT NULL,
            ok          INTEGER      NOT NULL,
            error       VARCHAR(512),
            created_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (account_id, as_of, market, ticker, style, node)
        )""";

    private static final String DDL_LEDGER = """
        CREATE TABLE IF NOT EXISTS decision_ledger (
            account_id          VARCHAR(64)  NOT NULL DEFAULT 'local',
            diagnosis_id        VARCHAR(64)  NOT NULL,
            as_of               DATE         NOT NULL,
            market              VARCHAR(8)   NOT NULL,
            ticker              VARCHAR(16)  NOT NULL,
            style               VARCHAR(32)  NOT NULL DEFAULT '',
            strategy            VARCHAR(32)  NOT NULL DEFAULT '',
            decision            VARCHAR(16)  NOT NULL,
            position            INTEGER      NOT NULL DEFAULT 0,
            confidence          DOUBLE,
            horizon_days        INTEGER,
            ret_at_horizon      DOUBLE,
            excess_at_horizon   DOUBLE,
            mae                 DOUBLE,
            backfilled_at       TIMESTAMP,
            created_at          TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (account_id, diagnosis_id)
        )""";

    private static final String IDX_NODE_ASOF =
        "CREATE INDEX IF NOT EXISTS idx_node_attr_asof"
            + " ON node_attribution(account_id, as_of, node)";
    /**
     * **角色级判责**（`role_verdict`）—— 每个分析师当时说了什么，事后对不对。
     *
     * <h2>为什么必须落库，不能只留在记忆文件里</h2>
     * 角色观点原来只在 `PastEntry.reportsJson`（`DiagnosisMemory` 的**滚动子集**，
     * 超上限/过期就 rotate 掉）。于是"技术面分析师准不准"根本算不出来 ——
     * 这是"分析师是僵尸"的结构性原因：**出庭记录只存在易失层**。
     *
     * <h2>主键与账本对齐</h2>
     * `(account_id, diagnosis_id, role)`：判责一次算全部角色，
     * 不会出现"决策已判责但角色没判"的错位。
     *
     * <h2>判据：**方向为主**（用户 2026-11-07 裁决）</h2>
     * 涨多少无法预判，所以只看"到 horizon 时是否还站在自己那一侧"：
     * bullish → ret > 0；bearish → ret < 0；neutral → |ret| 在噪声带内。
     * `score` 保留 0.7×方向 + 0.3×幅度 的加权（方向占绝对主导）。
     */
    private static final String DDL_ROLE_VERDICT = """
        CREATE TABLE IF NOT EXISTS role_verdict (
            account_id        VARCHAR(64)  NOT NULL DEFAULT 'local',
            diagnosis_id      VARCHAR(64)  NOT NULL,
            role              VARCHAR(32)  NOT NULL,
            as_of             DATE         NOT NULL,
            market            VARCHAR(8)   NOT NULL,
            ticker            VARCHAR(16)  NOT NULL,
            stance            VARCHAR(16)  NOT NULL,
            summary           VARCHAR(512),
            horizon_days      INTEGER,
            ret_at_horizon    DOUBLE,
            direction_hit     BOOLEAN,
            score             DOUBLE,
            verdict           VARCHAR(16),
            -- 情境（**只用 as_of 当时的数据算**，回填时写；不偷看未来）
            ctx_pos_pct       DOUBLE,   -- 收盘在 250 日区间的位置 0–100
            ctx_trend20       DOUBLE,   -- 个股 20 日涨跌幅
            ctx_mkt_trend20   DOUBLE,   -- 基准（沪深300）20 日涨跌幅
            ctx_vol20         DOUBLE,   -- 个股 20 日收益率标准差
            backfilled_at     TIMESTAMP,
            created_at        TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (account_id, diagnosis_id, role)
        )""";

    private static final String IDX_ROLE_PENDING =
        "CREATE INDEX IF NOT EXISTS idx_role_pending"
            + " ON role_verdict(account_id, backfilled_at, as_of)";
    private static final String IDX_ROLE_STATS =
        "CREATE INDEX IF NOT EXISTS idx_role_stats"
            + " ON role_verdict(account_id, role, stance)";

    private static final String IDX_LEDGER_ASOF =
        "CREATE INDEX IF NOT EXISTS idx_ledger_asof"
            + " ON decision_ledger(account_id, as_of, ticker)";
    /**
     * 失效条件**种类**计数（不存内容）—— 回答"有多少条件机器可自动判定"。
     *
     * <p>为什么不直接扫历史文件：历史是 per (market, code) 的 JSONL，
     * 统计要全量扫盘；这里是 O(1) 的计数，且天然跟着诊断一起累积。
     */
    private static final String DDL_INVALIDATION = """
        CREATE TABLE IF NOT EXISTS invalidation_kinds (
            account_id  VARCHAR(64)  NOT NULL,
            kind        VARCHAR(32)  NOT NULL,
            n           INTEGER      NOT NULL DEFAULT 0,
            PRIMARY KEY (account_id, kind)
        )""";

    private static final String IDX_LEDGER_PENDING =
        "CREATE INDEX IF NOT EXISTS idx_ledger_pending"
            + " ON decision_ledger(account_id, backfilled_at, as_of)";

    /** 账户库解析器 —— 每个 accountId 一个独立 sqlite 文件。 */
    private final AccountDatabases accounts;

    @Inject
    public AttributionStore(AccountDatabases accounts) {
        this.accounts = accounts;
        // 只做"默认账户"的建表；其余账户在首次访问时惰性建（不留空库）
        ensureTables(accounts.forAccount(DEFAULT_ACCOUNT));
    }

    /** 单账户部署下的默认账户 id（与 `Accounts` 的 local 一致）。 */
    public static final String DEFAULT_ACCOUNT = com.jujin.agent.data.AccountContext.LOCAL_ID;

    /**
     * 已建过表的账户。
     *
     * <p>账户库是**惰性创建**的（不为没诊断过的账户留空库），所以建表也必须跟着惰性 ——
     * 只在构造时给默认账户建表，新账户会拿到一个**没有表**的库，
     * 写入失败还被"埋点不抛"的设计吞掉：诊断照常完成，归因/账本永远为空。
     * 这个坑是 `accountsAreIsolated` 测试抓出来的。
     */
    private final java.util.Set<String> initialized = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 某账户的库连接。
     *
     * <p>调用方**必须**传真实 accountId：跨账户读写是数据事故，不能靠默认值兜。
     */
    private Database db(String accountId) {
        requireAccount(accountId);
        var db = accounts.forAccount(accountId);
        if (initialized.add(accountId)) {
            ensureTables(db);
        }
        return db;
    }

    /** 账户 id 校验 —— **在任何 try/catch 之前**，因为它是编程错误不是瞬时故障。 */
    private static void requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不能为空（跨账户读写在语义上不成立）");
        }
    }

    private void ensureTables(Database db) {
        db.execute(DDL_NODE);
        db.execute(DDL_LEDGER);
        db.execute(IDX_NODE_ASOF);
        db.execute(IDX_LEDGER_ASOF);
        db.execute(IDX_LEDGER_PENDING);
        db.execute(DDL_INVALIDATION);
        db.execute(DDL_ROLE_VERDICT);
        ensureColumns(db, "role_verdict", java.util.Map.of(
            "ctx_pos_pct", "DOUBLE", "ctx_trend20", "DOUBLE",
            "ctx_mkt_trend20", "DOUBLE", "ctx_vol20", "DOUBLE"));
        db.execute(IDX_ROLE_PENDING);
        db.execute(IDX_ROLE_STATS);
        com.jujin.agent.data.StoreFormat.ensureDbVersion(db, "schema:node_attribution", SCHEMA_VERSION);
        com.jujin.agent.data.StoreFormat.ensureDbVersion(db, "schema:decision_ledger", SCHEMA_VERSION);
        com.jujin.agent.data.StoreFormat.ensureDbVersion(db, "schema:role_verdict", SCHEMA_VERSION);
        LegacyTables.cleanup(db);
        LOG.info("归因表已就绪（node_attribution / decision_ledger / role_verdict, schema v{}）",
            SCHEMA_VERSION);
    }


    /** 幂等补列（SQLite 不支持 ADD COLUMN IF NOT EXISTS，用 PRAGMA 自省）。 */
    private void ensureColumns(Database db, String table, java.util.Map<String, String> columns) {
        var existing = new java.util.HashSet<String>();
        try {
            for (var r : db.query("PRAGMA table_info(" + table + ")")
                    .list(com.jujin.freeway.db.Row.class)) {
                existing.add(r.string("name"));
            }
        } catch (RuntimeException e) {
            return;   // 表还不存在：DDL 之后会建
        }
        columns.forEach((name, ddl) -> {
            if (existing.contains(name)) return;
            try {
                db.query("ALTER TABLE " + table + " ADD COLUMN " + name + " " + ddl).execute();
                LOG.info("[attribution] 补列 {}.{}", table, name);
            } catch (RuntimeException e) {
                LOG.warn("[attribution] 补列失败 {}.{}: {}", table, name, e.getMessage());
            }
        });
    }

    // ═══════════════════════════════════════════════════════════
    // role_verdict —— 各分析师当时的观点（事后判责）
    // ═══════════════════════════════════════════════════════════

    /** 一个角色在某次诊断里的立场。`stance` 归一成 BULLISH / BEARISH / NEUTRAL。 */
    public record RoleOpinion(LocalDate asOf, String market, String ticker,
                              String role, String stance, String summary) {}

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
    public record NodeRun(LocalDate asOf, String market, String ticker, String style,
                          String node, String label, long elapsedMs, boolean ok, String error) {}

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

    /** 一条决策（诊断落库时写入；收益字段当天为空，Phase 3 回填）。 */
    public record Decision(LocalDate asOf, String market, String ticker, String style,
                           String strategy, String decision, int position, Double confidence) {}

    /**
     * 记录一次决策（同 {@code diagnosis_id} 幂等）。
     *
     * <p>{@code diagnosis_id} 由调用方给（通常是"市场+标的+风格+日期"的稳定拼法），
     * 这样同一天重跑不会在账本里堆重复行 —— 账本是用来统计准确率的，重复行会把统计带偏。
     */
    public void recordDecision(String accountId, String diagnosisId, Decision d) {
        requireAccount(accountId);
        try {
            var db = db(accountId);
            WriteGate.shared().write(() -> db.query(
                    "INSERT INTO decision_ledger (account_id, diagnosis_id, as_of, market, ticker,"
                        + " style, strategy, decision, position, confidence)"
                        + " VALUES (:account_id, :id, :as_of, :market, :ticker, :style, :strategy,"
                        + " :decision, :position, :confidence)"
                        + db.dialect().upsertClause(List.of("account_id", "diagnosis_id"),
                            List.of("decision", "position", "confidence")))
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
                                  int position, Double confidence, Integer horizonDays) {}

    /**
     * 待回填的决策。
     *
     * @param before 只取 {@code asOf <= before} 的（确保已过最短观察期）
     */
    public List<PendingDecision> pendingBackfill(String accountId, LocalDate before, int limit) {
        return db(accountId).query("SELECT diagnosis_id, as_of, market, ticker, strategy, decision,"
                + " position, confidence, horizon_days"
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
            h == null ? null : ((Number) h).intValue());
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
                            int horizonDays, Double ret, Double excess, Double mae) {}

    /** 已回填的决策（按 asOf 升序，最多 {@code limit} 条）。 */
    public List<LedgerRow> backfilledDecisions(String accountId, int limit) {
        return db(accountId).query("SELECT diagnosis_id, as_of, market, ticker, strategy, decision,"
                + " position, confidence, horizon_days, ret_at_horizon, excess_at_horizon, mae"
                + " FROM decision_ledger WHERE account_id = :account_id"
                + " AND backfilled_at IS NOT NULL"
                + " ORDER BY as_of LIMIT :limit")
            .param("account_id", accountId).param("limit", limit)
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
            dbl(row.raw("mae")));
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
