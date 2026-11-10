package com.jujin.agent.analysis;

import com.jujin.freeway.ioc.Binder;

/**
 * 对话执行体 —— {@code TurnExecution} 的装配。
 *
 * <p>工具的唯一来源是能力池（{@code AbilityCatalog}），模型是 LLM 客户端包一层
 * system prompt，审批策略默认**全放行**：本地单用户、无登录，接定时任务/脚本时
 * 才改成 {@code readOnly()} 或 {@code confirmWrites()}。
 */
final class AgentWiring {

    void bind(Binder b) {
        // PM 档案：身份（InvestStyleProfile）+ 判断史（decision_ledger）的聚合
        b.bind(com.jujin.agent.assess.profile.PmProfile.class)
            .to(com.jujin.agent.assess.profile.PmProfile.class);
        // 跨轮摘要：用快档模型；失败返回 null → TurnRunner 保留旧摘要并降级为丢旧
        b.bind(com.jujin.agent.runtime.context.DigestSupport.class)
            .to(com.jujin.agent.assess.runtime.LlmDigestWriter.class);
        b.bind(com.jujin.agent.harness.loop.TurnExecution.class).to(c -> {
            var llm = c.get(com.jujin.agent.assess.llm.LlmClient.class);
            // 系统提示与上下文预算共用一处定义：改提示长度会改变可用预算
            String sysPrompt = com.jujin.agent.harness.loop.TurnExecution.SYSTEM_PROMPT;
            var cfg = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class);
            int budget = Integer.parseInt(cfg.resolve("agent.context.max-chars", "120000").trim());
            int reserve = Integer.parseInt(cfg.resolve("agent.context.output-reserve", "16384").trim());
            long toolTimeout = Long.parseLong(cfg.resolve("agent.tool.timeout-ms", "120000").trim());
            var model = llm == null ? null
                : new com.jujin.agent.assess.runtime.LlmAgentModel(llm, sysPrompt);
            return new com.jujin.agent.harness.loop.TurnExecution(
                c.get(com.jujin.agent.harness.ability.AbilityCatalog.class), model,
                // 本地单用户默认全放行；接定时任务/脚本时改 readOnly() 或 confirmWrites()
                com.jujin.agent.runtime.tool.ApprovalPolicy.permissive(),
                true, budget, reserve, toolTimeout);
        });
    }
}
