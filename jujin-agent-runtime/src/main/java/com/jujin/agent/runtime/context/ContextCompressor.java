package com.jujin.agent.runtime.context;

import java.util.ArrayList;
import java.util.List;
import com.jujin.agent.runtime.core.AgentMessage;

/**
 * 轮内上下文压缩 —— **纯函数，确定性，不调模型**。
 *
 * <h2>为什么先做确定性的这一档</h2>
 * 真正会爆的是工具结果：一轮最多 12 × 8 = 96 条、每条 8000 字符，最坏约 77 万字符。
 * 而工具结果恰恰是最可以"200 毫秒重查"的那部分（行情/新闻/财报都有缓存）。
 * 纯字符串折叠就能把绝大部分量降下来，且不花钱、不加延迟、**结果可复现** ——
 * 排查时不会"上次跑得出来这次跑不出来"。
 *
 * <h2>两条硬规则</h2>
 * <ul>
 *   <li><b>配对不可拆</b>：{@code assistant(toolCalls)} 与它那几个 {@code tool} 结果是一个原子组，
 *       折叠和丢弃都按整组做。拆开的后果不是报错，而是模型行为异常。</li>
 *   <li><b>正在用的不能动</b>：最后一条 user 消息、最近 N 组工具调用，一律不碰。</li>
 * </ul>
 *
 * <h2>它不改事实</h2>
 * 只改"送给模型的这一份 transcript"；事件流与会话历史一个字都不动，
 * 原始数字永远能从 {@code events.jsonl} 查回来。
 */
public final class ContextCompressor {

    private ContextCompressor() { }

    /**
     * 压缩结果。
     *
     * @param messages    压缩后的消息（不可变）
     * @param before      压缩前字符数
     * @param after       压缩后字符数
     * @param foldedTools 被折叠的工具结果条数
     * @param foldedTurns 被折成一行的组数
     * @param compressedTurns 被压成"要点行"的组数（不是丢弃：里面能引用的数字会留下来）
     * @param stage       实际用到的最高档（0=没压，1=折叠结果，2=折叠组，3=丢组）
     */
    public record Result(List<AgentMessage> messages, int before, int after,
                         int foldedTools, int foldedTurns, int compressedTurns, int stage) {

        public boolean compressed() {
            return stage > 0;
        }

        /** 压完仍超预算 —— 调用方必须如实失败，不许假装成功。 */
        public boolean stillOver(int budget) {
            return after > budget;
        }
    }

    /** 一条消息的字符开销（判定预算用）。 */
    public static int chars(AgentMessage m) {
        int n = m.text() == null ? 0 : m.text().length();
        for (var c : m.toolCalls()) {
            n += c.name() == null ? 0 : c.name().length();
            n += c.args() == null ? 0 : c.args().toString().length();
        }
        return n;
    }

    public static int totalChars(List<AgentMessage> messages) {
        int n = 0;
        for (var m : messages) n += chars(m);
        return n;
    }

    /**
     * 按预算压缩。
     *
     * @return {@code null} 表示没到预算、一条都没动（调用方据此完全不替换 transcript）
     */
    public static Result compress(List<AgentMessage> source, ContextPolicy policy) {
        int budget = policy.maxChars();
        int before = totalChars(source);
        if (before <= budget) return null;

        var work = new ArrayList<>(source);
        int foldedTools = 0;
        int foldedTurns = 0;
        int compressedTurns = 0;
        int stage = 0;

        // ── 第 1 档：折叠最旧的工具结果正文（保留首尾，工具名/参数/顺序都不变）──
        int protectFrom = protectedFrom(work, policy);
        for (int i = 0; i < protectFrom && totalChars(work) > budget; i++) {
            var m = work.get(i);
            if (m.role() != AgentMessage.Role.TOOL) continue;
            var folded = foldTool(m, policy.foldToolChars());
            if (folded != m) {
                work.set(i, folded);
                foldedTools++;
                stage = Math.max(stage, 1);
            }
        }

        // ── 第 1 档补：还没够，就**连保护段里的工具结果也折叠** ──
        // 折叠只是保留首尾，不动配对、不动顺序、不丢任何一条 ——
        // 这比"因为当前这组太大就把整轮判失败"好得多：模型仍能看到开头与结尾。
        if (totalChars(work) > budget) {
            for (int i = 0; i < work.size() && totalChars(work) > budget; i++) {
                var m = work.get(i);
                if (m.role() != AgentMessage.Role.TOOL) continue;
                var folded = foldTool(m, policy.foldToolChars());
                if (folded != m) {
                    work.set(i, folded);
                    foldedTools++;
                    stage = Math.max(stage, 1);
                }
            }
        }

        // ── 第 2 档：把更早的整组折成一行 ──
        // **每折一组就重新分组**：replace 会改变后面各组的下标，
        // 拿旧的 start/end 继续操作会切到别的组上 —— 那正是"配对被拆"的来源。
        while (totalChars(work) > budget) {
            var gs = groups(work);
            int from = protectedFrom(work, policy);
            var victim = gs.stream()
                .filter(g -> g.toolGroup() && g.start() < from && g.end() <= from)
                .findFirst();
            if (victim.isEmpty()) break;                      // 只剩保护段
            var g = victim.get();
            String facts = factsOf(work, g);
            var one = AgentMessage.assistant("[第 " + (g.start() + 1) + " 条起：调用了 "
                + String.join("、", g.toolNames()) + "，结果略（当时约 " + g.chars(work) + " 字符）"
                + (facts.isEmpty() ? "" : "；要点：" + facts) + "]");
            replace(work, g, List.of(one));
            foldedTurns++;
            stage = Math.max(stage, 2);
        }

        // ── 第 3 档：从最旧的整组开始压掉（仍不碰保护段）──
        // **不再是"整段消失"**：先把里面的数字/代码抽成一行留下。
        // 一行要点几十个字符，换回"后面还能引用那些数字"，这笔买卖永远划算。
        // 硬保险：每轮至少要让一条消息变成压缩标记，否则就是没进展 ——
        // 这个循环跑在请求路径上，**卡死一次就是一次挂起的会话**。
        int guard = work.size() + 1;
        while (totalChars(work) > budget && guard-- > 0) {
            var gs = groups(work);
            int from = protectedFrom(work, policy);
            var victim = gs.stream()
                .filter(g -> g.start() < from && g.end() <= from)
                .filter(g -> !isLastUser(work, g))             // 用户最后问的那句永不被丢
                // 已经压成一行要点的别再压 —— 否则抽出来的还是同样的要点，
                // 原地替换，字符数不变，循环永远退不出去（踩过）
                .filter(g -> !isCompressedMarker(work.get(g.start())))
                .findFirst();
            if (victim.isEmpty()) break;                       // 只剩保护段，没得更少了
            if (gs.size() <= 1) break;
            var g = victim.get();
            String facts = factsOf(work, g);
            if (facts.isEmpty()) {
                remove(work, g);                               // 没有要点：真删（留着也是噪声）
            } else {
                replace(work, g, List.of(AgentMessage
                    .assistant("[已压缩第 " + (g.start() + 1) + " 条起；要点：" + facts + "]")));
            }
            compressedTurns++;
            stage = 3;
        }

        return new Result(List.copyOf(work), before, totalChars(work),
            foldedTools, foldedTurns, compressedTurns, stage);
    }

    // ── 保护段 ──────────────────────────────────────────────

    /**
     * 保护段的起点：**其后的消息一律不动**（最近 N 个工具组，模型正在用的观察）。
     *
     * <p>「最后一条 user 消息」**不在这里保护** —— 它通常位于整段 transcript 的前部
     * （本轮输入之后全是工具组），按"从它开始保护"会把可压缩的部分全部罩住，
     * 等于压缩永远不生效。它的保护放在丢弃那一步单独判断（{@link #isLastUser}）：
     * 折叠本来就不会碰 user 消息，只有丢弃会，所以在丢弃时跳过它所在的组就够了。
     */
    static int protectedFrom(List<AgentMessage> messages, ContextPolicy policy) {
        var gs = groups(messages);
        if (gs.isEmpty()) return messages.size();
        int keep = Math.max(0, policy.keepRecentGroups());
        int idx = Math.max(0, gs.size() - keep);
        return idx >= gs.size() ? messages.size() : gs.get(idx).start();
    }

    /** 这一段消息里是否包含最后一条 user 消息（丢弃时不能把它一起带走）。 */
    static boolean isLastUser(List<AgentMessage> messages, Group g) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            var m = messages.get(i);
            if (m.role() == AgentMessage.Role.USER) {
                return i >= g.start() && i < g.end();
            }
        }
        return false;
    }

    /** 这一条是否已经是"压缩成要点"的标记（再压一次没有任何收益）。 */
    private static boolean isCompressedMarker(AgentMessage m) {
        return m.role() == AgentMessage.Role.ASSISTANT
            && m.text() != null && m.text().startsWith("[已压缩第 ");
    }

    /** 一组消息里所有"不能丢"的内容（代码/日期/价格/百分比，去重保序）。 */
    static String factsOf(List<AgentMessage> messages, Group g) {
        var sb = new StringBuilder();
        for (int i = g.start(); i < g.end() && i < messages.size(); i++) {
            if (messages.get(i).text() != null) sb.append(messages.get(i).text()).append('\n');
        }
        return KeyFacts.extract(sb.toString(), KeyFacts.MAX_ITEMS);
    }

    // ── 折叠 ────────────────────────────────────────────────

    static AgentMessage foldTool(AgentMessage m, int keep) {
        String text = m.text() == null ? "" : m.text();
        if (text.length() <= keep * 2 + 120) return m;   // 本来就不长，折了没意义
        String head = text.substring(0, keep);
        String tail = text.substring(text.length() - keep);
        // **中段也要留东西**：只保首尾会把"财报中段的净利"整段吃掉。
        // 抽的是数字/代码/日期 —— 对分析来说丢掉散文无所谓，丢掉数字就全错了。
        String middle = text.substring(keep, text.length() - keep);
        String facts = KeyFacts.extract(middle, KeyFacts.MAX_ITEMS);
        String mid = facts.isEmpty() ? "" : " … [中段要点：" + facts + "] … ";
        return AgentMessage.tool(m.toolCallId(), m.toolName(),
            "[已折叠：" + (m.toolName() == null ? "工具" : m.toolName()) + " 原始 " + text.length()
                + " 字符，保留首尾] " + head + mid + tail);
    }

    // ── 分组（assistant(toolCalls) + 它的 tool 结果 = 一组）────────

    /** 一组消息：{@code [start, end)}。工具组从一条带 tool_calls 的 assistant 开始。 */
    record Group(int start, int end, boolean toolGroup, List<String> toolNames) {
        boolean hasToolCalls() {
            return toolGroup;
        }

        int chars(List<AgentMessage> messages) {
            int n = 0;
            for (int i = start; i < end; i++) n += ContextCompressor.chars(messages.get(i));
            return n;
        }
    }

    static List<Group> groups(List<AgentMessage> messages) {
        var out = new ArrayList<Group>();
        int i = 0;
        while (i < messages.size()) {
            var m = messages.get(i);
            if (m.role() == AgentMessage.Role.ASSISTANT && !m.toolCalls().isEmpty()) {
                int start = i;
                var names = new ArrayList<String>();
                for (var c : m.toolCalls()) names.add(String.valueOf(c.name()));
                i++;
                // 只吃紧跟其后的 tool 结果：中间插了别的消息就是新的一组
                while (i < messages.size() && messages.get(i).role() == AgentMessage.Role.TOOL) i++;
                out.add(new Group(start, i, true, List.copyOf(names)));
            } else {
                out.add(new Group(i, i + 1, false, List.of()));
                i++;
            }
        }
        return out;
    }

    // ── 列表操作（保持其它元素顺序）────────────────────────────

    private static void replace(ArrayList<AgentMessage> list, Group g, List<AgentMessage> with) {
        for (int i = g.end() - 1; i >= g.start(); i--) list.remove(i);
        list.addAll(g.start(), with);
    }

    private static void remove(ArrayList<AgentMessage> list, Group g) {
        for (int i = g.end() - 1; i >= g.start(); i--) list.remove(i);
    }
}
