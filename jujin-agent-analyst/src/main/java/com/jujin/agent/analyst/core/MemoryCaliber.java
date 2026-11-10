package com.jujin.agent.analyst.core;

import java.util.Locale;

/**
 * **记忆口径** —— 回答"这条历史反思还能不能当参考"。
 *
 * <h2>为什么需要它（借 cindy 的 stale 思路，判据换掉）</h2>
 * cindy 的知识文件用 `last_synced_commit` 判过期：代码变了 → 知识过期。
 * jujin 的"版本"不是 git commit，而是**让历史收益/超额失去可比性的那些口径**：
 * <ul>
 *   <li><b>结算语义</b>：收益/超额怎么算（复权、基准、费用）—— 改一次，旧反思的可比性就没了</li>
 *   <li><b>风格画像</b>：持仓周期、单票上限、止损容忍 —— 同一只票在"风格已改"的今天，
 *       旧判断的成立条件已经不在了</li>
 * </ul>
 *
 * <h2>为什么是**派生**而不是存一个 `stale` 布尔</h2>
 * cindy 必须存（知识文件在 CI 里生成，写时刻就是判断时刻）。
 * jujin 没有任何写入时刻能知道"将来会不会改口径" —— 所以我存的是
 * **当时的指纹**（`caliber`），判断在读取时做：`entry.caliber != current(style)` 即为 stale。
 *
 * <p>好处：改口径后**立刻**全部生效，不需要跑迁移脚本改写历史文件；
 * 也不会出现"标了 stale 但口径又改回来了"这种脏状态（派生天然自愈）。
 */
public final class MemoryCaliber {

    /**
     * 结算语义版本 —— **改了收益/超额的计算方式就要 +1**。
     *
     * <p>这条只能靠人：机器看不出"我们换了基准指数"。所以它是一个显式版本号，
     * 而不是从代码里猜出来的指纹。改它的地方应当同时写进 CHANGELOG。
     */
    public static final int SETTLEMENT_VERSION = 1;

    private MemoryCaliber() {}

    /**
     * 当前口径指纹（同一份输入必得同一串，可比较、可解释）。
     *
     * @param style 投资风格 id；null/未知 → 用 `default`
     */
    public static String current(String style) {
        var p = InvestStyleProfile.of(style);
        return "v" + SETTLEMENT_VERSION
            + "|" + (p == null ? "default" : p.id())
            + "|h=" + (p == null || p.time() == null ? "?" : p.time().defaultHorizon())
            + "|pos=" + (p == null || p.risk() == null ? "?" : p.risk().maxPositionPct())
            + "|sl=" + (p == null || p.risk() == null ? "?" : p.risk().stopLossTolerancePct());
    }

    /**
     * 这条记忆是否因口径变化而失效。
     *
     * @param entryCaliber 写入时记下的指纹；**空串表示未标注**（旧数据）
     * @return 空串 = 未失效；否则是人读的失效原因
     */
    public static String staleReason(String entryCaliber, String style) {
        // 旧条目没有口径标记 → 无法证明变过。按"宁可多留"处理：
        // 与坏日期同一原则 —— 不能因为缺字段就把历史经验全判死。
        if (entryCaliber == null || entryCaliber.isBlank()) return "";
        String cur = current(style);
        if (entryCaliber.equals(cur)) return "";
        return "口径已变（" + brief(entryCaliber) + " → " + brief(cur) + "），历史收益不可直接对比";
    }

    /** 指纹压短，进 prompt 用（完整串太长且对模型没信息量）。 */
    private static String brief(String caliber) {
        // v1|value|h=120d|pos=30|sl=15 → "v1/value"
        String[] parts = caliber.split("\\|");
        if (parts.length < 2) return caliber;
        return parts[0] + "/" + parts[1];
    }

    /** 风格 id 归一（供比较与日志）。 */
    static String normaliseStyle(String style) {
        return style == null || style.isBlank() ? "value"
            : style.strip().toLowerCase(Locale.ROOT);
    }
}
