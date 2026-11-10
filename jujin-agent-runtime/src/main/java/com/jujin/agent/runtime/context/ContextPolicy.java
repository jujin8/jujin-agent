package com.jujin.agent.runtime.context;

/**
 * 轮内上下文预算与降级力度。
 *
 * <h2>为什么是"两个数取小"</h2>
 * 窗口只决定"能不能塞进去"，不决定"值不值得塞"。`AgentLoop` 每一轮都会把整个
 * transcript 再发一次，所以一轮对话的总输入 ≈ 轮数 × 平均上下文 —— 预算翻六倍，
 * 成本和首字延迟跟着翻六倍，而答案质量并不会因为多塞了十万 token 的旧 JSON 变好。
 *
 * <p>所以：{@code maxChars} 是**成本/质量驱动的主线**，窗口只作为**硬上限**
 * （见 {@link #forModel}）。想用满大窗口的人可以显式把 {@code maxChars} 调大。
 *
 * @param maxChars        单次请求的字符预算（≈ token 数，中文 1:1 量级）
 * @param foldToolChars   折叠后每条工具结果保留的字符数
 * @param keepRecentGroups 绝不动的最近"工具调用组"数（模型正在用的观察）
 */
public record ContextPolicy(int maxChars, int foldToolChars, int keepRecentGroups) {

    /** 默认：12 万字符，折叠后每条留 400 字，最近 2 组不动。 */
    public static final ContextPolicy DEFAULT = new ContextPolicy(120_000, 400, 2);

    /** 关掉压缩（调试/对照用）。 */
    public static final ContextPolicy OFF = new ContextPolicy(Integer.MAX_VALUE, 400, 2);

    public ContextPolicy {
        // 下限只防"明显写错的配置"（比如 0 或负数）；评测需要用短语料配小预算，
        // 所以放到 200，而不是 1000 —— 否则小语料永远触发不了压缩
        if (maxChars < 200) throw new IllegalArgumentException("maxChars 太小: " + maxChars);
        if (foldToolChars < 40) throw new IllegalArgumentException("foldToolChars 太小: " + foldToolChars);
        if (keepRecentGroups < 0) throw new IllegalArgumentException("keepRecentGroups 不能为负");
    }

    /**
     * 按模型能力推导实际预算：{@code min(配置预算, 窗口 × 比例 − 系统提示 − 输出预留)}。
     *
     * @param configuredChars 配置里的预算（成本/质量主线）
     * @param windowTokens    模型声明的上下文窗口（0 = 未知，按 128k 兜底）
     * @param outputTokens    本次请求的输出预留（max_tokens）
     * @param systemChars     系统提示字符数（它不在 transcript 里，但占窗口）
     */
    public static int resolveMaxChars(int configuredChars, long windowTokens,
                                      int outputTokens, int systemChars) {
        long window = windowTokens > 0 ? windowTokens : 128_000L;
        // 0.6：留出请求格式开销、工具 schema、以及"塞到 100% 反而更差"的余量
        long usable = (long) (window * 0.6) - Math.max(0, outputTokens) - Math.max(0, systemChars);
        if (usable < 1_000) usable = 1_000;   // 窗口声称很小时至少留一点，别算出负数
        return (int) Math.min(configuredChars, usable);
    }

    /** 换预算、保留其余力度参数。 */
    public ContextPolicy withMaxChars(int chars) {
        return new ContextPolicy(chars, foldToolChars, keepRecentGroups);
    }
}
