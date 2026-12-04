package com.jujin.agent.storage.port;

/**
 * 预计算数据的**维护动作**（清空 / 重建），与读端口 {@link FactorStorePort} 分开。
 *
 * <p>为什么不合进 `FactorStorePort`：读端口服务的是"用因子算分"的人（回测、评分），
 * 那里的语义是"取数"；这里是"删数"。把删数放进读端口，等于说"每个读因子的人
 * 也可能会清库"——接口形状会诱导出不该有的调用。
 *
 * <p>为什么它必须存在端口：这条路径此前是 HTTP 端点直接调 `PrecomputedFactorStore`
 * 的 `truncateAll()`，**既绕过了端口，也绕过了写闸**（其余所有写路径都过
 * {@code WriteGate}）。清库能成功，正说明写闸当时是空的。
 *
 * <p>实现必须：① 过写闸；② **只删行不删表** —— 建表权归 `db/schema/factor/*.sql`
 * 与迁移账本，DROP 之后账本认为已迁移过，不会重建（踩过）。
 */
public interface FactorMaintenancePort {

    /** 清空预计算因子 + 技术指标的行（保留表结构）。 */
    void truncateAll();

    /** 只清空技术指标的行（保留表结构，供独立重算）。 */
    void truncateTech();
}
