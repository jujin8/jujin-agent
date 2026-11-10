package com.jujin.agent.runtime.core;

/**
 * 成本档位 —— agent 编排的**分层收敛**依据（FREE → CHEAP → HEAVY）。
 *
 * <p>为什么需要分类：12 个 harness 里只有 3 个调 LLM。若 agent 对每个问题都跑最贵的
 * 那个（full 诊断 27 次 LLM 调用、2–5 分钟），成本与延迟都不可接受；正确用法是先用
 * 免费的把范围收敛到少数候选，再对重点标的升级。这个枚举就是那句原则的可执行形式。
 *
 * <p>顺序有意义：{@link #FREE} &lt; {@link #CHEAP} &lt; {@link #HEAVY}，
 * 编排可直接比较档位实现"不超过预算"的约束。
 */
public enum CostTier {

    /** 纯计算/IO：不调 LLM（行情、评分、组合风险、账本统计）。 */
    FREE(0),

    /** 少量 LLM：小 DAG 或单次摘要（持仓体检、画像引导）。 */
    CHEAP(1),

    /** 大量 LLM：完整诊断 / 回测回放（数十次调用，分钟级）。 */
    HEAVY(2);

    private final int rank;

    CostTier(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    /** 是否不超过给定档位（编排预算判断）。 */
    public boolean within(CostTier budget) {
        return rank <= budget.rank;
    }

    public boolean isFree() {
        return this == FREE;
    }
}
