package com.jujin.agent.harness.guard;

import com.jujin.agent.runtime.core.AgentMessage;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * **动作 / 工具结果接地** —— 回答里声称"已经做过"的事，本轮工具有没有对应记录？
 *
 * <h2>为什么需要</h2>
 * 真实会话里抓到过 4 次：模型声称「已写入 id m-xxx」「写入失败（工具内部错误）」
 * 「清掉两条冲突记忆」，而那一轮**没有任何工具调用**。用户会据此相信数据变了，
 * 但实际是回合末的 extractor / supersede 在别处写入 —— 模型既没看到结果，也没拿到 id。
 *
 * <p>{@link NumberGrounding} 只校验数字，管不到这类"动作声明"。这里做三件很窄的事：
 * <ol>
 *   <li><b>记忆 ID</b>：正文里的 {@code m-xxxxxxxx} 必须在本轮工具结果里出现过；</li>
 *   <li><b>工具失败声明</b>：说"工具失败/内部错误"时，本轮必须真的有失败的工具调用；</li>
 *   <li><b>删除记忆声明</b>：说"清掉/删除…记忆"时，本轮必须有成功的 {@code memory_forget}。</li>
 * </ol>
 *
 * <h2>刻意不做的</h2>
 * <ul>
 *   <li><b>不把单独的"已记住"判假</b>：回合末 {@code MemoryExtractor} 可能真的写了，
 *       只是模型没看到 id；只有它声称了具体 id 才校验 id。</li>
 *   <li><b>不重试、不改写</b>：只加脚注 + {@code action_warn} 事件，和数字接地同一套原则。</li>
 *   <li><b>不校验所有副作用</b>：自选/定时任务/报告/画像的动作映射放到后续版本；
 *       先把已经抓到实证的三类做准。</li>
 * </ul>
 */
public final class ActionGrounding {

    /** 记忆 id：{@code m-} + 8 位十六进制（AgentMemoryStore 的生成规则）。 */
    private static final Pattern MEMORY_ID =
        Pattern.compile("\\bm-[0-9a-f]{8}\\b", Pattern.CASE_INSENSITIVE);

    /** "工具失败 / 写入错误 / 操作异常" —— 对工具结果的声明。 */
    private static final Pattern TOOL_FAILURE_CLAIM = Pattern.compile(
        "(工具|调用|操作|写入|保存|删除|创建|更新|修改|设置|取消).{0,6}(失败|错误|异常)|工具内部错误");

    /** "清掉/删除…记忆" —— 只有 memory_forget 能做。 */
    private static final Pattern FORGET_CLAIM = Pattern.compile(
        "(清掉|删掉|已删除|删除了|已移除|移除了).{0,8}记忆|memory_forget",
        Pattern.CASE_INSENSITIVE);

    /** 工具结果里的失败迹象（用于判断"失败声明"有没有证据、forget 是否成功）。 */
    private static final Pattern FAILURE_EVIDENCE = Pattern.compile(
        "失败|错误|异常|没有找到|未找到|无法|没有写入|拒绝|不允许");

    /**
     * 校验结果。
     *
     * @param issues 发现的问题（每条一句人话）
     * @param note   给用户看的脚注（没有问题时空串）
     */
    public record Result(List<String> issues, String note) {

        public Result {
            issues = issues == null ? List.of() : List.copyOf(issues);
            note = note == null ? "" : note;
        }

        public boolean worthTelling() {
            return !issues.isEmpty();
        }

        public static Result clean() {
            return new Result(List.of(), "");
        }
    }

    private ActionGrounding() { }

    /**
     * 校验一段最终回答。
     *
     * @param answer      最终正文（可空）
     * @param transcript  本轮完整消息（含 user/assistant/tool）
     * @param toolFailures 本轮工具失败次数（来自循环的计数）
     */
    public static Result check(String answer, List<AgentMessage> transcript, int toolFailures) {
        if (answer == null || answer.isBlank()) return Result.clean();

        Set<String> knownIds = new LinkedHashSet<>();
        boolean failureEvidence = toolFailures > 0;
        boolean forgetSucceeded = false;

        if (transcript != null) {
            for (var m : transcript) {
                if (m == null || m.role() != AgentMessage.Role.TOOL) continue;
                String text = m.text() == null ? "" : m.text();
                Matcher id = MEMORY_ID.matcher(text);
                while (id.find()) knownIds.add(id.group().toLowerCase(Locale.ROOT));
                boolean failed = FAILURE_EVIDENCE.matcher(text).find();
                if (failed) failureEvidence = true;
                if ("memory_forget".equals(m.toolName()) && !failed) forgetSucceeded = true;
            }
        }

        var issues = new ArrayList<String>();

        for (String raw : memoryIds(answer)) {
            if (!knownIds.contains(raw.toLowerCase(Locale.ROOT))) {
                issues.add("记忆 id `" + raw + "` 不在本轮工具结果里");
            }
        }

        if (TOOL_FAILURE_CLAIM.matcher(answer).find() && !failureEvidence) {
            issues.add("声称工具失败，但本轮没有失败的工具调用记录");
        }

        if (FORGET_CLAIM.matcher(answer).find() && !forgetSucceeded) {
            issues.add("声称删除/清空记忆，但本轮没有成功的 memory_forget 调用");
        }

        if (issues.isEmpty()) return Result.clean();
        return new Result(issues, note(issues));
    }

    /** 正文里出现的记忆 id（去重、保序）。 */
    static List<String> memoryIds(String text) {
        var out = new LinkedHashSet<String>();
        Matcher m = MEMORY_ID.matcher(text == null ? "" : text);
        while (m.find()) out.add(m.group());
        return List.copyOf(out);
    }

    /**
     * 给用户看的一行提示。措辞刻意留有余地：不能断言"这是编的"，
     * 但必须说清"本轮工具结果里没有对应记录"。
     */
    public static String note(List<String> issues) {
        if (issues == null || issues.isEmpty()) return "";
        var shown = issues.size() <= 4 ? issues : issues.subList(0, 4);
        var sb = new StringBuilder();
        sb.append("（系统校验）⚠️ 以下操作/ID 在本轮工具结果里没有对应记录，")
            .append("可能未真正执行 —— 以工具记录为准：");
        sb.append(String.join("；", shown));
        if (issues.size() > shown.size()) {
            sb.append(" 等 ").append(issues.size()).append(" 条");
        }
        return sb.toString();
    }

    /** 把提示挂到正文末尾（引用块，不混进结论）。 */
    public static String annotate(String answer, Result result) {
        if (answer == null || answer.isBlank()) return answer;
        if (result == null || !result.worthTelling()) return answer;
        return answer.stripTrailing() + "\n\n> " + result.note() + "\n";
    }

    // 供测试/诊断读取的判定入口
    static boolean hasToolFailureClaim(String text) {
        return text != null && TOOL_FAILURE_CLAIM.matcher(text).find();
    }

    static boolean hasForgetClaim(String text) {
        return text != null && FORGET_CLAIM.matcher(text).find();
    }

    static boolean hasFailureEvidence(String text) {
        return text != null && FAILURE_EVIDENCE.matcher(text).find();
    }
}
