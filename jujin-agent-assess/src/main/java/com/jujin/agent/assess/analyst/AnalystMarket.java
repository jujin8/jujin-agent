package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.AnalystRole;

import com.jujin.agent.storage.*;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.storage.port.PlaybookPort;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;

public final class AnalystMarket extends AnalystBase {

    public static final String ROLE = AnalystRole.TECHNICAL;
    public static final String LABEL = AnalystRole.TECHNICAL_LABEL;

    @Inject
    public AnalystMarket(LlmClient fastLlm, DiagnosisMemories memories, PlaybookPort playbook) {
        super(fastLlm, memories, playbook);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected int maxAttempts() { return 2; }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);
        var anchorText = identity != null ? anchor(identity, info) : anchor(name, code);

        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        var ws = ctx.<TechnicalSummary.WeeklySummary>getAs(KEY.WEEKLY_SUMMARY);
        var ms = ctx.<TechnicalSummary.MonthlySummary>getAs(KEY.MONTHLY_SUMMARY);
        var sb = new StringBuilder(anchorText);
        sb.append(ts != null ? ts.toPromptContext() : "技术指标数据不足 (<20根K线)");
        if (ws != null) sb.append(ws.toPromptContext());
        if (ms != null) sb.append(ms.toPromptContext());

        List<? extends KLineBar> bars = ctx.getAs(KEY.BARS);
        if (bars != null && !bars.isEmpty()) {
            sb.append("\n\n=== 最近10日OHLCV ===\n");
            int start = Math.max(0, bars.size() - 10);
            for (int i = start; i < bars.size(); i++)
                sb.append(bars.get(i).toOhlcvString()).append("\n");
        }
        return sb.toString();
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(systemPrompt(market), context);
    }

    @Override protected String failMessage() { return "技术分析失败(重试后仍失败)"; }
}
