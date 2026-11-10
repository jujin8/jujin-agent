package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.render.AnalystPrompts;
import com.jujin.agent.assess.render.ContextBlocks;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.contract.CatalystInput;
import com.jujin.agent.assess.contract.CatalystOutput;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

/**
 * Catalysts hunter — scans all analyst reports for hidden catalysts and
 * evaluates their probability and potential price impact.
 *
 * <p>Runs after the Manager synthesizes the thesis. A catalyst is any event
 * that could trigger a significant price move — earnings surprises, product
 * launches, regulatory decisions, M&amp;A, index inclusion, etc.
 *
 * <p>Uses {@code deepLlm} because catalyst analysis involves judgment calls
 * across multiple dimensions.
 */
public final class CatalystHunter {

    private static final Logger LOG = LoggerFactory.getLogger(
        CatalystHunter.class
    );
    private final LlmClient deepLlm;
    private final NewsClient newsClient;

    @Inject
    public CatalystHunter(@Inject("deep") LlmClient deepLlm, NewsClient newsClient) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
    }

    public void hunt(FlowContext ctx) {
        var ci = new CatalystInput(ctx);
        String code = ci.code();
        String name = ci.name();
        LOG.info("Catalyst hunter starting for {}", code);

        var identity = ci.identity();
        var info = ci.stockInfo();

        var input = new StringBuilder(
            identity != null ? AnalystBase.anchor(identity, info)
                             : AnalystBase.anchor(name, code));
        // Ground the LLM in the diagnosis date and latest known report dates.
        // asOf 前视防护：回测/历史模式注入诊断日，而不是今天。
        LocalDate asOf = ctx.getAs(KEY.BACKTEST_DATE);
        if (asOf == null) asOf = java.time.LocalDate.now();
        input.append("当前日期: ").append(asOf)
            .append("。请据此判断哪些财报已发布、哪些尚未发布。\n\n");
        // Pass latest fundamentals data so LLM can see actual report dates
        var session = ci.dataSession();
        var store = ci.dataStore();
        var fundItems = AnalystBase.filterByCode(AnalystBase.requireStore(session, store)
            .query(session, DataSpec.of(DataTopic.FINANCIALS, DataSpec.Freshness.FUNDAMENTAL)), code);
        if (!fundItems.isEmpty()) {
            input.append("=== 最新财报数据 ===\n");
            // 同样按预算：财报 item 是整篇报表正文，原样拼会爆（同 hot_money 那个 130k 的坑）
            for (var item : AnalystBase.budget(fundItems)) {
                input.append(AnalystBase.formatItem(item)).append("\n");
            }
            input.append("\n");
        }
        input.append("=== 7份分析师报告 ===\n");
        input.append(ContextBlocks.analystReports(ctx));
        input.append("\n=== 综合投资论点 ===\n");
        input.append(ci.thesis());

        try {
            JsonObject r = deepLlm.chatStructured(
                AnalystPrompts.catalyst(),
                input.toString()
            );
            CatalystOutput.commit(ctx, r);
            LOG.info("Catalyst hunter done for {}", code);
        } catch (Exception e) {
            LOG.error("Catalyst hunter failed: {}", e.getMessage(), e);
            CatalystOutput.commitError(ctx, e.getMessage());
        }
    }

}
