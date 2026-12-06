package com.jujin.agent.market.source;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 取数路由策略 —— 同一个 topic 有多个源时，"用哪个"是一道显式选择题。
 *
 * <h2>四种策略</h2>
 * <ul>
 *   <li>{@link #QUALITY}：并行取所有可用源，按 credibility 合并（现有 MERGE，默认行为）。
 *       **不代表"数据一定更好"**，只是多源合并、少漏数据。</li>
 *   <li>{@link #SPEED}：按最近一次实测延迟升序串行尝试，首个非空即返回；未知延迟排后。</li>
 *   <li>{@link #COST}：按成本档位（FREE &lt; FREE_TIER &lt; PAID），再按
 *       本地缓存/派生/实时，再按注册顺序。</li>
 *   <li>{@link #LOCAL_FIRST}：先本地缓存/派生，再实时；同档内按成本档位、注册顺序。</li>
 * </ul>
 *
 * <p>不可用（{@code isEnabled=false}）与熔断（连续失败 3 次）的源在任何策略下都不参与路由。
 *
 * <p>当前只作用于 quote（行情 K 线）刷新；其他数据集仍是既有链路。
 */
public enum SourceRouteProfile {
    QUALITY,
    SPEED,
    COST,
    LOCAL_FIRST;

    /** 线上名称（小写，HTTP/工具参数用它）。 */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 允许值列表（小写）。 */
    public static List<String> names() {
        return Arrays.stream(values()).map(SourceRouteProfile::wireName).toList();
    }

    /**
     * 解析 profile 参数：大小写不敏感，空/null → {@link #QUALITY}。
     *
     * @throws IllegalArgumentException 未知值（消息里带允许列表）
     */
    public static SourceRouteProfile parse(String raw) {
        if (raw == null || raw.isBlank()) return QUALITY;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        for (var p : values()) {
            if (p.wireName().equals(s)) return p;
        }
        throw new IllegalArgumentException("未知 profile: " + raw + "。允许值: " + String.join(", ", names()));
    }

    /** null 安全：null → QUALITY。 */
    public static SourceRouteProfile orDefault(SourceRouteProfile profile) {
        return profile == null ? QUALITY : profile;
    }

    /** 是否走并行合并（MERGE）。 */
    public boolean isMerge() {
        return this == QUALITY;
    }
}
