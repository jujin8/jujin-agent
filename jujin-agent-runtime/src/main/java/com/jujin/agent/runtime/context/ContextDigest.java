package com.jujin.agent.runtime.context;

import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.runtime.prompt.PromptSection;
import com.jujin.agent.runtime.prompt.PromptSections;

import java.util.ArrayList;

/**
 * 跨轮对话摘要的**契约**：提示词、前缀、解析与上限。
 *
 * <h2>为什么这块要单独一个类</h2>
 * 摘要的成败几乎全在提示词上。而我们的场景和写代码的 agent 不一样：
 * solon-ai 的提示词要求"保留文件路径、函数名"，我们要保的是**数字、日期、标的代码**。
 * 把"股价 1444.99 元"摘成"股价小幅下跌"不是瑕疵，是事故 —— 结论会跟着错。
 *
 * <p>所以提示词、长度上限、失败判定集中在这里，改它就等于改摘要质量，一处改全处生效。
 */
public final class ContextDigest {

    private ContextDigest() { }

    /** 注入到历史最前面的标记（让模型知道这不是它自己说过的话，而是转述）。 */
    public static final String PREFIX = "[此前对话摘要] ";

    /** 摘要长度上限（字符）。超了按句截断 —— 摘要本身就超预算就失去意义。 */
    public static final int MAX_CHARS = 800;

    /** 模型表示"没东西可总结"时的回答（不当作有效摘要）。 */
    public static final String NOTHING = "(无显著进度)";

    /**
     * 生成摘要的系统提示。
     *
     * <p>四条硬要求，每条都对应一类真实事故：
     * <ol>
     *   <li>数字/日期/代码**逐字保留** —— 摘写等于改结论；</li>
     *   <li>用户原始需求**原样抄一遍** —— 长会话里模型最容易忘的就是"他到底要什么"；</li>
     *   <li>结论与风险提示必须留 —— 中间过程可以丢，下过的判断不能丢；</li>
     *   <li>长度硬上限 —— 摘要不能自己变成一份新的长上下文。</li>
     * </ol>
     */
    public static final String SYSTEM_PROMPT = PromptMarkdown.load(
        ContextDigest.class, "prompts/context-digest-system.md");

    /** 拼用户消息：旧摘要（可空）+ 本次要压掉的片段。 */
    public static String userPrompt(String previousDigest, java.util.List<String> droppedTexts) {
        var sections = new ArrayList<PromptSection>();
        if (previousDigest != null && !previousDigest.isBlank()) {
            PromptSections.add(sections, "previous",
                "### 上一版摘要（可能还有效，请合并而不是丢弃）\n" + previousDigest.strip());
        }
        var fragments = new StringBuilder("### 需要压缩的较早对话片段\n");
        for (String t : droppedTexts) {
            fragments.append("- ").append(t == null ? "" : oneLine(t)).append('\n');
        }
        PromptSections.add(sections, "fragments", fragments.toString());
        PromptSections.add(sections, "instruction", "按系统要求输出合并后的摘要。");
        return PromptSections.assemble("", sections);
    }

    /**
     * 解析并清洗模型输出。
     *
     * @return 可用的摘要文本；{@code null} 表示这次没有可用摘要（失败/无内容），调用方应保留旧摘要
     */
    public static String parse(String raw) {
        if (raw == null) return null;
        String t = raw.strip();
        if (t.isEmpty()) return null;
        if (t.equals(NOTHING) || t.contains("无显著进度")) return null;
        if (t.length() > MAX_CHARS) t = cutAtSentence(t, MAX_CHARS);
        return t.isBlank() ? null : t;
    }

    /** 按句号截断，避免把一句话切成半截。 */
    private static String cutAtSentence(String text, int max) {
        String head = text.substring(0, max);
        int dot = Math.max(head.lastIndexOf('。'), head.lastIndexOf('\n'));
        return (dot > max / 2 ? head.substring(0, dot + 1) : head) + "…";
    }

    private static String oneLine(String s) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= 200 ? t : t.substring(0, 200) + "…";
    }
}
