package com.jujin.agent.architecture;

import com.jujin.agent.ledger.model.LedgerModels;

import com.jujin.agent.assess.render.ReportGenerator;
import com.jujin.agent.content.docs.IndexRepair;
import com.jujin.agent.content.search.WebSearch;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.prompt.ChatPrompt;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.local.market.collect.DataBackfillService;
import com.jujin.agent.local.market.derive.AdjFactorBuilder;
import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.BacktestEvents;
import com.jujin.agent.quant.backtest.PortfolioManagerImpl;
import com.jujin.agent.quant.contract.DateContext;
import com.jujin.agent.quant.contract.ScoreSlot;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.core.AgentEvent;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.evidence.EvidenceLedger;
import com.jujin.agent.storage.port.DecisionHistoryPort;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3 退场护栏：已删除的内部兼容重载不得从测试便利性/旧分支重新长回来。
 *
 * <p>编译期只能拦住调用方；如果旧重载被重新加回，旧调用虽然能编译，但会把
 * 默认参数重新变成隐式契约。这里用反射锁住公开构造器/方法形状。
 */
class LegacyApiRetiredTest {

    @Test
    void removedOverloadsStayRemoved() {
        assertOnlyConstructorArity(TurnFactory.TurnOutcome.class, 9);
        assertOnlyConstructorArity(TurnExecution.Result.class, 10);
        assertOnlyConstructorArity(AgentEvent.ModelResponded.class, 4);
        assertOnlyConstructorArity(AgentEvent.ToolFinished.class, 9);
        assertOnlyConstructorArity(EvidenceLedger.Entry.class, 7);

        assertNoConstructorArity(TurnRunner.class, 7);
        assertNoConstructorArity(WebSearch.class, 2);
        assertNoConstructorArity(DateContext.class, 5);
        assertNoConstructorArity(StockScore.class, 16, 19);
        assertNoConstructorArity(BacktestConfig.class, 9);
        assertNoConstructorArity(PortfolioManagerImpl.class, 1, 3);
        assertNoConstructorArity(AgentLoop.Outcome.class, 9, 10);
        assertNoConstructorArity(DecisionHistoryPort.DecisionRecord.class, 13);
        assertNoConstructorArity(LedgerModels.PendingDecision.class, 9);
        assertNoConstructorArity(LedgerModels.LedgerRow.class, 12, 14);
        assertNoConstructorArity(BacktestEvents.OrderExecuted.class, 5);
        assertNoMethodArity(DataBackfillService.class, "backfill", 2);
        assertNoMethodArity(AdjFactorBuilder.class, "build", 3);
        assertNoMethodArity(AttributionStore.class, "recentDecisions", 3);

        var toHtml = Arrays.stream(ReportGenerator.class.getMethods())
            .filter(m -> m.getName().equals("toHtml")).toList();
        assertFalse(toHtml.isEmpty(), "toHtml 入口不应整体消失");
        assertTrue(toHtml.stream().allMatch(m -> m.getParameterCount() == 3));
        assertEquals(1, Arrays.stream(CommandBus.class.getMethods())
            .filter(m -> m.getName().equals("execute")).count());
        assertFalse(Arrays.stream(ChatPrompt.class.getMethods())
            .anyMatch(m -> m.getName().equals("core")));
        assertFalse(Arrays.stream(IndexRepair.class.getMethods())
            .anyMatch(m -> m.getName().equals("history")));

        // 历史策略别名不得复活：trend 只做大小写归一，不再映射到 momentum。
        assertEquals("trend", StrategyPlugin.canonicalId("trend"));
        assertEquals("growth", StrategyPlugin.canonicalId("growth"));
        assertTrue(ScoreSlot.ofId("trend").isEmpty());
        assertTrue(ScoreSlot.ofId("growth").isEmpty());
    }

    private static void assertOnlyConstructorArity(Class<?> type, int arity) {
        for (Constructor<?> c : type.getConstructors()) {
            assertEquals(arity, c.getParameterCount(),
                type.getSimpleName() + " 只允许 canonical 构造器: " + c);
        }
    }

    private static void assertNoConstructorArity(Class<?> type, int... arities) {
        for (Constructor<?> c : type.getConstructors()) {
            for (int arity : arities) {
                assertFalse(c.getParameterCount() == arity,
                    type.getSimpleName() + " 的兼容构造器复活: " + c);
            }
        }
    }

    private static void assertNoMethodArity(Class<?> type, String name, int arity) {
        assertFalse(Arrays.stream(type.getMethods())
            .anyMatch(m -> m.getName().equals(name) && m.getParameterCount() == arity),
            type.getSimpleName() + " 的兼容方法复活: " + name + "/" + arity);
    }
}
