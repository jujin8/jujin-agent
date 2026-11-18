package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.guard.ActionGrounding;
import com.jujin.agent.harness.guard.NumberGrounding;
import com.jujin.agent.harness.memory.TurnMemoryHook;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.event.SessionEventType;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.tool.AbilityContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * 一轮结束后的三条"增强项" —— 数字接地、动作接地、记忆沉淀。
 *
 * <p>从 {@link TurnExecution} 抽出。它们的共同约束是<b>失败不能让这一轮失败</b>：
 * 校验自己炸了就跳过，记忆抽取异步跑、异常只记 debug。放在一处，
 * 这条边界不用在每个 try/catch 里重新解释一遍。
 */
final class TurnGrounding {

    private static final Logger LOG = LoggerFactory.getLogger(TurnGrounding.class);

    private TurnGrounding() {}

    /**
     * 应用数字/动作接地，返回（可能被标注过的）最终正文。
     *
     * <p>数字接地：回答里的数字必须在**本轮工具结果**里有出处。诊断链路有质量门，
     * 聊天链路此前没有任何事后校验：工具挂了、没调工具，模型照样能写出"市盈率 32.5 倍"。
     * 这里做最小的一件事 —— 做差集，把找不到出处的数字如实告诉用户（不重试、不改写结论）。
     *
     * <p>动作接地：声称"已记住/已删除/工具失败"时，本轮工具有没有记录。
     * 真实会话里抓到过 4 次：没有工具调用，却报出了 id / 工具失败 / 清掉记忆。
     */
    static String applyGrounding(String finalText, AgentLoop.Outcome outcome, String userMessage,
                                 AbilityContext.EventSink events) {
        String text = finalText;
        try {
            var evidence = new java.util.ArrayList<String>();
            for (var m : outcome.transcript()) {
                if (m.role() == AgentMessage.Role.TOOL && m.text() != null && !m.text().isBlank()) {
                    evidence.add(m.text());
                }
            }
            var ground = NumberGrounding.check(text, evidence, userMessage);
            if (ground.worthTelling()) {
                LOG.warn("[agent-turn] 有 {} 个数字未在工具结果中找到出处: {}",
                    ground.ungrounded().size(), ground.ungrounded());
                events.accept(SessionEventType.GROUNDING_WARN.type(),
                    Map.of("numbers", ground.ungrounded(),
                        "checked", ground.checked(),
                        "note", NumberGrounding.note(ground)));
                text = NumberGrounding.annotate(text, ground);
            }
        } catch (RuntimeException e) {
            // 校验是增强项：它自己出错不能影响已经生成好的回答
            LOG.debug("[agent-turn] 接地校验跳过: {}", e.getMessage());
        }

        try {
            var action = ActionGrounding.check(text, outcome.transcript(), outcome.toolRuns());
            if (action.worthTelling()) {
                LOG.warn("[agent-turn] 动作/工具结果校验: {}", action.issues());
                events.accept(SessionEventType.ACTION_WARN.type(),
                    Map.of("issues", action.issues(), "note", action.note()));
                text = ActionGrounding.annotate(text, action);
            }
        } catch (RuntimeException e) {
            LOG.debug("[agent-turn] 动作接地校验跳过: {}", e.getMessage());
        }
        return text;
    }

    /**
     * 记忆沉淀：把这一轮里"值得长期记住的事"写下来。
     *
     * <p>异步、永不阻塞、永不抛出：抽取失败不该让一次成功的回答变成失败。
     * <b>只给本轮</b>：{@code transcript} 前面挂着整段会话历史，整段喂进抽取器 =
     * 每轮把前几轮说过的偏好重新抽一遍（实测同一句"只做中线"在随后两轮各写成一条新记忆）。
     */
    static void scheduleMemory(TurnMemoryHook hook, String accountId, String sessionId,
                               AgentLoop.Outcome outcome, String userMessage) {
        if (hook == TurnMemoryHook.NONE || outcome.transcript().size() < 2) return;
        var transcript = TurnTranscript.currentTurnMessages(outcome.transcript(), userMessage);
        try {
            Thread.startVirtualThread(() -> {
                try {
                    hook.afterTurn(accountId, sessionId, transcript);
                } catch (RuntimeException e) {
                    LOG.debug("[agent-turn] 记忆沉淀失败（不影响本轮）: {}", e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            LOG.debug("[agent-turn] 记忆沉淀未能启动: {}", e.getMessage());
        }
    }
}
