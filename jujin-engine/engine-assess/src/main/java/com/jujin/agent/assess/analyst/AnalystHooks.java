package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;

import java.util.List;

/** 分析师的数据/LLM hooks；执行模板由 {@link AnalystSupport} 组合。 */
interface AnalystHooks {

    String role();

    String buildContext(FlowContext ctx, String code, String name, Market market);

    JsonObject callLlm(String context, String name, Market market) throws Exception;

    String failMessage();

    default String displayLabel() {
        try {
            return RoleCatalog.STANDARD.label(role());
        } catch (RuntimeException e) {
            return role();
        }
    }

    default int maxAttempts() { return 1; }

    default int budgetSeconds() { return AnalystBudgetConfig.seconds(); }

    default String skipMessage(Market market) { return ""; }

    default List<DataSpec> dataSpecs() { return List.of(); }

    default String preSearchQuery1() { return ""; }

    default String preSearchQuery2() { return ""; }

    default boolean supportsMarket(Market market) {
        return RoleCatalog.STANDARD.find(role())
            .map(spec -> spec.supportsMarket(market))
            .orElse(true);
    }
}
