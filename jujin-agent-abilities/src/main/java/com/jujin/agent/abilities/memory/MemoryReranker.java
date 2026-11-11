package com.jujin.agent.abilities.memory;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.AgentMemoryStore.Entry;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 记忆检索的**语义补漏**（rerank 的保守版）。
 *
 * <h2>为什么不是"把 top-20 重排一遍"</h2>
 * 词法检索的失败有两种：**排错**与**漏掉**。这个项目的标注集上，排错很少（IDF + 相对阈值
 * 之后 P@5 已经 0.83），真正剩下的是"换个说法就查不到"——"止损怎么执行"找不到
 * "20 日线跌破就减半"。重排解决不了漏掉；补漏可以。
 *
 * <p>所以这里只做一件事：在词法**已经命中一些（1–4 条）**、但数量不足时，让快档模型从候选池里
 * 找出「关键词没命中、语义上确实能回答」的 1 条。**只追加，不替换、不排序** ——
 * 这样词法已有的召回永远不会被模型丢掉。
 *
 * <h2>只补 decision，默认关闭</h2>
 *
 * <p>24 条标注集 / 15 个查询（mimo）的实测：
 *
 * <pre>
 * 方案                         R@5    P@5
 * 纯词法（含实体链接）         0.96   0.83
 * 补漏 preference+decision     1.00   0.73
 * 补漏只 decision（当前）      0.98   0.76
 * 触发收紧到 ≤2                0.96   0.75
 * </pre>
 *
 * <p>为什么默认关：
 * <ol>
 *   <li><b>错误记忆比漏记忆贵</b>：多出来的一条会被模型当成"你说过"引用；
 *       漏召回的表现是"没查到"，可纠正。</li>
 *   <li><b>边际收益太小</b>：R 只从 0.96 到 0.98，P 从 0.83 掉到 0.76；
 *       就为救回"止损 → 跌破就减半"一条，几乎每个触发查询都多一条噪声。</li>
 *   <li><b>成本与非确定性</b>：命中 1–4 条的搜索多一次快档模型调用（在工具关键路径上），
 *       同一查询两次可能补不同条目。</li>
 * </ol>
 *
 * <p><b>什么条件下重新评估</b>：
 * <ul>
 *   <li>换到**真实记忆语料**（几百条、decision 数量足够）重跑同一套标注；
 *       现在只有 24 条合成语料、1 条 decision，数字是回归夹具，不是基准；</li>
 *   <li>候选/触发策略变了（例如只在约束类查询上触发、decision 抽取质量提升）；</li>
 *   <li>评测门槛：开启后 **P@5 ≥ 0.80 且 R@5 > 0.96**，才考虑默认开；
 *       如果产品明确选"已定规则绝不漏优先于噪声"，那就显式打开，不要改默认。</li>
 * </ul>
 *
 * <h2>三条硬约束</h2>
 * <ul>
 *   <li>词法一条都没命中时**不调用**（没有证据的"语义补漏"就是让模型联想）；</li>
 *   <li>最多追加 {@value #MAX_EXTRA} 条，且必须不在词法结果里；</li>
 *   <li>任何失败（超时/坏 JSON/越界）都退回词法结果，不抛异常。</li>
 * </ul>
 */
public final class MemoryReranker {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryReranker.class);

    /** 最多追加几条（多了就是拿噪声换召回，见类注释的实测数字）。 */
    public static final int MAX_EXTRA = 1;

    private static final String SYSTEM = """
        你是记忆检索的补漏器。给你一个用户查询、候选决策（用户已经定下的规则）、
        以及关键词检索已经命中的条目。
        只找出「关键词没命中、但语义上确实能回答这个查询」的决策，最多 1 条。
        判断标准是**能直接回答**，不是话题相关；候选里可能没有答案，没有就返回空。
        只输出 JSON：{"ids":[...]}（编号从 1 开始，最多 1 个）。
        """;

    private final LlmClient llm;
    private final boolean enabled;

    @Inject
    public MemoryReranker(LlmClient llm,
                          @Symbol("${agent.memory.rerank:false}") boolean enabled) {
        this.llm = llm;
        this.enabled = enabled;
    }

    /** 测试用：直接指定开关。 */
    MemoryReranker(LlmClient llm, boolean enabled, boolean testOnly) {
        this(llm, enabled);
    }

    public boolean enabled() {
        return enabled && llm != null;
    }

    /**
     * 从候选池里挑 1 条词法漏掉的语义相关记忆。
     *
     * @param query      用户原查询（不是实体链接后的）
     * @param lexical    词法检索结果（作为"已命中"上下文，且不能重复返回）
     * @param candidates 候选池（{@code AgentMemoryStore.rerankCandidates}）
     * @return 最多 1 条；没有/失败/关闭时返回空列表
     */
    public List<Entry> suggest(String query, List<Entry> lexical, List<Entry> candidates) {
        if (!enabled() || query == null || query.isBlank()
            || lexical == null || lexical.isEmpty()
            || candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        var known = new LinkedHashSet<String>();
        if (lexical != null) {
            for (var e : lexical) known.add(e.id());
        }
        var fresh = new ArrayList<Entry>();
        var numbered = new StringBuilder();
        for (var e : candidates) {
            if (e == null || known.contains(e.id())) continue;
            fresh.add(e);
            numbered.append(fresh.size()).append(". ").append(e.text()).append('\n');
        }
        if (fresh.isEmpty()) return List.of();

        var hitLines = new StringBuilder();
        if (lexical != null) {
            for (var e : lexical) {
                if (hitLines.length() > 0) hitLines.append("；");
                hitLines.append(e.text());
            }
        }
        String user = "用户查询：" + query + "\n\n候选决策（用户已经定下的规则）：\n" + numbered
            + "\n关键词已命中（不用再选）：" + (hitLines.isEmpty() ? "无" : hitLines);

        try {
            JsonObject resp = llm.chatStructured(SYSTEM, user);
            if (resp == null) return List.of();
            JsonArray arr = resp.getArray("ids");
            if (arr == null) return List.of();
            for (int i = 0; i < arr.size(); i++) {
                Integer n = arr.getInt(i);
                if (n == null || n < 1 || n > fresh.size()) continue;
                var pick = fresh.get(n - 1);
                // 防御：候选池已经只收 decision，这里再挡一次，避免上游改坏后补进偏好/事实
                if (!AgentMemoryStore.KIND_DECISION.equals(pick.kind())) continue;
                LOG.debug("[memory] 语义补漏（{}）：{}", query, pick.text());
                return List.of(pick);
            }
            return List.of();
        } catch (Exception e) {
            // 补漏是增强项：失败只留痕，检索结果照旧
            LOG.debug("[memory] 语义补漏失败（保留词法结果）: {}", e.getMessage());
            return List.of();
        }
    }
}
