package com.jujin.agent.assess.analyst;

import com.jujin.agent.llm.LlmClient;
import com.jujin.freeway.flow.FlowContext;

/** 测试分析师：用组合的 {@link AnalystSupport} 复用生产执行语义，不再继承模板。 */
abstract class TestAnalyst implements Analyst, AnalystHooks {

    private final AnalystSupport support;

    protected TestAnalyst(LlmClient llm) {
        this.support = new AnalystSupport(this, llm, null, null);
    }

    @Override public final void analyze(FlowContext ctx) { support.analyze(ctx); }
    @Override public final String ask(FlowContext ctx, String question) { return support.ask(ctx, question); }
    @Override public final String summary() { return support.summary(); }
    @Override public final String sentiment() { return support.sentiment(); }
    @Override public final int confidence() { return support.confidence(); }

    final String modelKey() { return support.modelKey(); }
}
