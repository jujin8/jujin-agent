package com.jujin.agent.abilities.market;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 轻工具的**声明**层验证。
 *
 * <p>为什么先测声明而不是行为：这批工具的调用要真行情/真新闻（集成本性），但
 * <b>声明错了是致命的</b> —— 名字拼错、漏 required、参数类型写错，模型就永远
 * 调不对，而现象是"模型答得很傻"，排查会跑去改提示词。所以先钉死声明。
 *
 * <p>行为层能离线测的那部分（自选增删）在这里一并测 —— 它只碰本地文件。
 */
class MarketAbilityTest {

    private static MarketAbility tools(Path homeDir) {
        return new MarketAbility(null, null, null,
            new com.jujin.agent.local.storage.account.WatchlistStore(homeDir));
    }

    /** 用生产入口 toolsFor 组注册表；legacy registryFor 已删除。 */
    private static ToolRegistry registry(MarketAbility ability, AccountContext account, Market market) {
        var ctx = new com.jujin.agent.runtime.tool.AbilityContext(
            account.accountId(), account.accountName(), market.name(),
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP, () -> false);
        return new ToolRegistry().registerAll(ability.toolsFor(ctx));
    }

    @Test
    void registryExposesAllMarketTools(@TempDir Path homeDir) {
        var reg = registry(tools(homeDir), AccountContext.local(), Market.CN);

        assertEquals(List.of(
                "get_quotes", "search_news", "search_stock",
                "list_watchlist", "add_to_watchlist", "remove_from_watchlist",
                "get_price_history", "get_fundamentals", "list_alerts",
                "create_price_alert", "cancel_price_alert",
                "get_market_overview", "get_market_status"),
            reg.specs().stream().map(ToolSpec::name).toList(),
            "声明顺序稳定（便于提示词缓存命中）");
    }

    /** 每个工具都必须有说明和可解析的 schema —— 模型靠它决定调不调。 */
    @Test
    void everyToolHasDescriptionAndSchema(@TempDir Path homeDir) {
        var reg = registry(tools(homeDir), AccountContext.local(), Market.CN);
        for (var spec : reg.specs()) {
            assertFalse(spec.description().isBlank(), spec.name() + " 缺说明");
            assertEquals("object", spec.parametersSchema().get("type"), spec.name() + " schema 须为 object");
        }
    }

    /** 需要参数的三个工具必须声明 required；纯查询的可以不声明。 */
    @Test
    void requiredParamsAreDeclared(@TempDir Path homeDir) {
        var reg = registry(tools(homeDir), AccountContext.local(), Market.CN);

        for (String name : List.of("search_news", "search_stock")) {
            var t = find(reg, name);
            assertTrue(t.requiredParams().contains("query") || t.requiredParams().contains("code"),
                name + " 必须声明必填参数，实得 " + t.requiredParams());
        }
        assertTrue(find(reg, "get_quotes").requiredParams().isEmpty(),
            "get_quotes 单只/批量/自选都可选，不声明必填");
        assertTrue(find(reg, "list_watchlist").requiredParams().isEmpty(), "列自选不需要参数");
        assertTrue(find(reg, "add_to_watchlist").requiredParams().contains("codes"));
    }

    @Test
    void watchlistWriteStatuses(@TempDir Path homeDir) {
        var reg = registry(tools(homeDir), AccountContext.local(), Market.CN);
        // 必填参数缺失由注册表拦（MissingToolArgs）；这里测的是"给了但解析后为空"
        assertEquals(ToolStatus.FAILED, reg.invoke("add_to_watchlist",
            java.util.Map.of("codes", ",,")).status());
        assertEquals(ToolStatus.OK, reg.invoke("add_to_watchlist",
            java.util.Map.of("codes", "600519")).status());
        assertEquals(ToolStatus.FAILED, reg.invoke("remove_from_watchlist",
            java.util.Map.of("codes", ",,")).status());
    }

    /** 多 code：一个有效、一个无效 → PARTIAL，并把无效代码说清楚。 */
    @Test
    void watchlistMultiCodePartial(@TempDir Path homeDir) {
        var reg = registry(tools(homeDir), AccountContext.local(), Market.CN);

        var add = reg.invoke("add_to_watchlist",
            java.util.Map.of("codes", "999999,abc"));
        assertEquals(ToolStatus.PARTIAL, add.status());
        assertEquals(1, add.succeeded());
        assertEquals(1, add.failed());
        assertTrue(add.text().contains("abc"), add.text());

        var remove = reg.invoke("remove_from_watchlist",
            java.util.Map.of("codes", "999999,abc"));
        assertEquals(ToolStatus.PARTIAL, remove.status());
        assertEquals(1, remove.succeeded());
        assertEquals(1, remove.failed());
        assertTrue(remove.text().contains("无效代码"), remove.text());
    }

    // ── 能离线测的行为：自选增删（只碰本地文件 + 账户分区）────

    @Test
    void watchlistTools_mutateRequestedAccountOnly(@TempDir Path homeDir) {
        var store = new com.jujin.agent.local.storage.account.WatchlistStore(homeDir);
        var t = new MarketAbility(null, null, null, store);

        var local = registry(t, AccountContext.local(), Market.CN);
        local.invoke("add_to_watchlist", java.util.Map.of("codes", "999999,888888"));
        var listed = local.invoke("list_watchlist", java.util.Map.of()).text();
        assertTrue(listed.contains("999999"), listed);
        assertTrue(listed.contains("888888"), listed);

        local.invoke("remove_from_watchlist", java.util.Map.of("codes", "999999"));
        var after = local.invoke("list_watchlist", java.util.Map.of()).text();
        assertFalse(after.contains("999999"), after);
        assertTrue(after.contains("888888"), "未指定的代码不受影响");

        // 另一账户：显式传 family，不能看到 local 的自选
        var familyCtx = new AccountContext("family", "家人账户", null, Market.CN);
        var family = registry(t, familyCtx, Market.CN);
        var familyList = family.invoke("list_watchlist", java.util.Map.of()).text();
        assertFalse(familyList.contains("888888"), "family 不得看到 local 的自选: " + familyList);
    }

    @Test
    void addParsesSeparators(@TempDir Path homeDir) {
        var t = tools(homeDir);
        var reg = registry(t, AccountContext.local(), Market.HK);
        reg.invoke("add_to_watchlist", java.util.Map.of("codes", "00700，09988、00388 00941"));

        var listed = reg.invoke("list_watchlist", java.util.Map.of()).text();
        for (String c : List.of("00700", "09988", "00388", "00941")) {
            assertTrue(listed.contains(c), "分隔符应支持中英文逗号/顿号/空格: " + c);
        }
    }

    /**
     * 空参数有**两层**行为，各自都该说清：
     * <ul>
     *   <li>空白值 → 注册表在进工具前就拒（"{@code 缺少必填参数}"）—— 这是注册表的纪律，
     *       比让工具自己判更早、更统一</li>
     *   <li>非空白但切完为空（{@code ",,,"}）→ 工具自己兜住，回一句人话</li>
     * </ul>
     */
    @Test
    void blankCodesRejectedByRegistry_separatorOnlyHandledByTool(@TempDir Path homeDir) {
        var reg = registry(tools(homeDir), AccountContext.local(), Market.CN);

        var e = assertThrows(com.jujin.agent.runtime.tool.ToolRegistry.MissingToolArgsException.class,
            () -> reg.invoke("add_to_watchlist", java.util.Map.of("codes", "   ")));
        assertEquals(List.of("codes"), e.missing());

        String r1 = reg.invoke("add_to_watchlist", java.util.Map.of("codes", ",,，、")).text();
        assertTrue(r1.contains("没有可加入"), r1);
        String r2 = reg.invoke("remove_from_watchlist", java.util.Map.of("codes", ",,," )).text();
        assertTrue(r2.contains("没有可移除"), r2);
    }

    /**
     * 取 Tool 实例以验证 required 声明。
     *
     * <p>注册表的公开面只给 {@link ToolSpec}（不含 required 读取能力），所以这里反射读私有表 ——
     * **仅测试使用**，生产代码不这么干。若将来 {@code ToolSpec} 直接带上 required，
     * 这段反射就该删掉。
     */
    private static com.jujin.agent.runtime.tool.Tool find(ToolRegistry reg, String name) {
        try {
            var f = ToolRegistry.class.getDeclaredField("tools");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            var map = (java.util.Map<String, com.jujin.agent.runtime.tool.Tool>) f.get(reg);
            return map.get(name);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("无法读取注册表: " + e.getMessage(), e);
        }
    }
}
