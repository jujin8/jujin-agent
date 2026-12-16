package com.jujin.agent.harness.loop;

import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.runtime.core.AgentMessage;

import java.util.List;

/**
 * transcript 与历史之间的取舍 —— 从 {@link TurnExecution} 抽出的纯函数。
 *
 * <p>三件事都只回答"哪些消息该进模型/该给抽取器"：
 * <ul>
 *   <li>{@code historyFor} 去重（TurnFactory 会提前落 user 消息）；</li>
 *   <li>{@code usableRounds} 只放成对的 user+assistant（孤立 user 会让模型以为上一轮没回答）；</li>
 *   <li>{@code currentTurnMessages} 只取本轮（整段喂抽取器会让偏好每轮被重新抽一遍）。</li>
 * </ul>
 * 它们没有副作用，抽出来可以单独喂事件流验证。
 */
final class TurnTranscript {

    private TurnTranscript() {}

    /**
     * 本轮的历史 + 去重。
     *
     * <p>为什么需要去重：{@code TurnFactory} 为了让会话时间线**先出现**"用户刚说了什么"，
     * 会在一轮开始前就写入 user 消息。那条已经在历史里了，{@code AgentLoop} 又会追加本轮输入 ——
     * 不去重就会把用户的话发两遍（模型常见反应是"你重复了"）。
     *
     * <p>按**文本相等**判断而不是按位置：定时任务等路径不会预先写 user 消息，
     * 历史末条可能是上一轮的（不能被误删）。
     */
    static List<AgentMessage> historyFor(TurnRunner.Context ctx, String userMessage) {
        var history = ctx == null ? null : ctx.history();
        if (history == null || history.isEmpty()) return List.of();
        var last = history.get(history.size() - 1);
        boolean lastIsThisInput = last.role() == AgentMessage.Role.USER
            && userMessage != null && userMessage.equals(last.text());
        var beforeThisInput = lastIsThisInput ? history.subList(0, history.size() - 1) : history;
        return usableRounds(beforeThisInput);
    }

    /**
     * 只把"用户提问 + 助手回答"成对的轮次送进模型。
     *
     * <p>事件流里可能有失败的轮次（只有 user）、被停止的轮次（不写 assistant）、
     * 或者历史摘要这类没有配对 user 的前缀。chat 的历史不能把它们当成正常对话：
     * 孤立 user 会让模型以为"上一轮没回答"，孤立 assistant 会被当成用户没问过的结论。
     *
     * <p>连续多条 user（运行中补充）保留在同一组里，直到下一条 assistant 出现；
     * 末尾没有回答的 user 丢弃。开头的摘要 assistant 保留为前缀。
     */
    static List<AgentMessage> usableRounds(List<AgentMessage> history) {
        if (history == null || history.isEmpty()) return List.of();
        var out = new java.util.ArrayList<AgentMessage>();
        var pendingUsers = new java.util.ArrayList<AgentMessage>();
        boolean seenUser = false;
        for (var m : history) {
            if (m == null) continue;
            switch (m.role()) {
                case USER -> {
                    seenUser = true;
                    pendingUsers.add(m);
                }
                case ASSISTANT -> {
                    if (pendingUsers.isEmpty()) {
                        // 摘要前缀：没有 user 配对，但必须保留，否则压缩后的会话失忆
                        if (!seenUser) out.add(m);
                        continue;
                    }
                    out.addAll(pendingUsers);
                    pendingUsers.clear();
                    out.add(m);
                }
                default -> { /* TOOL 不进入跨轮历史 */ }
            }
        }
        return List.copyOf(out);
    }

    /**
     * 截出**本轮**的 transcript（从最后一条与本轮输入相同的用户消息开始）。
     *
     * <p>为什么不能整段用：{@code outcome.transcript()} 是从会话历史接上去的，
     * 整段喂给记忆抽取器会让**每一轮都把前几轮说过的偏好重新抽一遍**。
     * 实测：同一句"只做中线"在随后两轮各被写成一条新记忆（措辞不同，
     * {@code AgentMemoryStore} 的字面去重挡不住），条数随轮数单调上涨。
     *
     * <p>定位方式是"最后一条与本轮输入相同的用户消息"：steer 追加的用户消息在它之后，
     * 仍属于本轮；找不到（例如输入被压缩裁剪过）就退化成整段 —— 宁可多给，不可漏给。
     */
    static List<AgentMessage> currentTurnMessages(List<AgentMessage> transcript, String userMessage) {
        if (transcript == null || transcript.isEmpty() || userMessage == null) return transcript;
        for (int i = transcript.size() - 1; i >= 0; i--) {
            var m = transcript.get(i);
            if (m.role() == AgentMessage.Role.USER && userMessage.equals(m.text())) {
                return List.copyOf(transcript.subList(i, transcript.size()));
            }
        }
        return transcript;
    }

    /** 恢复 transcript = 当前历史 + 暂停时的 assistant(tool_calls)。 */
    static List<AgentMessage> resumeTranscript(TurnRunner.Context ctx, PendingApprovals.Snapshot pending) {
        var history = new java.util.ArrayList<AgentMessage>();
        // ctx.history() 已由 conversationHistory 过滤过可用轮次；这里不能再经 usableRounds，
        // 否则审批暂停轮保留下来、等待配对的原始 user 提示会被当作“孤立 user”丢掉。
        if (ctx != null && ctx.history() != null) history.addAll(ctx.history());
        var calls = pending.calls().stream().map(c -> new com.jujin.agent.runtime.core.AgentToolCall(
            c.callId(), c.toolName(), c.args() == null ? java.util.Map.of() : c.args())).toList();
        history.add(AgentMessage.assistant(pending.assistantText(), calls));
        return history;
    }

    /** 把 HITL 快照还原成循环认识的审批列表。 */
    static List<com.jujin.agent.runtime.loop.AgentLoop.ToolApproval> resumeApprovals(
            PendingApprovals.Snapshot pending) {
        var out = new java.util.ArrayList<com.jujin.agent.runtime.loop.AgentLoop.ToolApproval>();
        for (var c : pending.calls()) {
            boolean approved = switch (c.decision() == null ? "" : c.decision().toUpperCase(java.util.Locale.ROOT)) {
                case "ALLOW" -> true;
                case "DENY" -> false;
                default -> Boolean.TRUE.equals(pending.decisions().get(c.callId()));
            };
            out.add(new com.jujin.agent.runtime.loop.AgentLoop.ToolApproval(
                c.callId(), c.toolName(), c.args(), approved));
        }
        return out;
    }

    /** 本地证据 [E#] 在最终正文里的字符区间；未引用时返回 [-1,-1]。 */
    static int[] citationPosition(String text, String evidenceId) {
        if (text == null || evidenceId == null || evidenceId.isBlank()) {
            return new int[]{-1, -1};
        }
        String marker = "[" + evidenceId + "]";
        int start = text.indexOf(marker);
        return start < 0 ? new int[]{-1, -1} : new int[]{start, start + marker.length()};
    }
}
