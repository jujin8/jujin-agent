package com.jujin.agent.harness.ability;

import com.jujin.agent.local.storage.content.LocalContentStores;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.account.WatchlistStore;
import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.abilities.backtest.BacktestAbility;
import com.jujin.agent.abilities.diagnosis.DiagnosisAbility;
import com.jujin.agent.abilities.document.DocumentAbility;
import com.jujin.agent.abilities.market.MarketAbility;
import com.jujin.agent.abilities.portfolio.PortfolioAbility;
import com.jujin.agent.abilities.report.ReportAbility;
import com.jujin.agent.abilities.web.WebAbility;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **层级纪律**：能力 → 工具。这一层错了不会报错，只会让"这个 agent 会什么"这个问题失真。
 *
 * <p>三条必须成立的性质：
 * <ol>
 *   <li>每个工具**恰好属于一个**能力（重名会让模型随机命中）</li>
 *   <li>"回测"必须作为能力存在 —— 否则已有回测框架对 agent 而言等于不存在</li>
 *   <li>能力能按上下文生成工具（账户隔离的前提）</li>
 * </ol>
 */
class AbilityHierarchyTest {

    private static DiagnosisPort fakePort() {
        return new DiagnosisPort() {
            @Override public com.jujin.agent.assess.core.DiagnosisResult light(String account, String c, Market m, String s, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return null;
            }
            @Override public com.jujin.agent.assess.core.DiagnosisResult full(String account, String c, Market m, String s, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                return null;
            }
        };
    }

    private static AbilityCatalog catalog(Path homeDir) {
        var docs = LocalContentStores.documents(homeDir);
        List<Ability> all = List.of(
            new MarketAbility(null, null, null, new WatchlistStore(homeDir)),
            new WebAbility(new com.jujin.agent.content.search.WebSearch("", "", "https://api.deepseek.com"),
                com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
                new DocSearchStore(docs),
                new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()), docs),
            new DocumentAbility(LocalContentStores.inbox(homeDir), docs),
            new ReportAbility(LocalContentStores.reports(homeDir, docs), null),
            new DiagnosisAbility(fakePort()),
            new PortfolioAbility(null, null, null, null, fakePort()),
            new BacktestAbility(List.of()));
        return new AbilityCatalog(all);
    }

    private static AbilityContext ctx() {
        return new AbilityContext(AccountContext.LOCAL_ID, "local", "CN",
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP);
    }

    /** 七个能力：market / web / document / report / diagnosis / portfolio / **backtest**。 */
    @Test
    void sevenAbilitiesIncludingBacktest(@TempDir Path homeDir) {
        var ids = catalog(homeDir).all().stream().map(Ability::id).toList();
        assertEquals(List.of("backtest", "diagnosis", "document", "market", "portfolio", "report", "web"),
            ids);
    }

    /** **回测能力这一层的验收**：它让已有框架第一次成为 agent 能用的事。 */
    @Test
    void backtestAbilityExposesItsTools(@TempDir Path homeDir) {
        var reg = catalog(homeDir).registryFor(ctx());
        assertEquals("backtest", reg.abilityOf("list_strategies"));
        assertEquals("backtest", reg.abilityOf("aigu_signal_study"));
        assertTrue(reg.has("list_strategies"));
    }

    /** 工具全表：每个工具都能追到唯一能力，且没有跨能力重名。 */
    @Test
    void everyToolBelongsToExactlyOneAbility(@TempDir Path homeDir) {
        var reg = catalog(homeDir).registryFor(ctx());
        var byAbility = reg.toolsByAbility();

        int total = byAbility.values().stream().mapToInt(List::size).sum();
        assertEquals(reg.specs().size(), total, "每个工具恰好被一个能力拥有");

        for (var spec : reg.specs()) {
            assertNotNull(reg.abilityOf(spec.name()), spec.name() + " 没有归属能力");
        }
    }

    /** 能力是**无状态**的：不同上下文生成的工具作用域不同，但工具名相同。 */
    @Test
    void toolsAreGeneratedPerContext(@TempDir Path homeDir) {
        var cat = catalog(homeDir);
        var a = cat.registryFor(new AbilityContext("local", "local", "CN",
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP));
        var b = cat.registryFor(new AbilityContext("family", "家人", "CN",
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP));

        assertEquals(a.names().stream().sorted().toList(), b.names().stream().sorted().toList(),
            "同一套能力在不同账户下暴露同名工具");
        assertEquals("market", a.abilityOf("add_to_watchlist"));
        assertEquals("market", b.abilityOf("add_to_watchlist"));
    }

    /** 能力的元信息必须完整（UI 分组与编排都依赖它）。 */
    @Test
    void abilityMetadataIsComplete(@TempDir Path homeDir) {
        for (var a : catalog(homeDir).all()) {
            assertFalse(a.id().isBlank());
            assertFalse(a.name().isBlank());
            assertFalse(a.description().isBlank());
            assertNotNull(a.whenToUse(), a.id() + " 缺 whenToUse");
        }
    }

    /** 描述清单要报出每个能力的工具数 —— "这个能力有多大"是可观测的。 */
    @Test
    void describeReportsToolCounts(@TempDir Path homeDir) {
        var described = catalog(homeDir).describe();
        assertEquals(7, described.size());
        for (var m : described) {
            assertTrue(((Number) m.get("toolCount")).intValue() >= 1, m.get("id") + " 无工具");
        }
    }

    /** 审批清单要能从工具层汇总到能力层 —— 否则 HITL 页无法按能力分组。 */
    @Test
    void sideEffectsAreQueryableAcrossAbilities(@TempDir Path homeDir) {
        var reg = catalog(homeDir).registryFor(ctx());
        var sideEffecting = reg.sideEffectingNames();
        assertTrue(sideEffecting.contains("save_report"));
        assertEquals("report", reg.abilityOf("save_report"));
        assertEquals("market", reg.abilityOf("add_to_watchlist"));
    }

    /**
     * 回测里除了 `cancel_task` 都是只读 —— 跑回测很贵但不改状态（成本与副作用是两件事）；
     * 取消会改任务状态，必须声明 WRITE 并进审批。
     */
    @Test
    void backtestToolsExceptCancelAreReadOnly(@TempDir Path homeDir) {
        var reg = catalog(homeDir).registryFor(ctx());
        for (ToolSpec spec : reg.specs()) {
            if (!"backtest".equals(reg.abilityOf(spec.name()))) continue;
            if ("cancel_task".equals(spec.name())) {
                assertEquals(Sensitivity.WRITE, spec.sensitivity(), "cancel_task 改任务状态");
                assertTrue(spec.mayNeedApproval(), "cancel_task 必须进审批清单");
                continue;
            }
            assertEquals(Sensitivity.READ, spec.sensitivity(), spec.name() + " 应只读");
        }
    }
}
