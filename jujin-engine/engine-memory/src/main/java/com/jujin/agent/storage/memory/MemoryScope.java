package com.jujin.agent.storage.memory;

/**
 * 状态的**归属范围** —— 回答"这份记忆该写到哪、谁能看见、活多久"。
 *
 * <h2>为什么需要这个枚举</h2>
 * 本项目此前有四套互不相通的"记忆"：一轮对话里的 {@code FlowContext}、会话事件流、
 * 账户私有数据、以及全局缓存。它们各自回答"存哪"，却没有一个地方回答
 * **"这个东西属于谁"** —— 于是同类状态被写进了不同范围且没人发现：
 * 账本按账户分区，而**诊断记忆是全局的**（A 账户的诊断会成为 B 账户的"上次经验"）。
 *
 * <p>判定标准只有一句：**换一个账户、换一台机器、重开一次，这份状态还应不应该存在？**
 * 答"应该、且属于某账户"→ {@link #ACCOUNT}；"应该、但与谁用无关"→ {@link #PUBLIC}；
 * "只在这次会话里"→ {@link #SESSION}；"只在这一轮里"→ {@link #TURN}；
 * "本机运行态，重启可重建"→ {@link #INSTANCE}。
 *
 * <h2>比目标结构多一个 INSTANCE</h2>
 * 目标结构（{@code docs/target-structure-2026-11-11.md}）写的是四个作用域少了一个：
 * {@code runtime/} 下的 run 记录、checkpoint、回填进度**既不属于账户，也不属于任何人** ——
 * 硬塞进 {@link #PUBLIC} 会让"公共知识"和"本机运行痕迹"混成一类（前者可以跨机共享，后者不行）。
 * 与其让分类撒谎，不如多加一个。
 */
public enum MemoryScope {

    /** 一轮内：只活在 {@code FlowContext} / ThreadLocal 里，轮结束即消失。 */
    TURN(false),

    /** 一次会话内：落盘但按会话收敛，跨会话不保证可见（如会话事件流）。 */
    SESSION(true),

    /** 跨会话、**属于某个账户**：别人看不见，换机器要跟着走。 */
    ACCOUNT(true),

    /** 本机运行态：重启可重建，多机之间不共享、也不该同步。 */
    INSTANCE(true),

    /** 全局共享：与谁在用无关（行情事实、站点配方、派生缓存）。 */
    PUBLIC(true);

    private final boolean persisted;

    MemoryScope(boolean persisted) {
        this.persisted = persisted;
    }

    /** 是否需要落盘（{@link #TURN} 只在内存里）。 */
    public boolean persisted() {
        return persisted;
    }

    /** 是否必须先知道"是谁"才能正确读写 —— 账户作用域的读写一律要带 accountId。 */
    public boolean requiresAccount() {
        return this == ACCOUNT;
    }
}
