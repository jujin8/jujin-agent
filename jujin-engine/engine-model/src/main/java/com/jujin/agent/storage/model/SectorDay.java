package com.jujin.agent.storage.model;

import java.time.LocalDate;
import java.util.List;
import com.jujin.agent.storage.model.SectorDay;
import com.jujin.agent.storage.model.SectorEntry;

/**
 * 一天的板块快照（日期 + 该日所有板块条目）。
 *
 * <p>2026-11-10 从 {@code SectorCache} 的嵌套 record 提升为独立值类型：
 * 它被板块读取端口 {@code SectorPort} 用作出参，而**端口不能引用实现类的嵌套类型**
 * （那会让契约面依赖实现面 —— 守卫会拦）。值类型属于 {@code model}。
 */
public record SectorDay(LocalDate date, List<SectorEntry> sectors) {}
