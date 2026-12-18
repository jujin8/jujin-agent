package com.jujin.agent.harness.prompt;

import com.jujin.agent.storage.MarketTime;

import java.time.LocalDate;
import java.util.List;

/**
 * 一轮对话的**动态上下文** —— 提示词里那些"每轮都可能不同"的部分。
 *
 * <h2>为什么单独拿出来</h2>
 * {@link ChatPrompt} 的正文必须**长期稳定**（DeepSeek/GLM 用 exact-prefix 缓存，
 * 正文从第 0 个字符就分叉 = 缓存全灭，这条教训在 {@code check-packages} ⑨ 里写着）。
 * 而日期、账户名、画像、记忆每天每轮都在变。所以：**静态正文在前，本记录渲染在后**。
 *
 * <p>这也解释了为什么不把这些字段直接拼进 {@code TurnExecution} 的构造参数：
 * TurnExecution 是容器单例，构造期拿到的日期跑过午夜就是错的。
 *
 * @param today       今天（由调用方注入时钟，不在这里 {@code MarketTime.today()}）
 * @param accountName 当前账户的显示名（可空）
 * @param profileLine 画像的一句话摘要（可空 = 未设置）
 * <p><b>与 latest_reminder 的关系</b>：DeepSeek 的 chat-demo 在历史里插
 * {@code latest_reminder} 快照，是因为它的 system prompt 不随轮变化；本项目的
 * {@link ChatPrompt#build} 每轮都重新注入今天/账户/画像/记忆，所以不需要再复制
 * 一份提醒进历史（复制反而会和当前 system prompt 冲突）。
 *
 * @param memories    长期记忆的渲染块（可空/空串 = 没有记忆）
 */
public record ChatContext(LocalDate today, String accountName,
                          String profileLine, String memories) {

    public ChatContext {
        if (today == null) today = MarketTime.today();
        if (accountName == null) accountName = "";
        if (profileLine == null) profileLine = "";
        if (memories == null) memories = "";
    }

    /** 空上下文（测试/离线装配用）：只有日期。 */
    public static ChatContext empty() {
        return new ChatContext(MarketTime.today(), "", "", "");
    }

    /** 有没有画像。 */
    public boolean hasProfile() {
        return !profileLine.isBlank();
    }

    /** 有没有长期记忆。 */
    public boolean hasMemories() {
        return !memories.isBlank();
    }

    /** 换记忆（同一轮里先取上下文再取记忆的场景）。 */
    public ChatContext withMemories(String rendered) {
        return new ChatContext(today, accountName, profileLine, rendered);
    }

    /** 换画像。 */
    public ChatContext withProfile(String line) {
        return new ChatContext(today, accountName, line, memories);
    }

    /** 便捷：把一个记忆条目列表渲染成注入块（没有就返回空串）。 */
    public static String renderMemories(List<String> lines) {
        if (lines == null || lines.isEmpty()) return "";
        var sb = new StringBuilder();
        for (String l : lines) {
            if (l == null || l.isBlank()) continue;
            sb.append("- ").append(l.strip()).append('\n');
        }
        return sb.toString();
    }
}
