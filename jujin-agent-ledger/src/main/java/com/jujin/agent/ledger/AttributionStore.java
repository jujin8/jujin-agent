package com.jujin.agent.ledger;

import com.jujin.agent.storage.db.AccountDatabasePort;
import com.jujin.agent.storage.port.Decision;
import com.jujin.agent.storage.port.DecisionHistoryPort;
import com.jujin.agent.storage.port.NodeRun;
import com.jujin.agent.storage.port.RoleOpinion;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 归因埋点存储 —— 三张表，回答三个不同的问题。
 *
 * <table>
 *   <tr><th>表</th><th>回答什么</th><th>谁写</th></tr>
 *   <tr><td>{@code node_attribution}</td><td>"这次诊断哪一步慢/哪一步失败"</td>
 *       <td>DAG 节点拦截器（与有无 SSE 监听器无关）</td></tr>
 *   <tr><td>{@code decision_ledger}</td><td>"我当时的判断，后来对不对"</td>
 *       <td>诊断落库时写一行；收益回填在 Phase 3</td></tr>
 *   <tr><td>{@code role_verdict}</td><td>"各分析师当时的立场，后来准不准"</td>
 *       <td>诊断落库时写；回填后按角色 × 立场统计</td></tr>
 * </table>
 *
 * <p><b>为什么要单独一张账本表而不是从诊断历史推算</b>：诊断历史是 append-only 的
 * 结论快照，而账本要能被**回填**（写入 T+N 的真实走势）并长期累积统计 ——
 * 两种写模式（只追加 vs 原地回填）不该混在一张表里。
 *
 * <p><b>回填字段先留空是刻意的</b>：诊断当天不可能知道未来收益。表结构与写入
 * 在 Phase 1 就位，Phase 3 只补回填任务，避免那时再改表（0.x 不承诺回滚）。
 *
 * <h3>本类的分工</h3>
 * 这里只保留<b>端口实现与类型契约</b>（records 是跨模块 API）。SQL 与容错规则分给：
 * <ul>
 *   <li>{@link RoleVerdictTable} — 立场写入、待判、回填、样本与统计</li>
 *   <li>{@link NodeAttributionTable} — 节点耗时写入与两种聚合</li>
 *   <li>{@link DecisionLedgerTable} — 决策写入、批量写、T+N 回填、计数</li>
 *   <li>{@link DecisionLedgerQueries} — 最近决策、待回填、已回填履历</li>
 *   <li>{@link InvalidationKindsTable} — 失效条件种类计数</li>
 *   <li>{@link AttributionDb} — 账户库解析与列值归一</li>
 * </ul>
 */
public final class AttributionStore implements AttributionStorePort {

    private static final Logger LOG = LoggerFactory.getLogger(AttributionStore.class);

    /** 表结构版本（见 {@link com.jujin.agent.storage.StoreFormat}）。 */
    public static final int SCHEMA_VERSION = 1;

    /** 单账户部署下的默认账户 id（与 `Accounts` 的 local 一致）。 */
    public static final String DEFAULT_ACCOUNT = com.jujin.agent.storage.AccountContext.LOCAL_ID;

    /** 账户库解析器 —— 每个 accountId 一个独立 sqlite 文件。 */
    private final AccountDatabasePort accounts;

    private final AttributionDb db;
    private final RoleVerdictTable roleVerdict;
    private final NodeAttributionTable nodes;
    private final DecisionLedgerTable ledger;
    private final DecisionLedgerQueries ledgerQueries;
    private final InvalidationKindsTable invalidation;

    @Inject
    public AttributionStore(AccountDatabasePort accounts) {
        this.accounts = accounts;
        this.db = new AttributionDb(accounts);
        this.roleVerdict = new RoleVerdictTable(db);
        this.nodes = new NodeAttributionTable(db);
        this.ledger = new DecisionLedgerTable(db);
        this.ledgerQueries = new DecisionLedgerQueries(db);
        this.invalidation = new InvalidationKindsTable(db);
        // 只做"默认账户"的建库+迁移；其余账户在首次访问时惰性建（不留空库）
        accounts.forAccount(DEFAULT_ACCOUNT);
    }

    // ═══════════════════════════════════════════════════════════
    // 类型契约（跨模块引用的是这些 record）
    // ═══════════════════════════════════════════════════════════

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

    /** 单条角色判责样本（心法生成/时间外检验用）。 */
    public record RoleSample(String diagnosisId, LocalDate asOf, double ret, boolean hit) {}

    /**
     * 角色判责汇总（按角色 × 立场）。
     *
     * @param kind {@code directional} = 多/空方向判断（真正的"准不准"）；
     *             {@code neutral-band} = 中性立场的"噪声带"命中（衡量的是市场平静度，
     *             **不是角色的判断准确率** —— 混进同一个命中率会把统计带偏，实测中性组只有 7–22%）
     */
    public record RoleStats(String role, String stance, String kind, int samples, int hits,
                            double hitRate, double avgRet, boolean sufficient) {}

    /** 一次诊断的四个定位键（同一次诊断的节点共享它）。 */
    public record RunKey(LocalDate asOf, String market, String ticker, String style) {}

    /** 单个节点的跨诊断均值。 */
    public record NodeCost(String node, String label, double avgMs, long runs, long failures) {}

    /** 一条待写入的决策（{@code diagnosisId} 由调用方保证唯一）。 */
    public record RecordedDecision(String diagnosisId, Decision decision) { }

    /**
     * 待回填的一条决策。
     *
     * <p><b>confidence 口径：0–100</b>（与诊断侧 {@code Integer 0-100} 一致）。
     * 历史上曾有 0–1 的写入，真实库里两种并存过 —— 统计侧已做归一兼容，
     * 新代码一律 0–100。
     *
     * @param horizonDays 到期天数；null 表示尚未确定（由回填任务按策略决定并写回）
     */
    public record PendingDecision(String diagnosisId, LocalDate asOf, String market,
                                  String ticker, String strategy, String decision,
                                  int position, Double confidence, Integer horizonDays,
                                  String quality, Integer coverage) {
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
    }

    /** 失效条件种类计数的一行。 */
    public record KindCount(String kind, long n) {}

    // ═══════════════════════════════════════════════════════════
    // 静态契约（工具/测试直接引用）
    // ═══════════════════════════════════════════════════════════

    /**
     * 情境分桶（SQL 表达式）。分界点写在这里，改口径只影响展示，**不影响已存原始值**。
     */
    public static String bucketExpr(String slice) {
        return AttributionDb.bucketExpr(slice);
    }

    /**
     * 置信度归一：&gt;1 视为 0–100 口径除以 100。
     *
     * <p>为什么不在写侧一次改干净：历史行两种口径并存，读侧归一才能同时兼容；
     * 写侧新数据统一写 0–100（与诊断一致），归一只会把它换算成 0–1。
     */
    static Double normalizeConfidence(Object raw) {
        return AttributionDb.normalizeConfidence(raw);
    }

    /**
     * 抽取 kinds（去重、规整）。解析失败返回空而不是猜一个 {@code event}。
     */
    static List<String> parseInvalidationKinds(String invalidationJson) {
        return AttributionDb.parseInvalidationKinds(invalidationJson);
    }

    // ═══════════════════════════════════════════════════════════
    // role_verdict —— 各分析师当时的观点（事后判责）
    // ═══════════════════════════════════════════════════════════

    /**
     * 记录各角色观点（与账本同一个 {@code diagnosis_id}）。
     *
     * <p>幂等：同一诊断重跑会覆盖同 {@code (diagnosis_id, role)} 的立场与摘要，
     * 不会堆重复行 —— 重复行会把命中率带偏。
     */
    @Override
    public void recordRoleOpinions(String accountId, String diagnosisId, RoleOpinion o) {
        roleVerdict.record(accountId, diagnosisId, o);
    }

    @Override
    public List<PendingRole> pendingRoleVerdicts(String accountId, LocalDate before, int limit) {
        return roleVerdict.pending(accountId, before, limit);
    }

    /** 回填一条角色判责（方向是否站对；null = 数据不足）。 */
    @Override
    public void backfillRoleVerdict(String accountId, String diagnosisId, String role,
                                    int horizon, Double ret, Boolean directionHit,
                                    Double score, String verdict, RoleContext ctx) {
        roleVerdict.backfill(accountId, diagnosisId, role, horizon, ret, directionHit,
            score, verdict, ctx);
    }

    /** 某角色某立场的全部已判样本（按日期升序 —— 时间外检验要求有序）。 */
    @Override
    public List<RoleSample> roleSamples(String accountId, String role, String stance) {
        return roleVerdict.samples(accountId, role, stance);
    }

    @Override
    public List<RoleStats> roleStats(String accountId) {
        return roleVerdict.stats(accountId);
    }

    /**
     * @param slice {@code none} / {@code pos}（250日位置）/ {@code trend}（20日趋势）/
     *              {@code vol}（20日波动）
     *
     * <p>分桶在查询时做而不是写入时：口径会变，原始值不该被档位锁死。
     */
    @Override
    public List<RoleStats> roleStats(String accountId, String slice) {
        return roleVerdict.stats(accountId, slice);
    }

    // ═══════════════════════════════════════════════════════════
    // node_attribution —— 一次节点执行的记录
    // ═══════════════════════════════════════════════════════════

    /**
     * 记录一次节点执行（同 {@code (as_of, market, ticker, style, node)} 覆盖 —— 重跑幂等）。
     *
     * <p>失败不抛出：埋点绝不能因为写盘问题影响诊断本身。
     */
    @Override
    public void recordNode(String accountId, NodeRun run) {
        nodes.record(accountId, run);
    }

    /** 某次诊断的节点明细（按耗时降序 —— 直接回答"哪一步慢"）。 */
    @Override
    public List<NodeRun> slowestNodes(String accountId, LocalDate asOf, String market,
                                      String ticker, String style, int limit) {
        return nodes.slowest(accountId, asOf, market, ticker, style, limit);
    }

    /**
     * **最近一次**诊断的定位键（{@link #slowestNodes} 要四个精确键，用户只知道"上次"）。
     *
     * @param ticker 只看某只票；null/空 = 全局最近一次
     */
    @Override
    public Optional<RunKey> latestRun(String accountId, String ticker) {
        return nodes.latest(accountId, ticker);
    }

    /**
     * **跨诊断**的节点平均耗时（降序）。
     *
     * <p>回答的是另一个问题：{@code slowestNodes} 说"这一次哪步慢"，
     * 这里说"**一直**慢在哪" —— 单次异常与系统性瓶颈的处置完全不同。
     */
    @Override
    public List<NodeCost> avgNodeCost(String accountId, int limit) {
        return nodes.avgCost(accountId, limit);
    }

    /** 诊断次数（观测/测试用）。 */
    @Override
    public int runCount(String accountId) {
        return nodes.runCount(accountId);
    }

    // ═══════════════════════════════════════════════════════════
    // decision_ledger —— 决策账本
    // ═══════════════════════════════════════════════════════════

    /**
     * 最近的决策（含回填结果），按日期倒序；默认只看真实诊断
     * （回测判断不该混进 PM 校准）。
     *
     * <p>回填字段**原样透出 null**：未回填 ≠ 收益 0。统计侧必须分开算，
     * 否则"刚下的判断"会被当成"零收益"拉低平均。
     */
    @Override
    public List<DecisionHistoryPort.DecisionRecord> recentDecisions(
            String accountId, String style, String source, int limit) {
        return ledgerQueries.recentDecisions(accountId, style, source, limit);
    }

    /**
     * 记录一次决策（同 {@code diagnosis_id} 幂等）。
     *
     * <p>{@code diagnosis_id} 由调用方给（通常是"市场+标的+风格+日期"的稳定拼法），
     * 这样同一天重跑不会在账本里堆重复行 —— 账本是用来统计准确率的，重复行会把统计带偏。
     */
    @Override
    public void recordDecision(String accountId, String diagnosisId, Decision d) {
        ledger.record(accountId, diagnosisId, d);
    }

    /**
     * 批量写决策（回测用）—— 一次事务写一批。
     *
     * <p>回测一次能产生几千条判断，逐条 {@code INSERT} 会让整轮回测被 I/O 拖垮。
     * 幂等口径不变：同一 {@code diagnosisId} 覆盖。
     */
    @Override
    public void recordDecisions(String accountId, String source, List<RecordedDecision> batch) {
        ledger.recordBatch(accountId, source, batch);
    }

    @Override
    public void recordDecision(String accountId, String diagnosisId, Decision d, String source) {
        ledger.record(accountId, diagnosisId, d, source);
    }

    /** 带质量/覆盖度的写入（诊断路径用；失败诊断保留审计但不进胜率）。 */
    @Override
    public void recordDecision(String accountId, String diagnosisId, Decision d, String source,
                               String quality, Integer coverage, String qualityReason) {
        ledger.record(accountId, diagnosisId, d, source, quality, coverage, qualityReason);
    }

    /**
     * 待回填的决策。
     *
     * @param before 只取 {@code asOf <= before} 的（确保已过最短观察期）
     */
    @Override
    public List<PendingDecision> pendingBackfill(String accountId, LocalDate before, int limit) {
        return ledgerQueries.pending(accountId, before, limit);
    }

    /**
     * 回填一条决策的结果。
     *
     * <p><b>只写"能算出来的"</b>：{@code ret}/{@code excess}/{@code mae} 允许为 null，
     * 表示"数据不足"。**绝不填 0** —— 0 会被统计读成"持平"，把"不知道"变成"确定"。
     *
     * <p>幂等：同 {@code diagnosis_id} 覆盖；{@code backfilled_at} 也一并刷新，
     * 便于"发现口径错误后重跑"（重跑等于显式覆盖，而不是往库里塞第二行）。
     */
    @Override
    public void backfillDecision(String accountId, String diagnosisId, int horizonDays,
                                 Double ret, Double excess, Double mae) {
        ledger.backfill(accountId, diagnosisId, horizonDays, ret, excess, mae);
    }

    /** 已回填的决策（按 asOf 升序，最多 {@code limit} 条）。 */
    @Override
    public List<LedgerRow> backfilledDecisions(String accountId, int limit) {
        return ledgerQueries.backfilled(accountId, limit);
    }

    /** 按来源读取已回填决策；source 为 null = 全部（真实诊断 + 回测）。 */
    @Override
    public List<LedgerRow> backfilledDecisions(String accountId, String source, int limit) {
        return ledgerQueries.backfilled(accountId, source, limit);
    }

    /**
     * 累计一次诊断的失效条件种类。
     *
     * @param invalidationJson PM 给的 JSON 数组文本，如 {@code [{"kind":"price_below",...}]}
     */
    @Override
    public void recordInvalidationKinds(String accountId, String invalidationJson) {
        invalidation.record(accountId, invalidationJson);
    }

    /** 某账户的失效条件种类分布（按次数降序）。 */
    @Override
    public List<KindCount> invalidationKinds(String accountId) {
        return invalidation.kinds(accountId);
    }

    /** 全部账户合计（跨账户只统计**种类与次数**，不含任何内容）。 */
    @Override
    public List<KindCount> invalidationKindsAll(String[] accountIds) {
        return invalidation.kindsAll(accountIds);
    }

    /** 已回填条数（观测/测试用）。 */
    @Override
    public int backfilledCount(String accountId) {
        return ledger.backfilledCount(accountId);
    }

    /** 已记录决策数（诊断/健康检查用）。 */
    @Override
    public int decisionCount(String accountId) {
        return ledger.decisionCount(accountId);
    }
}
