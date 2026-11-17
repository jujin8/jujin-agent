package com.jujin.agent.assess.core;

/** 角色在 Agent 模式中的可访问性。 */
public enum AgentAccess {
    /** 只能由 DAG 编排使用，Agent PM 不能点名。 */
    NONE,
    /** Agent PM 可以用 run_analyst / ask_analyst 咨询。 */
    CONSULT
}
