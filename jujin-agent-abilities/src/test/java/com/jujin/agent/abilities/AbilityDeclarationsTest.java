package com.jujin.agent.abilities;

import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.account.WatchlistStore;
import com.jujin.agent.content.docs.DocSearchStore;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.abilities.diagnosis.DiagnosisAbility;
import com.jujin.agent.abilities.document.DocumentAbility;
import com.jujin.agent.abilities.market.MarketAbility;
import com.jujin.agent.abilities.portfolio.PortfolioAbility;
import com.jujin.agent.abilities.report.ReportAbility;
import com.jujin.agent.abilities.web.WebAbility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 16 个真实工具的**声明纪律** —— 不测行为（各有各的测试），只测"声明是否诚实"。
 *
 * <p>为什么这层必须有测试：声明错了**不会报错**，只会让审批少问一次、
 * 让"哪些操作会改东西"这个回答出清单漏项。都属于"看起来正常"的故障。
 */
class ToolDeclarationsTest {

    /** 把所有真实工具装进一个注册表（依赖用 null/临时目录，只读声明不执行）。 */
    private static ToolRegistry all(Path homeDir) {
        var docs = new DocumentStore(homeDir);
        var reg = new ToolRegistry();

        new MarketAbility(null, null, null, new WatchlistStore(homeDir))
            .registryFor(AccountContext.local(), Market.CN)
            .specs().forEach(s -> reg.register(noop(s)));
        new WebAbility(new com.jujin.agent.content.search.WebSearch("", "", "https://api.deepseek.com"),
            com.jujin.agent.content.fetch.FetchChannel.localOnly(new WebFetcher()),
            new DocSearchStore(docs),
            new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of()), docs)
            .registerInto(reg, AccountContext.local().accountId());
        new DocumentAbility(new InboxStore(homeDir), docs).registerInto(reg, AccountContext.local());
        new ReportAbility(new ReportStore(homeDir, docs), null).registerInto(reg, AccountContext.local().accountId());
        new DiagnosisAbility(fakePort()).registerInto(reg, AccountContext.local(), Market.CN);
        new PortfolioAbility(null, null, null, null, fakePort())
            .registerInto(reg, AccountContext.local(), Market.CN);
        reg.registerAbility(new com.jujin.agent.abilities.memory.MemoryAbility(
            new com.jujin.agent.storage.memory.AgentMemoryStore(homeDir)),
            com.jujin.agent.runtime.tool.AbilityContext.local("CN"));

        return reg;
    }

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

    /** 按声明造一个空壳（只为让注册表能装下 spec，永不执行）。 */
    private static com.jujin.agent.runtime.tool.Tool noop(ToolSpec spec) {
        return new com.jujin.agent.runtime.tool.Tool() {
            @Override public String name() { return spec.name(); }
            @Override public String description() { return spec.description(); }
            @Override public String whenToUse() { return spec.whenToUse(); }
            @Override public Sensitivity sensitivity() { return spec.sensitivity(); }
            @Override public java.util.Map<String, Object> parametersSchema() {
                return spec.parametersSchema();
            }
            @Override public com.jujin.agent.runtime.tool.ToolResult invoke(java.util.Map<String, Object> args) { return com.jujin.agent.runtime.tool.ToolResult.ok(""); }
        };
    }

    /**
     * **审批清单**：只有这 5 个会遇到"要不要问用户"。
     *
     * <p>这条断言的价值：清单一旦变化（新增写盘工具忘了声明、或把只读工具误标成写），
     * 这里会第一时间失败 —— 而不是等用户发现"它居然自己存了文件"。
     */
    @Test
    void sideEffectingListIsExactlyThese(@TempDir Path homeDir) {
        assertEquals(List.of(
                "add_to_watchlist",
                "memory_forget",
                "memory_write",
                "remove_from_watchlist",
                "save_report",
                "web_fetch",
                "web_search"),
            all(homeDir).sideEffectingNames());
    }

    @Test
    void sensitivitySplitIsAsDeclared(@TempDir Path homeDir) {
        var reg = all(homeDir);
        assertEquals(List.of("add_to_watchlist", "memory_forget", "memory_write",
                "remove_from_watchlist", "save_report"),
            reg.namesBySensitivity(Sensitivity.WRITE), "写本地持久状态的五个");
        assertEquals(List.of("web_fetch", "web_search"),
            reg.namesBySensitivity(Sensitivity.NETWORK), "外发请求的两个");
        assertTrue(reg.namesBySensitivity(Sensitivity.READ).size() >= 8, "其余都是只读");
    }

    /** 每个工具都必须有说明与参数 schema —— 否则模型无法正确调用。 */
    @Test
    void everyToolHasDescriptionAndSchema(@TempDir Path homeDir) {
        var specs = all(homeDir).specs();
        assertTrue(specs.size() >= 16, "工具数应≥16，实得 " + specs.size());
        for (var s : specs) {
            assertFalse(s.description().isBlank(), s.name() + " 缺说明");
            assertEquals("object", s.parametersSchema().get("type"), s.name() + " schema 非 object");
        }
    }

    /** "何时用"要写进给模型的说明里（它落在 description 里才到得了线上）。 */
    @Test
    void whenToUseReachesModelDescription(@TempDir Path homeDir) {
        var declared = all(homeDir).specs().stream().filter(s -> s.whenToUse() != null).toList();
        assertTrue(declared.size() >= 16, "16 个工具都该写何时用，实得 " + declared.size());
        for (var s : declared) {
            assertTrue(s.modelDescription().contains("何时使用："), s.name() + " 未拼进说明");
        }
    }
}
