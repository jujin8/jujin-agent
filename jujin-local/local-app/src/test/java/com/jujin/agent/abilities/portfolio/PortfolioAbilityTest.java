package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.market.index.StockCatalogPort;

import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.abilities.diagnosis.DiagnosisAbility;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 组合层工具的**契约**验证（不用真行情/真诊断）：
 * 注册与说明、`topN` 上限、`holding_review` 的降级语义。
 *
 * <p>数学部分在 `HoldingReviewTest` / `PortfolioRiskServiceTest` 里测；这里只测"工具层说对话"。
 */
class PortfolioAbilityTest {

    /** 用反射造一个只有端口、其余依赖为 null 的实例 —— 只调用不碰行情/数据库的路径。 */
    private static PortfolioAbility bare(DiagnosisPort port) throws Exception {
        Constructor<PortfolioAbility> c = PortfolioAbility.class.getConstructor(
            com.jujin.agent.abilities.portfolio.PortfolioPort.class,
            com.jujin.agent.market.port.LatestQuotePort.class,
            com.jujin.agent.market.index.StockCatalogPort.class,
            com.jujin.agent.storage.port.KlineReadPort.class,
            DiagnosisPort.class);
        return c.newInstance(null, null, null, null, port);
    }

    private static DiagnosisPort failing() {
        return new DiagnosisPort() {
            @Override public DiagnosisResult light(String account, String c, Market m, String s, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                throw new IllegalStateException("行情缺失");
            }
            @Override public DiagnosisResult full(String account, String c, Market m, String s, com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
                throw new IllegalStateException("行情缺失");
            }
        };
    }

    @Test
    void registersPortfolioTools() throws Exception {
        var reg = new ToolRegistry();
        reg.registerAll(bare(failing()).toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        assertEquals(List.of("portfolio_risk", "holding_review", "list_holdings", "record_trade",
                "portfolio_attribution"),
            reg.specs().stream().map(ToolSpec::name).toList());
    }

    /** 体检是重操作 —— 说明里必须写明调用成本与上限，否则模型会随手调。 */
    @Test
    void holdingReviewDescriptionStatesCost() throws Exception {
        var reg = new ToolRegistry();
        reg.registerAll(bare(failing()).toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        var spec = reg.specs().stream()
            .filter(s -> s.name().equals("holding_review")).findFirst().orElseThrow();

        assertTrue(spec.description().contains("12"), "要写明每只的调用次数: " + spec.description());
        assertTrue(spec.description().contains(String.valueOf(PortfolioAbility.MAX_REVIEW)),
            "要写明上限: " + spec.description());
        assertTrue(spec.description().contains("portfolio_risk"),
            "要给零成本替代: " + spec.description());
    }

    @Test
    void portfolioRiskIsZeroLlm() throws Exception {
        var reg = new ToolRegistry();
        reg.registerAll(bare(failing()).toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        var spec = reg.specs().stream()
            .filter(s -> s.name().equals("portfolio_risk")).findFirst().orElseThrow();
        assertTrue(spec.description().contains("组合") || spec.description().contains("集中度"),
            spec.description());
    }

    /** 体检上限常量必须与 deep_diagnosis 的数量上限一致（否则两处会给出不同答案）。 */
    @Test
    void reviewCapMatchesDiagnosisCap() {
        assertTrue(PortfolioAbility.MAX_REVIEW <= DiagnosisAbility.MAX_CODES_PER_CALL,
            "体检只看一部分持仓，不该超过单次诊断的代码上限");
    }
}
