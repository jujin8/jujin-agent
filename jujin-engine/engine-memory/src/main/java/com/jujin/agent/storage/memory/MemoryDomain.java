package com.jujin.agent.storage.memory;

/**
 * 一处**落盘状态**的登记：它是什么、属于谁、住在哪、留多久、有没有已知的归属问题。
 *
 * <p>这是"作用域"的唯一记账单位：新增一处状态时，必须在这里给它一条（或明确它走
 * {@link MemoryCatalog} 之外的路径并说明原因），否则 {@code MemoryCatalogTest} 会红。
 */
public record MemoryDomain(
    /** 人读标识（{@code diagnosis.memory}）。 */
    String name,
    /** 归属范围。 */
    MemoryScope scope,
    /** 物理位置（相对私有根的路径，或 {@code accounts/{id}/…} 这样的模式）。 */
    String path,
    /** 谁写它（模块名）—— 排查"谁把这行写脏了"的第一跳。 */
    String owner,
    /** 保留口径：什么时候会被删/覆盖。空串表示没有自动清理。 */
    String retention,
    /**
     * 已知的归属问题（{@code null} = 没有）。
     *
     * <p>这一栏存在的意义：作用域写下的是**应该**，不是现状。两者不一致时**如实登记**，
     * 而不是把 scope 改成现状（那会让分类失去意义）。修好之后把这一栏清空。
     */
    String risk
) {

    public MemoryDomain {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("MemoryDomain 缺名字");
        if (scope == null) throw new IllegalArgumentException(name + " 缺 scope");
        if (path == null || path.isBlank()) throw new IllegalArgumentException(name + " 缺 path");
        if (owner == null || owner.isBlank()) throw new IllegalArgumentException(name + " 缺 owner");
        if (retention == null) retention = "";
    }

    /** 有没有已知的归属问题。 */
    public boolean hasRisk() {
        return risk != null && !risk.isBlank();
    }
}
