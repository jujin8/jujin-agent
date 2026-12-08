package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.storage.port.NodeRun;

import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `get_diagnosis_timing` —— 把 `node_attribution` 从死数据变成能回答的问题。
 *
 * <p>三类必须钉住的语义：
 * <ol>
 *   <li>**没记录就说没有**，不给空表</li>
 *   <li>**失败节点要单独标出**（耗时归因不只看慢，也看错）</li>
 *   <li>**只有 1 次记录时不给"平均榜"** —— 单次数字是环境波动，当架构结论会误导</li>
 * </ol>
 */
class DiagnosisTimingTest {

    private static DiagnosisPort unusedPort() {
        return new DiagnosisPort() {
            @Override public DiagnosisResult light(String account, String c, Market m, String s,
                                                   DiagnosisEvent.Listener l) { return null; }
            @Override public DiagnosisResult full(String account, String c, Market m, String s,
                                                  DiagnosisEvent.Listener l) { return null; }
        };
    }

    private static Database sqlite(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    private static void node(AttributionStore store, LocalDate d, String ticker,
                            String node, long ms, boolean ok, String error) {
        store.recordNode("local", new NodeRun(d, "CN", ticker, "value",
            node, node, ms, ok, error));
    }

    private static Tool tool(AttributionStore store) {
        return new DiagnosisAbility(unusedPort(), store)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_diagnosis_timing")).findFirst().orElseThrow();
    }

    @Test
    void isReadOnly() {
        var t = tool(null);
        assertEquals(Sensitivity.READ, t.sensitivity());
        assertNotNull(t.spec().whenToUse());
    }

    /** 没有任何记录 → 明说"还没有"，不是空表。 */
    @Test
    void noRecordsSaysSo(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            String out = tool(new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir))).invoke(Map.of()).text();
            assertTrue(out.contains("还没有节点归因记录"), out);
        } finally {
            db.close();
        }
    }

    /** 未装配（store 为 null）要说部署问题，不是 NPE。 */
    @Test
    void missingStoreSaysDeploymentIssue() throws Exception {
        String out = tool(null).invoke(Map.of()).text();
        assertTrue(out.contains("未装配"), out);
    }

    /** 最近一次：按耗时降序列出，并给出占比。 */
    @Test
    void listsSlowestNodesOfLatestRun(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            LocalDate d = LocalDate.of(2024, 6, 3);
            node(store, d, "600519", "plan", 86_688, true, null);
            node(store, d, "600519", "manager", 63_082, true, null);
            node(store, d, "600519", "pm", 52_291, true, null);

            String out = tool(store).invoke(Map.of("code", "600519")).text();
            assertTrue(out.contains("600519"), out);
            assertTrue(out.contains("86.7s"), "最长节点要显示秒: " + out);
            int plan = out.indexOf("86.7s");
            int manager = out.indexOf("63.1s");
            assertTrue(plan < manager, "必须按耗时降序: " + out);
            assertTrue(out.contains("%"), "要给出占比: " + out);
        } finally {
            db.close();
        }
    }

    /** 失败节点要标出来 —— 耗时归因也要看"错在哪一步"。 */
    @Test
    void failedNodesAreFlagged(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            LocalDate d = LocalDate.of(2024, 6, 3);
            node(store, d, "600519", "observer", 1_200, false, "LLM timeout");
            node(store, d, "600519", "plan", 5_000, true, null);

            String out = tool(store).invoke(Map.of()).text();
            assertTrue(out.contains("失败 1 个"), out);
            assertTrue(out.contains("LLM timeout"), "要带错误信息: " + out);
        } finally {
            db.close();
        }
    }

    /** 只有 1 次记录 → 不给平均榜（单次是环境波动，不是架构结论）。 */
    @Test
    void singleRunDoesNotPrintAverageBoard(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            node(store, LocalDate.of(2024, 6, 3), "600519", "plan", 5_000, true, null);

            String out = tool(store).invoke(Map.of()).text();
            // 「还算不出平均耗时排行」里也含这个词 —— 用只在该榜出现时才有的说法断言
            assertFalse(out.contains("系统性瓶颈"), "1 次不该给平均榜: " + out);
            assertFalse(out.contains("跨 1 次"), out);
            assertTrue(out.contains("只有 1 次诊断记录"), out);
        } finally {
            db.close();
        }
    }

    /** 多次记录 → 给平均榜（系统性瓶颈）。 */
    @Test
    void multipleRunsPrintAverageBoard(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            node(store, LocalDate.of(2024, 6, 3), "600519", "plan", 10_000, true, null);
            node(store, LocalDate.of(2024, 6, 4), "000001", "plan", 30_000, true, null);

            String out = tool(store).invoke(Map.of()).text();
            assertTrue(out.contains("平均耗时排行"), out);
            assertTrue(out.contains("跨 2 次诊断"), out);
            assertTrue(out.contains("系统性瓶颈"), "要说明平均榜的意义: " + out);
        } finally {
            db.close();
        }
    }

    /** 指定 code 但没它的记录 → 明说，不回落到全局最近一次。 */
    @Test
    void unknownCodeDoesNotFallBackToGlobal(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            node(store, LocalDate.of(2024, 6, 3), "600519", "plan", 5_000, true, null);

            String out = tool(store).invoke(Map.of("code", "999999")).text();
            assertTrue(out.contains("没有 999999"), "不能静默换成别的票: " + out);
        } finally {
            db.close();
        }
    }
}
