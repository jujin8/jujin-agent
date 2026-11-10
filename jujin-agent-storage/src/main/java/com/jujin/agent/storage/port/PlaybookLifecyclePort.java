package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.PlaybookEntry;

import java.util.List;

/**
 * 心法的**生命周期**（候选 → 验证 → 激活 → 退役），与读端口 {@link PlaybookPort} 分开。
 *
 * <p>为什么分开：读端口是给分析师用的（"把已激活的经验注入上下文"），它的注释写得很清楚 ——
 * **只暴露读**，因为让分析师写心法等于"自己给自己发奖状"。生命周期是另一批消费者
 * （`PlaybookGenerator` 生成候选、管理端点做验证/激活/退役），它们要的正是写。
 *
 * <p>2026-11-10 之前这两类消费者都直接注入 `PlaybookStore` 实现类：读端口只建了一半
 * （只有 `activeLines`），于是写的一侧根本没走端口。现在是两个形状各自完整的端口，
 * 同一个实现（{@code PlaybookStore}）同时满足两边。
 */
public interface PlaybookLifecyclePort {

    /** 写入一条候选（同一 (角色,切片+立场) 已存在则不写）。 */
    boolean createCandidate(String accountId, PlaybookEntry entry);

    /** 记录一次验证结果（样本外表现），决定它能不能被激活。 */
    void recordVerification(String accountId, String id, boolean pass, String note,
                            Integer holdoutSamples, Double holdoutHitRate);

    boolean activate(String accountId, String id);

    boolean retire(String accountId, String id, String reason);

    /** 按 id 取一条（管理视角）。 */
    PlaybookEntry get(String accountId, String id);

    /** 某账户下指定状态的条目（{@code status} 为 null 表示不限）。 */
    List<PlaybookEntry> list(String accountId, String status);
}
