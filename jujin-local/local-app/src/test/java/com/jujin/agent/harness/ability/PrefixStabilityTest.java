package com.jujin.agent.harness.ability;

import com.jujin.agent.local.storage.content.LocalContentStores;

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
import com.jujin.agent.abilities.profile.ProfileAbility;
import com.jujin.agent.abilities.report.ReportAbility;
import com.jujin.agent.abilities.web.WebAbility;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **前缀不变性** —— 这是 LLM 前缀缓存的命根子。
 *
 * <p>DeepSeek/GLM 这类 provider 用的是 **exact-prefix 持久缓存**：
 * 请求前缀（system + tools）只要有一个字节变了，整段缓存就作废、要重新预填充。
 *
 * <p>而 jujin 每次请求都随 body 发送 **21 个工具定义**（约 2,000 tokens）。
 * 前缀稳定 = 这部分几乎免费；前缀抖动 = 每次都全价重算，
 * **而症状只是"延迟/账单悄悄变差"，不会报错、没人会查**。
 *
 * <p>所以这里钉两条：
 * <ol>
 *   <li><b>工具顺序稳定</b> —— 同一份能力池，两次物化的顺序逐项相同</li>
 *   <li><b>工具内容稳定</b> —— 名字/说明/何时用/schema 逐字节相同</li>
 * </ol>
 *
 * <p>它们现在"碰巧"成立（`AbilityCatalog` 按 id 排序 + `LinkedHashMap` 保序）。
 * 一旦有人换成 `HashMap`、改成并行流、或按使用频率重排 —— 这里会立刻红。
 */
class PrefixStabilityTest {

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
            new DiagnosisAbility(fakePort(), null),
            new PortfolioAbility(null, null, null, null, fakePort()),
            new BacktestAbility(List.of()),
            new ProfileAbility(null),
            new com.jujin.agent.abilities.trackrecord.TrackRecordAbility(null),
            new com.jujin.agent.abilities.system.SystemAbility());
        return new AbilityCatalog(all);
    }

    private static AbilityContext ctx() {
        return AbilityContext.local("CN");
    }

    /**
     * **黄金清单**：发给模型的工具顺序被钉死在这里。
     *
     * <p>为什么不用"两次物化互相比"：那样只能证明"两条路径一致"，
     * 证明不了"跨版本没变"。而前缀缓存关心的是后者 ——
     * 只要顺序相对上一版变了，缓存就作废。
     *
     * <p>所以顺序变化必须是**显式决定**：改这里 = 承认"我知道这会清掉缓存"。
     * 顺序 = 能力 id 升序 → 组内能力自身顺序。
     */
    @Test
    void toolOrderMatchesGoldenList(@TempDir Path homeDir) {
        var actual = catalog(homeDir).registryFor(ctx()).specs().stream()
            .map(ToolSpec::name).toList();

        assertEquals(List.of(
            // backtest
            "list_strategies", "run_backtest", "get_task_status",
            "get_task_result", "cancel_task", "aigu_signal_study",
            // diagnosis
            "deep_diagnosis", "get_diagnosis_timing", "get_diagnosis_history",
            // document
            "read_document",
            // market
            "get_quotes", "search_news", "search_stock",
            "list_watchlist", "add_to_watchlist", "remove_from_watchlist",
            "get_price_history", "get_fundamentals", "list_alerts", "create_price_alert",
            "cancel_price_alert", "get_market_overview", "get_market_status",
            // portfolio
            "portfolio_risk", "holding_review", "list_holdings", "record_trade",
            "portfolio_attribution",
            // profile
            "get_profile", "setup_profile",
            // report（daily_briefing 放最前：它是日报场景的首选入口）
            "get_daily_briefing", "write_report", "save_report", "read_report",
            // system
            "get_model_health",
            // trackrecord（按能力 id 升序：report < system < trackrecord < web）
            "get_track_record",
            // web
            "web_fetch", "doc_search", "web_search"),
            actual,
            "工具顺序变了 → LLM 前缀缓存作废。若是有意调整，更新这份黄金清单并接受一次全量重算");
    }

    /** 同一份能力池两次物化，结果必须一致（防"每次请求顺序不同"）。 */
    @Test
    void repeatedMaterialisationIsIdentical(@TempDir Path homeDir) {
        var cat = catalog(homeDir);
        assertEquals(render(cat.registryFor(ctx())), render(cat.registryFor(ctx())));
    }

    /** 工具内容必须逐字节稳定（说明/schema 任一变动都会让前缀失效）。 */
    @Test
    void toolContentIsByteStable(@TempDir Path homeDir) {
        var cat = catalog(homeDir);

        var a = render(cat.registryFor(ctx()));
        var b = render(cat.registryFor(ctx()));

        assertEquals(a, b, "两次渲染的 tools 定义必须逐字节相同");
    }

    /** 不同账户下工具**集合相同**（只是闭包作用域不同）—— 否则同一用户切账户会掉缓存。 */
    @Test
    void accountSwitchKeepsSamePrefix(@TempDir Path homeDir) {
        var cat = catalog(homeDir);
        var local = render(cat.registryFor(
            new com.jujin.agent.runtime.tool.AbilityContext("local", "local", "CN",
                com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP)));
        var family = render(cat.registryFor(
            new com.jujin.agent.runtime.tool.AbilityContext("family", "家人", "CN",
                com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP)));

        assertEquals(local, family, "账户切换不应改变发给模型的前缀");
    }

    /** 渲染成"上游看到的样子"：名字 + 模型可见说明 + schema。 */
    private static List<String> render(ToolRegistry reg) {
        return reg.specs().stream()
            .map(s -> s.name() + "\u0000" + s.modelDescription() + "\u0000" + s.parametersSchema())
            .toList();
    }
}
