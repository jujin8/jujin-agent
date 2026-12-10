package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.render.AnalystPrompts;
import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.PlaybookPort;
import com.jujin.freeway.flow.FlowContext;

import java.time.LocalDate;

/**
 * 分析师的**组合执行壳**：把 hooks、运行时和 LLM 客户端组合成 {@link Analyst}。
 * 没有模板继承；每个分析师只实现自己的 {@link AnalystHooks}。
 */
final class AnalystSupport implements Analyst {

    private final AnalystHooks hooks;
    private final LlmClient llm;
    private final AnalystRuntime runtime;

    AnalystSupport(AnalystHooks hooks, LlmClient llm, DiagnosisMemories memories,
                   PlaybookPort playbook) {
        this.hooks = hooks;
        this.llm = llm;
        this.runtime = new AnalystRuntime(hooks, llm, memories, playbook);
    }

    @Override public String role() { return hooks.role(); }
    @Override public void analyze(FlowContext ctx) { runtime.analyze(ctx); }
    @Override public String ask(FlowContext ctx, String question) { return runtime.ask(ctx, question); }
    @Override public String summary() { return runtime.summary(); }
    @Override public String sentiment() { return runtime.sentiment(); }
    @Override public int confidence() { return runtime.confidence(); }

    LlmClient llm() { return llm; }
    String systemPrompt(Market market) {
        return AnalystPrompts.systemFor(hooks.role(), market, currentInvestStyle());
    }
    String modelKey() { return runtime.modelKey(); }
    DataSession currentSession() { return runtime.currentSession(); }
    TopicDataResolver currentStore() { return runtime.currentStore(); }
    String currentInvestStyle() { return runtime.currentInvestStyle(); }
    LocalDate currentAsOf() { return runtime.currentAsOf(); }

}
