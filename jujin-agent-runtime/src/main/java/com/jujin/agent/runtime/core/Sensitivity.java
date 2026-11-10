package com.jujin.agent.runtime.core;

/**
 * 副作用等级 —— 回答"**这个动作要不要人点头**"，与 {@link CostTier}（花多少钱）正交。
 *
 * <p><b>为什么必须有它</b>：`get_quote` 和 `save_report` 在模型眼里一样 —— 都是"调个工具"。
 * 但对用户来说，一个只是查数，另一个在**磁盘上留下文件**。没有机器可读的标记，
 * 审批就只能靠"根据工具名猜"，而猜错的代价是不可逆的。
 *
 * <p><b>三级的判据是"能否撤销"</b>，不是"重不重要"：
 * <ul>
 *   <li>{@link #READ} —— 只读。错了重查一次即可</li>
 *   <li>{@link #NETWORK} —— 把请求发到本机之外。**发出去就收不回**（对方已看到查询内容），且依赖外部可用性</li>
 *   <li>{@link #WRITE} —— 改动本地持久状态。错了要人去修</li>
 * </ul>
 *
 * <p><b>成本不在这里</b>：`deep_diagnosis(full)` 烧 27 次 LLM 调用，但它是 READ ——
 * 它不改任何状态。花多少钱看 {@link CostTier}。两个维度混在一起会导致
 * "贵的只读工具被要求审批，而便宜的写盘工具被放行"，那正好是反的。
 */
public enum Sensitivity {

    /** 只读：查行情、搜新闻、读文件、算组合风险、生成报告草稿（仅在内存）。 */
    READ,

    /** 外发网络请求：抓网页、外部搜索。发出即不可撤回。 */
    NETWORK,

    /** 写本地持久状态：改自选、存档报告。 */
    WRITE;

    public boolean isReadOnly() {
        return this == READ;
    }

    /** 是否需要人工确认（READ 不需要，其余按策略）。 */
    public boolean mayNeedApproval() {
        return this != READ;
    }
}
