package com.jujin.agent.quant.strategy;

import java.util.List;

/**
 * 策略门控上下文 — 评分基座在调用 {@link StrategyPlugin#gate} 前准备好的只读数据。
 *
 * <p>当前仅含基本面 JSONL 行（VALUE 质量/规模闸门、MOMENTUM 轻量闸门使用）；
 * 未来策略需要更多上下文（元信息、板块热度等）在此扩展，基座负责填充。
 *
 * @param fundLines 预查询的财务数据行（reportDate 升序），null/空表示无数据
 */
public record GateContext(List<String> fundLines) {

    public static final GateContext EMPTY = new GateContext(null);
}