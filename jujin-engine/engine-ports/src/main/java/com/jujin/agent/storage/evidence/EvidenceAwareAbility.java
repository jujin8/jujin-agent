package com.jujin.agent.storage.evidence;

import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;

import java.util.List;

/**
 * 需要 run/轮级证据账本的能力。
 *
 * <p>{@code WebAbility} 的 web_search/web_fetch/doc_search 在账本里分配 E1/E2…
 * 同一轮内跨工具调用连续编号；没有账本时只能退化成每次 [E1]，引用会指错。
 * 能力层不能依赖 harness，所以由这个 storage 契约把"给我一个账本"暴露出来。
 */
public interface EvidenceAwareAbility {

    /** 用本轮证据账本生成工具（编号连续）。 */
    List<Tool> toolsFor(AbilityContext ctx, EvidenceLedger ledger);
}
