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
        // 时间端口：**唯一**允许"取当前时间"的来源。需要"今天"的组件（记忆过期、账本结算基准、
        // 缓存命中判断）一律注入它，而不是各自调 LocalDate.now() —— 那些地方的时间是业务决策，
        // 测试要能钉住，回测/重放要能替换。
        //
        // 时区刻意用**系统默认**而不是 UTC：`LocalDate.now()` 原来的口径就是本机时区，
        // 换成 UTC 会让 A 股用户在北京时间 08:00 之前拿到"昨天"（UTC 仍是前一天）——
        // 交易日/过期日都会整体前移一天。要改时区是产品决策，不该由这次收口顺手改掉。
        b.bind(java.time.Clock.class).to(c -> java.time.Clock.systemDefaultZone());

        // PM 档案：身份（InvestStyle）+ 判断史（decision_ledger）的聚合
        b.bind(com.jujin.agent.assess.profile.PmProfile.class)
            .to(com.jujin.agent.assess.profile.PmProfile.class);
        // 跨轮摘要：用快档模型；失败返回 null → TurnRunner 保留旧摘要并降级为丢旧
        b.bind(com.jujin.agent.runtime.context.DigestSupport.class)
            .to(com.jujin.agent.assess.runtime.LlmDigestWriter.class);
        b.bind(com.jujin.agent.harness.loop.TurnExecution.class).to(c -> {
            var llm = c.get(com.jujin.agent.assess.llm.LlmClient.class);
            // 系统提示与上下文预算共用一处定义：改提示长度会改变可用预算。
            // 注意这里给的是**静态正文**：每轮的日期/画像/记忆由 ChatContextSource 追加
            // （TurnExecution 是单例，构造期拿到的日期跑过午夜就是错的）。
            String sysPrompt = com.jujin.agent.harness.loop.TurnExecution.SYSTEM_PROMPT;
            var cfg = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class);
            int budget = Integer.parseInt(cfg.resolve("agent.context.max-chars", "120000").trim());
            int reserve = Integer.parseInt(cfg.resolve("agent.context.output-reserve", "16384").trim());
            long toolTimeout = Long.parseLong(cfg.resolve("agent.tool.timeout-ms", "120000").trim());
            // 两个独立的开关（都不是"总闸"）：
            //   inject  —— 每轮把最近记忆注入提示（几乎零成本）；
            //   extract —— 回合末自动抽取（花一次快档模型调用）。
            // 关任何一个都不影响 memory_search / memory_write 工具 —— 那由模型显式使用。
            boolean memoryInject = Boolean.parseBoolean(
                cfg.resolve("agent.memory.inject", "true").trim());
            boolean memoryExtract = Boolean.parseBoolean(
                cfg.resolve("agent.memory.extract", "true").trim());
            boolean memoryIndex = Boolean.parseBoolean(
                cfg.resolve("agent.memory.inject.index", "true").trim());
            boolean autoContinue = Boolean.parseBoolean(
                cfg.resolve("agent.auto-continue", "true").trim());
            String billingJson = cfg.resolve("agent.billing.prices", "");
            if (billingJson.isBlank()) billingJson = cfg.resolve("AGENT_BILLING_PRICES", "");
            String priceVersion = cfg.resolve("agent.billing.price-version", "");
            if (priceVersion.isBlank()) priceVersion = cfg.resolve("AGENT_BILLING_PRICE_VERSION", "default");
            String billingModel = cfg.resolve("agent.billing.model", "");
            if (billingModel.isBlank()) billingModel = cfg.resolve("AGENT_BILLING_MODEL", "");
            if (billingModel.isBlank()) billingModel = cfg.resolve("LLM_FAST_MODEL", "deepseek-v4-flash");
            var billing = com.jujin.agent.runtime.billing.AgentBilling.fromJson(
                billingJson, priceVersion);
            var model = llm == null ? null
                : new com.jujin.agent.assess.runtime.LlmAgentModel(llm, sysPrompt)
                    .withAutoContinue(autoContinue);

            var background = new com.jujin.agent.analysis.ChatBackground(
                c.get(com.jujin.agent.account.AccountDirectoryPort.class),
                c.get(com.jujin.agent.abilities.support.profile.UserProfilePort.class),
                c.get(com.jujin.agent.storage.memory.AgentMemoryPort.class),
                c.get(java.time.Clock.class),
                c.get(com.jujin.agent.abilities.memory.MemoryExtractor.class),
                memoryInject, memoryExtract, memoryIndex);

            return com.jujin.agent.harness.loop.TurnExecution
                .builder(c.get(com.jujin.agent.harness.ability.AbilityCatalog.class), model)
                // 本地单用户默认全放行；接定时任务/脚本时改 readOnly() 或 confirmWrites()
                .approvals(com.jujin.agent.effects.ApprovalPolicy.permissive())
                .contextChars(budget, reserve)
                .toolTimeoutMs(toolTimeout)
                .contextSource(background)
                .memoryHook(background.memoryHook())
                .billing(billing, billingModel)
                .build();
        });
    }
}
