package com.jujin.agent.storage.model;

import com.jujin.agent.storage.model.SectorEntry;

import com.jujin.agent.storage.model.SectorDay;

/**
 * 一条板块条目（名称/涨跌幅/成分数/领涨股）。
 *
 * <p>与 {@link SectorDay} 一起从 {@code SectorCache} 的嵌套 record 提升为值类型：
 * 它们是"板块快照长什么样"，不是"怎么存它"。
 */
public record SectorEntry(String name, double changePct, int stockCount, String leader) {}
