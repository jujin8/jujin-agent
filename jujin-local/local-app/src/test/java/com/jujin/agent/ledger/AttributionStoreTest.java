package com.jujin.agent.ledger;


import com.jujin.agent.ledger.model.LedgerModels;
import com.jujin.agent.storage.port.Decision;

import com.jujin.agent.storage.port.NodeRun;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.local.storage.db.AccountDatabases;

/**
 * 归因两表的读写、幂等与**账户隔离**。
 *
 * <p>三条最要紧的性质：
 * <ul>
 *   <li><b>同键覆盖</b>：诊断重跑不得在表里堆重复行 —— 账本是用来算准确率的，
 *       重复行会直接把统计带偏。</li>
 *   <li><b>埋点失败不影响主流程</b>：这两张表是观察手段，不是业务数据；
 *       写盘异常必须被吞掉（记 debug），绝不能让一次诊断因为埋点而失败。</li>
 *   <li><b>账户隔离</b>：A 的账本里不得出现 B 的诊断（2026-11-06 起这些表进了
 *       每账户独立的 `accounts/&lt;id&gt;/account.db`）。</li>
 * </ul>
 */
class AttributionStoreTest {

    private static final LocalDate D = LocalDate.of(2024, 6, 3);

    /** 测试账户（真实目录布局：store/accounts/&lt;id&gt;/account.db）。 */
    private static final String ACC = "local";

    /** 真实解析器 + 临时 homeDir —— 不造假 DB，走与生产一样的路径。 */
    private static AccountDatabases accounts(Path homeDir) {
        return new AccountDatabases(homeDir);
    }

    @Test
    void nodeAttribution_roundTrip_andOverwrite(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        store.recordNode(ACC, new NodeRun(
            D, "CN", "600519", "value", "bull_0", "多头辩论", 1200, true, null));
        store.recordNode(ACC, new NodeRun(
            D, "CN", "600519", "value", "analyst_technical", "市场分析师", 800, true, null));

        var slow = store.slowestNodes(ACC, D, "CN", "600519", "value", 10);
        assertEquals(2, slow.size());
        assertEquals("bull_0", slow.get(0).node(), "按耗时降序：最慢的排第一");
        assertEquals(1200, slow.get(0).elapsedMs());

        // 同键覆盖（重跑幂等）
        store.recordNode(ACC, new NodeRun(
            D, "CN", "600519", "value", "bull_0", "多头辩论", 300, false, "LLM 超时"));
        var again = store.slowestNodes(ACC, D, "CN", "600519", "value", 10);
        assertEquals(2, again.size(), "同键必须覆盖而不是新增");
        assertEquals(300, again.get(1).elapsedMs());
        assertFalse(again.get(1).ok());
        assertEquals("LLM 超时", again.get(1).error());
    }

    /** ticker/style 为空是合法输入（有些场景没有具体标的），不得因此写不进去。 */
    @Test
    void nodeAttribution_toleratesBlankTickerAndStyle(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        store.recordNode(ACC, new NodeRun(
            D, "CN", null, null, "collect", "数据采集", 5000, true, null));

        var rows = store.slowestNodes(ACC, D, "CN", null, null, 5);
        assertEquals(1, rows.size());
        assertEquals("collect", rows.get(0).node());
    }

    /** 超长错误信息截断存储，但不得因此失败。 */
    @Test
    void nodeAttribution_truncatesLongError(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        store.recordNode(ACC, new NodeRun(
            D, "CN", "600519", "value", "pm", "终判", 100, false, "x".repeat(2000)));

        var row = store.slowestNodes(ACC, D, "CN", "600519", "value", 1).get(0);
        assertEquals(512, row.error().length(), "错误信息截到 512");
    }

    @Test
    void decisionLedger_roundTrip_andIdempotent(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        var d1 = new Decision(
            D, "CN", "600519", "value", "value", "BUY", 30, 0.82);

        store.recordDecision(ACC, "CN:600519:value:2024-06-03", d1);
        assertEquals(1, store.decisionCount(ACC));

        // 同 diagnosis_id 重跑 → 覆盖，不新增
        store.recordDecision(ACC, "CN:600519:value:2024-06-03",
            new Decision(D, "CN", "600519", "value", "value", "HOLD", 0, 0.5));
        assertEquals(1, store.decisionCount(ACC), "账本不得因重跑堆重复行");

        var pending = store.pendingBackfill(ACC, D, 10);
        assertEquals(1, pending.size());
        assertEquals("HOLD", pending.get(0).decision(), "覆盖后的值生效");
        assertEquals(0, pending.get(0).position());
    }

    /** 质量字段必须从库里读回来 —— 读回默认 OK 会让失败样本偷偷进胜率。 */
    @Test
    void decisionQualityRoundTrips(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        var d = new Decision(D, "CN", "600519", "value", "value", "HOLD", 0, 0.0);
        store.recordDecision(ACC, "failed", d, "diagnosis", "FAILED", 0, "全部分析师失败");
        store.backfillDecision(ACC, "failed", 120, -0.01, null, null);

        var row = store.backfilledDecisions(ACC, 10).get(0);
        assertEquals("FAILED", row.quality(), "质量不能被读成默认 OK");
        assertEquals(0, row.coverage());
    }

    /** 真实诊断与回测必须能分开读；混在一起会把回测收益冒充实盘准确率。 */
    @Test
    void backfilledDecisionsCanFilterBySource(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        var d = new Decision(D, "CN", "600519", "value", "value", "BUY", 20, 0.8);
        store.recordDecision(ACC, "diag", d, "diagnosis", "OK", 7, "");
        store.recordDecision(ACC, "bt", d, "backtest", "OK", 7, "");
        store.backfillDecision(ACC, "diag", 40, 0.05, 0.01, -0.01);
        store.backfillDecision(ACC, "bt", 40, 0.10, 0.03, -0.02);

        var diagnosis = store.backfilledDecisions(ACC, "diagnosis", 10);
        var backtest = store.backfilledDecisions(ACC, "backtest", 10);

        assertEquals(1, diagnosis.size());
        assertEquals("diagnosis", diagnosis.get(0).source());
        assertEquals(1, backtest.size());
        assertEquals("backtest", backtest.get(0).source());
        assertEquals(2, store.backfilledDecisions(ACC, 10).size(), "旧方法保留全部视图");
    }

    /**
     * **置信度口径归一**：库里两种都存过（诊断 0–100、回测曾写 0–1），
     * 端口只认 0–1。不归一的表现是"校准桶永远为空但 applicable=true"——
     * 看着像"这段历史没有偏差"，实际是单位错了。
     */
    @Test
    void confidenceIsNormalisedToOneScale(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        store.recordDecision(ACC, "diag-80", new Decision(
            D, "CN", "600519", "value", "value", "BUY", 30, 80.0));
        store.recordDecision(ACC, "bt-075", new Decision(
            D, "CN", "000858", "value", "value", "BUY", 30, 0.75));

        var byId = new java.util.HashMap<String, Double>();
        for (var r : store.recentDecisions(ACC, "value", null,
                com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS)) {
            byId.put(r.ticker(), r.confidence());
        }
        assertEquals(0.80, byId.get("600519"), 1e-9, "0–100 口径要除以 100");
        assertEquals(0.75, byId.get("000858"), 1e-9, "已是 0–1 的保持不动");
    }

    /**
     * 读取上限是**统计口径**（{@code MAX_ROWS}），不是一页展示。
     *
     * <p>旧实现写死 500：一次全市场跨年回测就有几千条决策，校准曲线于是静默地
     * 只反映最近几百条，而且每来一天新数据就整体滑动 —— 标签还叫"全量校准"。
     */
    @Test
    void recentDecisionsDoesNotTruncateAtAPageSize(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        var batch = new java.util.ArrayList<LedgerModels.RecordedDecision>();
        for (int i = 0; i < 600; i++) {
            batch.add(new LedgerModels.RecordedDecision("bt-" + i, new Decision(
                D.minusDays(i % 300), "CN", String.format("%06d", i), "momentum", "momentum",
                "BUY", 10, 0.6)));
        }
        store.recordDecisions(ACC, "backtest", batch);

        assertEquals(600, store.recentDecisions(ACC, "momentum", "backtest",
            com.jujin.agent.storage.port.DecisionHistoryPort.MAX_ROWS).size(),
            "统计要全部，不能停在 500");
        assertEquals(com.jujin.agent.storage.port.DecisionHistoryPort.DEFAULT_ROWS,
            store.recentDecisions(ACC, "momentum", "backtest", 0).size(), "不传 limit 用默认条数");
    }

    /** 未回填的决策才能被回填任务捞到；asOf 晚于给定日期的不捞。 */
    @Test
    void pendingBackfill_respectsDateWindow(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        store.recordDecision(ACC, "A", new Decision(
            D.minusDays(10), "CN", "600519", "", "", "BUY", 20, 0.7));
        store.recordDecision(ACC, "B", new Decision(
            D.plusDays(10), "CN", "000858", "", "", "SELL", 0, 0.6));

        var pending = store.pendingBackfill(ACC, D, 10);
        assertEquals(1, pending.size());
        assertEquals("A", pending.get(0).diagnosisId());
    }

    /**
     * **账户隔离** —— 这是 2026-11-06 分库改动的核心承诺。
     *
     * <p>症状级验证：同一 diagnosis_id 在两个账户下各写一条，
     * 两个账户必须各自看到自己的那份，数量都是 1。
     */
    @Test
    void accountsAreIsolated(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        store.recordDecision("alice", "CN:600519:value:2024-06-03",
            new Decision(D, "CN", "600519", "value", "value", "BUY", 30, 0.8));
        store.recordDecision("bob", "CN:600519:value:2024-06-03",
            new Decision(D, "CN", "600519", "value", "value", "SELL", 10, 0.6));

        assertEquals(1, store.decisionCount("alice"));
        assertEquals(1, store.decisionCount("bob"));
        assertEquals("BUY", store.pendingBackfill("alice", D, 10).get(0).decision());
        assertEquals("SELL", store.pendingBackfill("bob", D, 10).get(0).decision());
        assertEquals(0, store.decisionCount("carol"), "没写过账的账户应为空");
    }

    /** 账户 id 为空要显式报错 —— 跨账户读写在语义上不成立，不能靠默认值兜。 */
    @Test
    void blankAccountIsRejected(@TempDir Path dir) {
        var store = new AttributionStore(accounts(dir));
        assertThrows(IllegalArgumentException.class,
            () -> store.decisionCount(""));
        assertThrows(IllegalArgumentException.class,
            () -> store.recordNode(null, new NodeRun(
                D, "CN", "600519", "value", "x", "y", 1, true, null)));
    }

    /** 表结构自建 + 版本键落库（重开库不重建、版本一致）。 */
    @Test
    void schemasAreCreatedAndVersioned(@TempDir Path dir) throws Exception {
        var resolver = accounts(dir);
        new AttributionStore(resolver);   // 构造即建表
        var db = resolver.forAccount(AttributionStore.DEFAULT_ACCOUNT);
        assertEquals(AttributionStore.SCHEMA_VERSION,
            com.jujin.agent.config.StoreFormat.dbVersion(db, "schema:node_attribution"));
        assertEquals(AttributionStore.SCHEMA_VERSION,
            com.jujin.agent.config.StoreFormat.dbVersion(db, "schema:decision_ledger"));

        // 重开（新解析器）仍可用：IF NOT EXISTS 幂等
        var store2 = new AttributionStore(accounts(dir));
        assertEquals(0, store2.decisionCount(ACC));
    }

    /** 埋点写失败不得抛给调用方（观察手段不该影响业务）。 */
    @Test
    void recordFailures_areSwallowed(@TempDir Path dir) throws Exception {
        var resolver = accounts(dir);
        var store = new AttributionStore(resolver);
        var db = resolver.forAccount(ACC);
        db.execute("DROP TABLE node_attribution");   // 制造写失败
        assertDoesNotThrow(() -> store.recordNode(ACC, new NodeRun(
            D, "CN", "600519", "value", "x", "y", 1, true, null)));
        db.execute("DROP TABLE decision_ledger");
        assertDoesNotThrow(() -> store.recordDecision(ACC, "id", new Decision(
            D, "CN", "600519", "", "", "BUY", 1, 0.5)));
    }

    /** 退场表 `shadow_turn` 启动即被清理（幂等）。 */
    @Test
    void legacyShadowTableIsDropped(@TempDir Path dir) throws Exception {
        var resolver = accounts(dir);
        var db = resolver.forAccount(AttributionStore.DEFAULT_ACCOUNT);
        db.execute("CREATE TABLE shadow_turn (id INTEGER PRIMARY KEY, x TEXT)");
        db.execute("INSERT INTO shadow_turn (x) VALUES ('stale')");
        resolver.close();                 // 丢弃已打开的连接，下一次 open 才会重新迁移+清理
        new AttributionStore(accounts(dir));   // 打开账户库即清理退场表
        var reopened = accounts(dir).forAccount(AttributionStore.DEFAULT_ACCOUNT);
        var exists = reopened.query("SELECT COUNT(*) FROM sqlite_master"
            + " WHERE type='table' AND name='shadow_turn'").one(Integer.class).orElse(-1);
        assertEquals(0, exists, "shadow_turn 应被 DROP");

        assertDoesNotThrow(() -> new AttributionStore(accounts(dir)));
    }

    @Test
    void slowestNodes_emptyWhenNoData(@TempDir Path dir) throws Exception {
        var store = new AttributionStore(accounts(dir));
        assertEquals(List.of(), store.slowestNodes(ACC, D, "CN", "600519", "value", 5));
    }
}
