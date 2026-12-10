package com.jujin.agent.abilities.trackrecord;

import com.jujin.agent.storage.port.Decision;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.judgment.LedgerStats;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.ToolStatus;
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
 * 复盘工具的**输出纪律** —— 数字对了但说法错了同样有害。
 *
 * <p>三种必须钉住的说法：
 * <ol>
 *   <li>没数据 → "还没有结算"，不是 "0%"（0% 会被读成"一次都没对"）</li>
 *   <li>样本不足 → 冷水在数字**前面**（先给数就会被当结论）</li>
 *   <li>方向与超额**分开报**（牛市里看多几乎必对，那不是能力）</li>
 * </ol>
 *
 * <p>用真实 SQLite + 真实 {@link AttributionStore} 播种，不造测试缝。
 */
class TrackRecordAbilityTest {

    private static Database sqlite(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        return Database.create(PoolConfig.defaults(
            StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
    }

    private static void seed(AttributionStore store, String ticker, String decision,
                             double confidence, int horizon, Double ret, Double excess, Double mae) {
        LocalDate d = LocalDate.of(2024, 1, 2);
        String id = "CN:" + ticker + ":value:" + d;
        store.recordDecision("local", id, new Decision(
            d, "CN", ticker, "value", "value", decision, 20, confidence),
            "diagnosis", "OK", 7, "test seed");
        store.backfillDecision("local", id, horizon, ret, excess, mae);
    }

    private static Tool tool(AttributionStore store) {
        return new TrackRecordAbility(new LedgerStats(store))
            .toolsFor(AbilityContext.local("CN")).get(0);
    }

    /** includePending 只追加待回填清单，不触发回填；未到期不能当已结算。 */
    @Test
    void includePendingListsUnsettledDecisions(@TempDir Path homeDir) throws Exception {
        var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
        LocalDate d = LocalDate.of(2024, 1, 2);
        store.recordDecision("local", "CN:300750:value:" + d,
            new Decision(d, "CN", "300750", "value", "value", "BUY", 20, 0.7),
            "diagnosis", "OK", 7, "test seed");
        var backfill = new LedgerBackfill(store, null, List.of());
        var t = new TrackRecordAbility(new LedgerStats(store), null, backfill)
            .toolsFor(AbilityContext.local("CN")).get(0);

        String out = t.invoke(Map.of("includePending", true, "pendingLimit", 10)).text();
        assertTrue(out.contains("待回填"), out);
        assertTrue(out.contains("300750"), out);
        assertTrue(out.contains("WAITING") || out.contains("DUE"), out);
        assertFalse(out.contains("已结算决策"), "待回填不能伪装成已结算: " + out);
    }

    @Test
    void isReadOnlyAndHasWhenToUse() {
        var t = tool(null);
        assertEquals("get_track_record", t.name());
        assertEquals(Sensitivity.READ, t.sensitivity(), "复盘只读，不改任何状态");
        assertNotNull(t.spec().whenToUse());
    }

    /** 没数据 → 说"还没有结算"，**不给 0%**。 */
    @Test
    void noDataSaysNotSettledYetNotZero(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            String out = tool(new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir))).invoke(Map.of()).text();
            assertTrue(out.contains("还没有可复盘的数据"), out);
            assertTrue(out.contains("结算"), "要解释成因（未到期），而不是给个 0%: " + out);
            assertFalse(out.contains("命中 0.0%"), "没有数据时不得出现 0%: " + out);
        } finally {
            db.close();
        }
    }

    /** 样本不足 → 冷水在数字前面。 */
    @Test
    void insufficientSampleCaveatComesBeforeNumbers(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            seed(store, "600519", "BUY", 82, 120, 0.029, -0.143, -0.090);

            String out = tool(store).invoke(Map.of()).text();
            int warn = out.indexOf("样本量不足");
            int numbers = out.indexOf("方向命中");
            assertTrue(warn >= 0, "必须提示样本不足: " + out);
            assertTrue(warn < numbers, "提示必须在数字之前（先给数会被当结论）: " + out);
            assertTrue(out.contains("不能当结论"), out);
        } finally {
            db.close();
        }
    }

    /** 方向与超额分开报 —— 这是本工具最容易被误读的一处。 */
    @Test
    void directionAndExcessAreReportedSeparately(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            // 涨了（方向对），但跑输基准（超额错）
            seed(store, "600519", "BUY", 82, 120, 0.10, -0.15, -0.02);

            String out = tool(store).invoke(Map.of()).text();
            assertTrue(out.contains("方向命中 100.0%"), out);
            assertTrue(out.contains("超额命中 0.0%"), out);
            assertTrue(out.contains("两者分开看"), "必须解释为什么要分开: " + out);
            assertTrue(out.contains("质量分布"), "报告要能解释样本质量: " + out);
        } finally {
            db.close();
        }
    }

    /** HOLD 不计入方向统计 —— 输出里要说明这一点。 */
    @Test
    void holdIsExcludedAndExplained(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            seed(store, "600519", "HOLD", 70, 120, 0.30, 0.20, -0.01);

            String out = tool(store).invoke(Map.of()).text();
            assertTrue(out.contains("非 HOLD"), out);
            // 口径说明里也会出现"方向命中"四个字 —— 这里只断言**没有数字行**
            assertFalse(out.contains("｜方向命中"), "全是 HOLD 时不该报方向命中率: " + out);
            assertTrue(out.contains("超额命中"), "超额仍可统计（HOLD 也算跑赢与否）: " + out);
        } finally {
            db.close();
        }
    }

    /** 置信度校准要出现，并给出"该怎么用"的结论。 */
    @Test
    void calibrationIsExplained(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            for (int i = 0; i < LedgerStats.MIN_SAMPLES; i++) {
                seed(store, "60051" + i, "BUY", 85, 120, -0.05, -0.01, -0.06);
            }
            String out = tool(store).invoke(Map.of()).text();
            assertTrue(out.contains("置信度校准"), out);
            assertTrue(out.contains("85"), "应显示宣称置信度: " + out);
            assertTrue(out.contains("不可信"), "要给出该调低其权重的结论: " + out);
        } finally {
            db.close();
        }
    }

    @Test
    void filtersByStrategy(@TempDir Path homeDir) throws Exception {
        var db = sqlite(homeDir.resolve("attr.db"));
        try {
            var store = new AttributionStore(new com.jujin.agent.local.storage.db.AccountDatabases(homeDir));
            seed(store, "600519", "BUY", 82, 120, 0.05, 0.01, -0.01);

            String out = tool(store).invoke(Map.of("strategy", "momentum")).text();
            assertTrue(out.contains("没有策略 momentum"), out);
        } finally {
            db.close();
        }
    }

    /** 产品命令并入复盘能力：同一描述映射成 Tool，账户来自 AbilityContext。 */
    @Test
    void productCommandsAreExposedFromTrackRecord() throws Exception {
        var desc = new CommandDescriptor("ledger_backfill", "回填到期决策", "结算到期决策",
            "准确率报告前", Map.of("type", "object", "properties", Map.of(
                "today", Map.of("type", "string"))),
            Sensitivity.WRITE, CostTier.FREE, true);
        var seen = new java.util.concurrent.atomic.AtomicReference<AbilityContext>();
        var args = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
        CommandBus bus = new CommandBus() {
            @Override public java.util.List<CommandDescriptor> descriptors() {
                return java.util.List.of(desc);
            }
            @Override public CommandResult execute(CommandInvocation invocation) {
                seen.set(invocation.context());
                args.set(invocation.args());
                return CommandResult.ok(Map.of("filled", 3), "回填完成");
            }
        };

        var tools = new TrackRecordAbility(new LedgerStats(null), bus)
            .toolsFor(AbilityContext.local("CN"));
        assertEquals(java.util.List.of("get_track_record", "ledger_backfill"),
            tools.stream().map(Tool::name).toList());
        var command = tools.get(1);
        assertEquals(Sensitivity.WRITE, command.sensitivity(), "写命令必须走审批");
        assertEquals(ToolStatus.OK, command.invoke(Map.of("today", "2026-11-13")).status());
        assertEquals("local", seen.get().accountId(), "账户必须来自 AbilityContext");
        assertEquals("2026-11-13", args.get().get("today"));
    }
}
