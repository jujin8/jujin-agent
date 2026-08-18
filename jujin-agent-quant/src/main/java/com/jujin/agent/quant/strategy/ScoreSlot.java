package com.jujin.agent.quant.strategy;

/**
 * StockScore 综合分展示槽位 — 插件声明自己的评分填充到哪个维度列。
 *
 * <p>这是基座的展示协议（前端/CLI 依赖这四个字段），不是策略注册表；
 * 新增维度需要同时扩展 {@link com.jujin.agent.quant.StockScore}。
 */
public enum ScoreSlot {
    VALUE, MOMENTUM, GARP, AIGU
}