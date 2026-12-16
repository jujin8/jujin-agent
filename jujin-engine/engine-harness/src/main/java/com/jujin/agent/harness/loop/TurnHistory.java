package com.jujin.agent.harness.loop;

import com.jujin.agent.session.SessionRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话事件流 → 模型历史的转换 —— 从 {@link TurnRunner} 抽出的纯读逻辑。
 *
 * <p>为什么单独成类：这段逻辑被三处共用（TurnRunner 的每轮历史、跨轮摘要、离线评测），
 * 而它只读事件、不写状态。抽出来之后，"哪些消息能进上下文"（refusal/模板/失败轮）
 * 与"超预算怎么办"（先摘要、摘不了才丢）可以独立评审，不必翻执行器。
 */
final class TurnHistory {

    private static final Logger LOG = LoggerFactory.getLogger(TurnHistory.class);

    private TurnHistory() {}


    /** message 事件是否可进入上下文；缺少新元数据的老消息按可用处理。 */
    static boolean messageUsable(java.util.Map<String, Object> data) {
        Object usable = data == null ? null : data.get("usable");
        if (usable instanceof Boolean b && !b) return false;
        if ("false".equalsIgnoreCase(String.valueOf(usable))) return false;
        String kind = data == null ? "" : String.valueOf(data.getOrDefault("kind", ""));
        if ("REFUSAL".equals(kind) || "TEMPLATE".equals(kind)
                || "ERROR".equals(kind) || "TOOL_ONLY".equals(kind)
                || "AWAITING_APPROVAL".equals(kind)) {
            return false;
        }
        return !"REFUSAL".equals(String.valueOf(data.getOrDefault("stop", "")));
    }

    /** 历史回放给模型时去掉上一轮的 [E#] 标记（引用由消息事件保存，不丢给用户）。 */
    static String stripCitationMarkers(String text) {
        return text == null ? "" : text.replaceAll("\\s*\\[E\\d+\\]", "").strip();
    }

    /**
     * 从事件流里取对话正文当历史（不带摘要：超预算时从旧到新丢，至少保留最后一条）。
     *
     * <p>只认 {@code message} 事件：工具调用/结果不进历史（上一轮的执行细节回放既费
     * 上下文，又容易被模型当成这一轮的观察）。进度、状态事件同理不进。
     */
    static java.util.List<com.jujin.agent.runtime.core.AgentMessage> conversationHistory(
            SessionRecorder recorder, int maxChars) {
        return conversationHistory(recorder, maxChars, null, 0);
    }

    /**
     * 从事件流取对话正文当历史 —— 超预算时**先摘要，摘不了才丢**。
     *
     * <h2>为什么不直接丢</h2>
     * 原来的做法是"从旧到新丢到能放下"，用户看到的是"模型忘了我最开始要什么"。
     * 摘要是把这段丢掉的内容压成几百字留在最前面（用户的原始需求逐字保留），
     * 让长会话仍然接得上。
     *
     * <h2>三条纪律（照抄 solon-ai 踩过的坑）</h2>
     * <ul>
     *   <li><b>滚动合并</b>：新摘要以旧摘要为输入，不是每次把全文重摘一遍；</li>
     *   <li><b>旧摘要绝不静默丢</b>：生成失败就保留旧的，并记一条 {@code degraded} 事件；</li>
     *   <li><b>滞后带</b>：新增要丢的内容不到阈值就这轮先原样发（略超预算），
     *       避免"多一句就摘一次"的抖动。</li>
     * </ul>
     *
     * @param digests     摘要生成口（null = 不摘要）
     * @param minNewChars 值得再摘一次的最小新增量
     */
    public static java.util.List<com.jujin.agent.runtime.core.AgentMessage> conversationHistory(
            SessionRecorder recorder, int maxChars, com.jujin.agent.runtime.context.DigestSupport digests,
            int minNewChars) {
        var events = recorder.visibleHistory();

        // 1) 找最新的一份有效摘要（覆盖到哪个 seq）
        long coversUpTo = 0;
        String digestText = null;
        for (var e : events) {
            if (!com.jujin.agent.runtime.event.SessionEventType.CONTEXT_DIGEST.type().equals(e.type())) continue;
            var d = e.data();
            Object up = d == null ? null : d.get("coversUpTo");
            Object text = d == null ? null : d.get("text");
            long upTo = up == null ? 0 : Long.parseLong(String.valueOf(up));
            String t = text == null ? null : String.valueOf(text);
            if (t != null && !t.isBlank() && upTo >= coversUpTo) {
                coversUpTo = upTo;
                digestText = t;
            }
        }

        // 2) 摘要之后的消息才进历史（之前的内容已经被它代表）
        var msgs = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        var seqOf = new java.util.ArrayList<Long>();
        int pendingStart = -1;
        boolean pendingUser = false;
        for (var e : events) {
            if (e.seq() <= coversUpTo) continue;
            var data = e.data();
            if (data == null) continue;
            // 失败/停止轮次没有 assistant 正文时，用状态事件把待配对 user 一起丢掉。
            if ("assistant_status".equals(e.type())) {
                boolean paused = "AWAITING_APPROVAL".equals(
                    String.valueOf(data.getOrDefault("kind", "")));
                if (!messageUsable(data) && pendingUser && !paused) {
                    while (msgs.size() > pendingStart) {
                        msgs.remove(msgs.size() - 1);
                        seqOf.remove(seqOf.size() - 1);
                    }
                    pendingUser = false;
                }
                continue;
            }
            if (!com.jujin.agent.runtime.event.SessionEventType.MESSAGE.type().equals(e.type())) continue;
            String role = String.valueOf(data.getOrDefault("role", ""));
            String text = String.valueOf(data.getOrDefault("text", ""));
            if (text.isBlank()) continue;
            if ("assistant".equals(role)) {
                // 上一轮的 [E#] 属于上一轮账本；带进本轮会被模型当成当前证据。
                // 引用本身由 message 事件持久化，UI/历史仍能显示来源。
                text = stripCitationMarkers(text);
            }
            boolean usable = !"assistant".equals(role) || messageUsable(data);
            if ("user".equals(role)) {
                if (!pendingUser) {
                    pendingStart = msgs.size();
                    pendingUser = true;
                }
                msgs.add(com.jujin.agent.runtime.core.AgentMessage.user(text));
                seqOf.add(e.seq());
                continue;
            }
            if ("assistant".equals(role)) {
                if (!usable) {
                    boolean paused = "AWAITING_APPROVAL".equals(
                        String.valueOf(data.getOrDefault("kind", "")));
                    if (pendingUser && !paused) {
                        while (msgs.size() > pendingStart) {
                            msgs.remove(msgs.size() - 1);
                            seqOf.remove(seqOf.size() - 1);
                        }
                        pendingUser = false;
                    }
                    continue;
                }
                msgs.add(com.jujin.agent.runtime.core.AgentMessage.assistant(text));
                seqOf.add(e.seq());
                pendingUser = false;
            }
        }

        if (digestText != null) {
            msgs.add(0, com.jujin.agent.runtime.core.AgentMessage
                .assistant(com.jujin.agent.runtime.context.ContextDigest.PREFIX + digestText));
            seqOf.add(0, coversUpTo);
        }
        if (maxChars <= 0) return java.util.List.copyOf(msgs);

        int total = msgs.stream().mapToInt(m -> m.text().length()).sum();
        if (total <= maxChars) return java.util.List.copyOf(msgs);

        // 3) 算出"必须丢掉多少"：从最旧开始累加，且至少留一条
        int dropTo = 0;
        int dropped = 0;
        while (dropTo < msgs.size() - 1 && total - dropped > maxChars) {
            dropped += msgs.get(dropTo).text().length();
            dropTo++;
        }
        // 摘要那条本身不能进"被丢弃集合"（它是已压缩状态）
        if (digestText != null && dropTo == 0) return java.util.List.copyOf(msgs);
        int dropFrom = digestText != null ? Math.max(1, dropTo) : dropTo;

        // 4) 没有摘要能力 → 回到原来的"丢旧"（有界，不会把超预算的历史原样发出去）
        if (digests == null) {
            return java.util.List.copyOf(msgs.subList(dropFrom, msgs.size()));
        }
        // 滞后带：这次要丢的不够多，就先原样发（略超预算），别为几百字再调一次模型
        if (dropped < minNewChars) {
            LOG.debug("历史超预算但不足摘要阈值（{} < {}），本轮原样发送", dropped, minNewChars);
            return java.util.List.copyOf(msgs);
        }

        var droppedTexts = new java.util.ArrayList<String>();
        for (int i = digestText != null ? 1 : 0; i < dropFrom; i++) droppedTexts.add(msgs.get(i).text());
        long newCoversUpTo = seqOf.get(Math.max(0, dropFrom - 1));

        String summary;
        try {
            summary = com.jujin.agent.runtime.context.ContextDigest
                .parse(digests.summarize(digestText, droppedTexts));
        } catch (RuntimeException e) {
            LOG.warn("跨轮摘要失败（保留旧摘要，本轮按丢旧处理）: {}", e.getMessage());
            summary = null;
        }

        if (summary == null) {
            // **降级但不丢旧摘要**：记一条事件说明这次没摘成，历史仍按"丢旧"走
            recorder.progress(com.jujin.agent.runtime.event.SessionEventType.CONTEXT_DIGEST.type(),
                java.util.Map.of("coversUpTo", coversUpTo, "text", digestText == null ? "" : digestText,
                    "degraded", true, "droppedChars", dropped));
            var degraded = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
            if (digestText != null) {
                degraded.add(com.jujin.agent.runtime.core.AgentMessage
                    .assistant(com.jujin.agent.runtime.context.ContextDigest.PREFIX + digestText));
            }
            degraded.addAll(msgs.subList(dropFrom, msgs.size()));
            return java.util.List.copyOf(degraded);
        }

        recorder.progress(com.jujin.agent.runtime.event.SessionEventType.CONTEXT_DIGEST.type(),
            java.util.Map.of("coversUpTo", newCoversUpTo, "text", summary,
                "degraded", false, "droppedChars", dropped,
                "mergedFrom", dropFrom - (digestText != null ? 1 : 0)));
        LOG.info("跨轮摘要更新：覆盖到 seq={}，丢弃 {} 字符，摘要 {} 字符",
            newCoversUpTo, dropped, summary.length());

        var out = new java.util.ArrayList<com.jujin.agent.runtime.core.AgentMessage>();
        out.add(com.jujin.agent.runtime.core.AgentMessage
            .assistant(com.jujin.agent.runtime.context.ContextDigest.PREFIX + summary));
        out.addAll(msgs.subList(dropFrom, msgs.size()));
        return java.util.List.copyOf(out);
    }

}
