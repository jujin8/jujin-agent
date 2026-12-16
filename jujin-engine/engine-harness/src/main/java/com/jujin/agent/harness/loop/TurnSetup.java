package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.prompt.ChatContext;
import com.jujin.agent.harness.prompt.ChatContextSource;
import com.jujin.agent.harness.prompt.ChatPrompt;
import com.jujin.agent.harness.tool.AskUserTool;
import com.jujin.agent.harness.tool.ToolEvidenceTool;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.ledger.ToolLedger;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.evidence.EvidenceLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一轮开始前的准备 —— 工具表、本轮系统提示、轮内预算。
 *
 * <p>从 {@link TurnExecution} 的 body 闭包抽出。三条规则都写在这里：
 * <ul>
 *   <li>工具表必须在会话内稳定：台账从"无"变"有"时不能突然多一个工具，
 *       所以证据/问题工具按能力池是否非空一次注册；</li>
 *   <li>系统提示每轮现拼：TurnExecution 是单例，构造期拿到的日期跑过午夜就是错的；</li>
 *   <li>提示变长会挤掉对话预算，必须按本轮提示重算一次（窗口仍是硬上限）。</li>
 * </ul>
 */
final class TurnSetup {

    private static final Logger LOG = LoggerFactory.getLogger(TurnSetup.class);

    private final AbilityCatalog catalog;
    private final ChatContextSource contextSource;
    private final com.jujin.agent.runtime.context.ContextPolicy contextPolicy;
    private final int configuredMaxChars;
    private final int outputReserveTokens;
    private final AgentModel model;

    TurnSetup(AbilityCatalog catalog, ChatContextSource contextSource,
              com.jujin.agent.runtime.context.ContextPolicy contextPolicy,
              int configuredMaxChars, int outputReserveTokens, AgentModel model) {
        this.catalog = catalog;
        this.contextSource = contextSource;
        this.contextPolicy = contextPolicy;
        this.configuredMaxChars = configuredMaxChars;
        this.outputReserveTokens = outputReserveTokens;
        this.model = model;
    }

    record Prepared(ToolRegistry tools, String systemPrompt,
                    com.jujin.agent.runtime.context.ContextPolicy policy) {}

    Prepared prepare(AccountContext account, Market market, AbilityContext.EventSink events,
                     ToolLedger toolLedger, EvidenceLedger evidenceLedger,
                     TurnRunner.Context ctx, String accountId, String sessionId) {
        ToolRegistry tools = catalog.registryFor(new AbilityContext(
            account == null ? AccountContext.LOCAL_ID : account.accountId(),
            account == null ? AccountContext.LOCAL_ID : account.accountName(),
            market == null ? "CN" : market.name(),
            events,
            // 长任务（回测/深挖诊断）靠它轮询"用户按了停止没有"；ctx 为空时不可取消。
            ctx == null ? () -> false : ctx::cancelled), evidenceLedger);
        // 工具表必须在会话内稳定：台账从"无"变"有"时不能突然多一个工具。
        // 先确认能力池非空，避免把"空能力池"误报成可用的单工具会话。
        boolean hasCapabilities = !tools.specs().isEmpty();
        if (hasCapabilities && !tools.has(ToolEvidenceTool.NAME)) {
            tools.register(new ToolEvidenceTool(toolLedger));
        }
        // 问题工具也必须常驻：会话中途不能因为"有没有待答问题"增删工具。
        if (hasCapabilities && !tools.has(AskUserTool.NAME)) {
            tools.register(new AskUserTool(events, sessionId));
        }

        ChatContext chatCtx;
        try {
            chatCtx = contextSource.forTurn(accountId, sessionId);
        } catch (RuntimeException e) {
            // 取上下文失败不该让整轮失败：记忆/画像是增强项，退化成"只有日期"
            LOG.warn("[chat] 本轮上下文获取失败，退化为仅日期: {}", e.getMessage());
            chatCtx = ChatContext.empty();
        }
        String systemPrompt = ChatPrompt.build(chatCtx, toolLedger.promptBlock(),
            ctx == null ? "" : ctx.evidencePrompt());

        var policy = contextPolicy;
        long window = model == null ? 0 : model.contextWindowTokens();
        if (configuredMaxChars > 0) {
            policy = contextPolicy.withMaxChars(
                com.jujin.agent.runtime.context.ContextPolicy.resolveMaxChars(
                    configuredMaxChars, window, outputReserveTokens, systemPrompt.length()));
        }
        return new Prepared(tools, systemPrompt, policy);
    }
}
