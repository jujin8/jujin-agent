package com.jujin.agent.assess.core;

import java.util.List;

/**
 * 只读的分析师名册契约。
 *
 * <p>消费者（QualityGuard、ManagerPrompt 等）只需要"有哪些分析师"，不需要知道
 * 角色目录的存储方式。{@link RoleCatalog} 通过组合提供一个实现，而不是让名册
 * 继承目录。
 */
@FunctionalInterface
public interface AnalystRoster {
    List<RoleSpec> analysts();
}
