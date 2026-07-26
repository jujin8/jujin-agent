package com.jujin.agent.backtest;

import java.util.List;
import java.util.function.Function;

/**
 * 板块标签解析器 — 给定股票代码返回其所属的概念/行业标签列表。
 *
 * <p>替换 {@link MarketSnapshot} 中原生的 {@link Function Function&lt;String, List&lt;String&gt;&gt;}，
 * 提供更清晰的类型语义和默认实现。
 */
@FunctionalInterface
public interface SectorResolver {

    /** 获取指定股票的概念标签列表。空列表 = 无标签。 */
    List<String> tagsOf(String code);

    /** 从 lambda/method reference 构造。 */
    static SectorResolver of(Function<String, List<String>> fn) {
        return fn::apply;
    }

    /** 始终返回空列表的退化实现。 */
    static SectorResolver empty() {
        return code -> List.of();
    }
}
