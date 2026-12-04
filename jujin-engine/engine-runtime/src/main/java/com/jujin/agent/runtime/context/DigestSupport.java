package com.jujin.agent.runtime.context;

import java.util.List;

/**
 * 跨轮摘要的**生成口**。
 *
 * <p>为什么放在 runtime 而不是 harness：实现要调模型，而调用模型的那一层（analyst）
 * 不能反向依赖 harness。放这里，两边都只依赖 runtime。
 * 而"会不会调模型"也决定了这一层的可测性 —— 测试用一句 lambda 就能验证
 * 摘要失败/空摘要/正常摘要三条路径，不必起 HTTP。
 */
@FunctionalInterface
public interface DigestSupport {

    /**
     * 生成新摘要。
     *
     * @param previousDigest 上一版摘要（可为 null）—— 摘要链必须滚动合并，不能每次重来
     * @param droppedTexts   本次将被丢掉的旧消息正文
     * @return 新摘要；{@code null} 表示生成失败（调用方保留旧摘要并降级为"丢旧"）
     */
    String summarize(String previousDigest, List<String> droppedTexts);
}
