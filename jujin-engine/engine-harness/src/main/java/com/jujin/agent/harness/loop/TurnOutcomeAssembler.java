package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.memory.TurnMemoryHook;
import com.jujin.agent.runtime.billing.AgentBilling;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentCitationRegistry;
import com.jujin.agent.runtime.core.ModelUsage;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.evidence.EvidenceLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一轮循环结束后的组装 —— 接地、记忆、引用、事件、账单，最后拼成 {@link TurnExecution.Result}。
 *
 * <p>从 {@link TurnExecution} 的 body 闭包抽出。这些步骤的共同约定是**增强项失败不影响本轮**：
 * 接地校验炸了就跳过、记忆沉淀异步且只记 debug、事件写入失败只记 debug。
 * 集中在一处之后，body 闭包只剩"准备、跑循环、组装"三步。
 */
final class TurnOutcomeAssembler {

    private static final Logger LOG = LoggerFactory.getLogger(TurnOutcomeAssembler.class);

    private final TurnMemoryHook memoryHook;
    private final AgentBilling billing;
    private final String billingModel;

    TurnOutcomeAssembler(TurnMemoryHook memoryHook, AgentBilling billing, String billingModel) {
        this.memoryHook = memoryHook;
        this.billing = billing;
        this.billingModel = billingModel;
    }

    TurnExecution.Result assemble(AgentLoop.Outcome outcome, String userMessage,
                                  AbilityContext.EventSink events, TurnRunner.Context ctx,
                                  EvidenceLedger evidenceLedger, String accountId, String sessionId,
                                  ModelUsage usage) {
        String finalText = TurnGrounding.applyGrounding(outcome.finalText(), outcome, userMessage, events);
        TurnGrounding.scheduleMemory(memoryHook, accountId, sessionId, outcome, userMessage);

        // 结构化判定，不做文案匹配：文案一改就静默失效，
        // 而失效的表现是"该等的没等" —— 用户下一轮答复就接不上。
        boolean awaiting = outcome.awaitingApproval();
        if (outcome.error() != null) {
            LOG.warn("[agent-turn] 本轮失败: {}", outcome.error());
        }
        var citations = new AgentCitationRegistry();
        citations.addAll(outcome.citations());
        for (var e : evidenceLedger.entries()) {
            int[] pos = TurnTranscript.citationPosition(finalText, e.id());
            citations.add(new AgentCitation(e.id(), e.uri(), e.title(), "",
                e.siteName(), e.dated() == null ? "" : e.dated().toString(),
                e.summary(), pos[0], pos[1]));
        }
        // 证据编号要跨轮持久化：即使这一轮失败/被停止，下一轮也要从已分配的 E# 之后继续
        TurnEvents.recordEvidence(ctx, evidenceLedger);
        if (outcome.stop() == com.jujin.agent.runtime.core.StopReason.HITL_PENDING) {
            TurnEvents.recordApprovalRequest(ctx, outcome, events, finalText);
        }
        TurnEvents.recordContextRebuild(ctx, outcome, events);
        var bill = billing.quote(billingModel, usage);
        LOG.info("[billing] model={} usage={} bill={}", billingModel, usage,
            bill == null ? "none" : bill.amount());
        return new TurnExecution.Result(finalText, awaiting, outcome.stop().name(),
            outcome.turns(), outcome.toolCalls(), outcome.toolFailures(),
            outcome.approvalsAsked(), citations.citations(), null, bill);
    }
}
