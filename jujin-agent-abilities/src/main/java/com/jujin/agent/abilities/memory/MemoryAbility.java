package com.jujin.agent.abilities.memory;

import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.memory.AgentMemoryPort;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.MemoryEntryScope;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 长期记忆 —— **"你是谁、你在意什么、我们下过什么结论"**。
 *
 * <h2>为什么这是一个能力，而不是塞进画像</h2>
 * 画像（{@code ProfileAbility}）是**结构化字段**：风险承受、期限、风格、资金。
 * 那是问卷式的、有限的、要用户回答的。记忆是**开放文本**：用户随口说的
 * "我不碰 ST""上次说好 20 日线破了就走"—— 塞不进枚举，但下次必须想起来。
 * 两者主体相同、形状不同，混在一起会让画像变成一锅 JSON。
 *
 * <h2>写操作要审批</h2>
 * {@code memory_write} / {@code memory_forget} 声明为 {@link Sensitivity#WRITE}：
 * 记忆会被注入**之后每一轮**的提示词，写错一条比答错一句影响更长
 * （"用户偏好满仓"这条错记忆会污染所有后续建议）。
 * 默认策略是全放行（本地单用户），但接无人值守/多人时必须收紧 —— 声明正确，策略才有得选。
 *
 * <h2>为什么允许模型自己写</h2>
 * 只在"用户明确要求记住"和"用户陈述了稳定偏好"时写，这条判据写在工具说明里。
 * 不给自动写入（回合末抽取另有 {@code MemoryExtractor}，且它受独立开关控制）：
 * 让模型在对话中途随手记东西，很快会变成一坨自我总结。
 */
public final class MemoryAbility implements Ability {

    private final AgentMemoryPort store;
    /**
     * 行情目录（可空）：把"茅台"补成 600519，让用户怎么称呼都能对上记忆。
     *
     * <p>目录为空时退回 {@link com.jujin.agent.market.client.TickerResolver} 的种子表，且**不触发下载** ——
     * 一次记忆检索不该卡在一次网络抓取上。
     */
    private final StockInfoIndex index;
    private volatile EntityLinker linker;
    /** 语义补漏（默认关闭，见 {@link MemoryReranker} 类注释里的实测数字）。 */
    private final MemoryReranker reranker;

    /** 词法命中不超过这个数才考虑补漏（5 条以上召回已经够）。 */
    static final int RERANK_MAX_HITS = 4;
    /** 候选池大小。 */
    static final int RERANK_CANDIDATES = 20;

    /** 测试/离线装配：只有种子表。 */
    public MemoryAbility(AgentMemoryPort store) {
        this(store, (StockInfoIndex) null, null);
    }

    /** 测试/离线装配：种子表 + 可空补漏器。 */
    public MemoryAbility(AgentMemoryPort store, StockInfoIndex index) {
        this(store, index, null);
    }

    @Inject
    public MemoryAbility(AgentMemoryPort store, StockInfoIndex index, MemoryReranker reranker) {
        this.store = store;
        this.index = index;
        this.linker = EntityLinker.from(index);
        this.reranker = reranker;
    }

    /** 测试用：直接注入一份实体目录。 */
    MemoryAbility(AgentMemoryPort store, EntityLinker linker) {
        this(store, linker, null);
    }

    /** 测试用：实体目录 + 补漏器。 */
    MemoryAbility(AgentMemoryPort store, EntityLinker linker, MemoryReranker reranker) {
        this.store = store;
        this.index = null;
        this.linker = linker == null ? EntityLinker.of(List.<EntityLinker.Stock>of()) : linker;
        this.reranker = reranker;
    }

    @Override public String id() { return "memory"; }
    @Override public String name() { return "长期记忆"; }
    @Override public String description() {
        return "跨会话记住用户本人：投资偏好、长期约束、既有决策。";
    }
    @Override public String whenToUse() {
        return "用户说「记住 / 以后都 / 我一向 / 别再」时，或需要回忆他之前说过什么时";
    }

    @Override
    public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(search(ctx), read(ctx), write(ctx), forget(ctx));
    }

    /**
     * 目录后来加载了（例如用户先搜过股票）就重建；否则一直用种子表。
     *
     * <p>不在这里调 {@code ensureLoaded()}：那会触发一次全市场抓取，把记忆检索拖成网络操作。
     */
    private EntityLinker linker() {
        var l = linker;
        if (index != null && index.size() > l.universeSize()) {
            l = EntityLinker.from(index);
            linker = l;
        }
        return l;
    }

    private Tool search(AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "memory_search"; }
            @Override public String description() {
                return "在**跨会话长期记忆**里检索：用户说过的偏好、约束、既有决策。\n"
                    + "\n**用途**：用户问「我之前说过什么 / 你还记得吗」，或做建议前需要知道他的约束"
                    + "（比如他说过不碰 ST、只做中线）。\n"
                    + "**与 doc_search 的区别**：doc_search 搜文档，这个搜**关于用户自己的记忆**。";
            }
            @Override public String whenToUse() {
                return "需要回忆用户偏好/约束/既有决定时；给建议前确认「他有没有说过不要这个」";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "query", Map.of("type", "string",
                        "description", "关键词，如「高股息」「止损」「ST」；留空返回最近的记忆"),
                    "limit", Map.of("type", "integer",
                        "description", "最多返回几条，默认 8"),
                    "scope", Map.of("type", "string",
                        "description", "可选：account / portfolio / symbol / session；不传搜全部"),
                    "symbol", Map.of("type", "string",
                        "description", "可选：只搜某只票的 symbol 记忆，如 600519")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                String query = args.get("query") == null ? "" : String.valueOf(args.get("query"));
                int limit = intArg(args.get("limit"), 8);
                Object rawScope = args.get("scope");
                if (rawScope != null && !String.valueOf(rawScope).isBlank()
                    && scopeArg(rawScope) == null) {
                    return "scope 只支持 account / portfolio / symbol / session。";
                }
                MemoryEntryScope scope = scopeArg(rawScope);
                String symbol = args.get("symbol") == null ? "" : String.valueOf(args.get("symbol")).strip();
                // 实体链接："茅台" → 补 600519；通用后缀（银行/集团/时代）有歧义不补
                var expanded = linker().expand(query);
                var hits = store.search(actx.accountId(), expanded, limit, scope, symbol);
                // 语义补漏：只在"词法命中了一些、但不够"时追加 1 条；不替换、不重排
                if (reranker != null && reranker.enabled()
                    && MemoryReranker.isConstraintQuery(query)
                    && !hits.isEmpty() && hits.size() <= RERANK_MAX_HITS && hits.size() < limit) {
                    var candidates = store.rerankCandidates(
                        actx.accountId(), expanded, RERANK_CANDIDATES);
                    var extra = reranker.suggest(query, hits, candidates);
                    if (!extra.isEmpty()) {
                        var merged = new ArrayList<>(hits);
                        for (var e : extra) {
                            if (merged.size() >= limit) break;
                            boolean seen = merged.stream().anyMatch(m -> m.id().equals(e.id()));
                            if (!seen) merged.add(e);
                        }
                        hits = merged;
                    }
                }
                if (hits.isEmpty()) {
                    return store.isEmpty(actx.accountId())
                        ? "还没有任何长期记忆。用户明确说「记住」时用 memory_write 写入。"
                        : "没有匹配「" + query + "」的记忆。可以换个关键词，或先问用户。";
                }
                var sb = new StringBuilder("匹配 ").append(hits.size()).append(" 条记忆：\n");
                for (var e : hits) {
                    sb.append("- [").append(AgentMemoryStore.kindLabel(e.kind()))
                        .append("|").append(e.scope());
                    if (!e.symbol().isBlank()) sb.append(" ").append(e.symbol());
                    sb.append("] ").append(e.text())
                        .append("（id ").append(e.id())
                        .append("，更新于 ").append(e.updatedAt());
                    if (!e.expiresAt().isBlank()) sb.append("，过期于 ").append(e.expiresAt());
                    sb.append("）\n");
                }
                sb.append("\n共 ").append(store.count(actx.accountId())).append(" 条长期记忆。");
                return sb.toString();
            }
        };
    }

    private Tool read(AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "memory_read"; }
            @Override public String description() {
                return "按 id 读取一条长期记忆的完整正文与来源/时效。"
                    + "索引里只有截断摘要，摘要不足时用它；过期条目会标注但不会自动重新注入。";
            }
            @Override public String whenToUse() {
                return "记忆索引里的摘要不够（需要原文/完整约束）时；先用 memory_search 找 id";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "id", Map.of("type", "string", "description", "记忆 id，形如 m-1a2b3c4d")),
                    "required", List.of("id"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                String id = args.get("id") == null ? "" : String.valueOf(args.get("id")).strip();
                if (id.isEmpty()) return ToolResult.failed("缺少 id。");
                var found = store.find(actx.accountId(), id);
                if (found.isEmpty()) return ToolResult.failed("没有找到 id 为 " + id + " 的记忆。");
                var e = found.get();
                var sb = new StringBuilder();
                sb.append("id: ").append(e.id()).append("\n")
                  .append("kind: ").append(e.kind()).append("\n")
                  .append("scope: ").append(e.scope());
                if (!e.symbol().isBlank()) sb.append(" ").append(e.symbol());
                sb.append("\n来源: ").append(e.source())
                  .append("\n观察时间: ").append(e.observedAt().isBlank() ? "未知" : e.observedAt());
                if (!e.expiresAt().isBlank()) {
                    sb.append("\n过期时间: ").append(e.expiresAt());
                    if (e.expired(java.time.Instant.now())) sb.append("（已过期，不再自动注入）");
                }
                sb.append("\n更新于: ").append(e.updatedAt())
                  .append("\n\n").append(e.text());
                return ToolResult.ok(sb.toString());
            }
        };
    }

    private Tool write(AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "memory_write"; }
            @Override public String description() {
                return "写入一条**跨会话长期记忆**（会写本地文件，且注入之后每一轮对话）。\n"
                    + "\n**什么时候写**：用户明确说「记住」；或用户陈述了**稳定的**投资偏好与约束"
                    + "（投资期限、风险偏好、禁买清单、止损纪律、常用策略）。\n"
                    + "**什么时候不写**：一次性的行情数字、临时情绪、对某只票的短期看法 —— 那些会过期。\n"
                    + "**一条只写一件事**，写成陈述句（「用户不做短线，持仓周期 1–3 个月」），不要写对话摘要。\n"
                    + "**涉及个股时同时写名称与 6 位代码**（「贵州茅台（600519）」）—— 检索是字面匹配，"
                    + "只写名称或只写代码，另一半说法就查不到。";
            }
            @Override public String whenToUse() {
                return "用户说「记住 / 以后都这样」时，或陈述了长期偏好与硬约束时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object",
                    "properties", Map.of(
                        "text", Map.of("type", "string",
                            "description", "一句话，陈述句，不超过 120 字"),
                        "kind", Map.of("type", "string",
                            "description", "种类：preference（偏好）/ fact（事实）/ decision（决策）/ note（记录）"),
                        "scope", Map.of("type", "string",
                            "description", "归属：account（默认）/ portfolio / symbol / session"),
                        "symbol", Map.of("type", "string",
                            "description", "scope=symbol 时必填的标的代码，如 600519"),
                        "ttl_days", Map.of("type", "integer",
                            "description", "可选时效：多少天后过期（1–3650）；不传=不过期")),
                    "required", List.of("text"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String text = args.get("text") == null ? "" : String.valueOf(args.get("text"));
                if (text.isBlank()) {
                    return ToolResult.failed("没有写入：正文不能为空。");
                }
                String kind = args.get("kind") == null ? AgentMemoryStore.KIND_NOTE
                    : String.valueOf(args.get("kind"));
                String rawScope = args.get("scope") == null ? "account"
                    : String.valueOf(args.get("scope")).strip();
                if (!rawScope.equalsIgnoreCase("account") && !rawScope.equalsIgnoreCase("portfolio")
                    && !rawScope.equalsIgnoreCase("symbol") && !rawScope.equalsIgnoreCase("session")) {
                    return ToolResult.failed("scope 只支持 account / portfolio / symbol / session。");
                }
                MemoryEntryScope scope = MemoryEntryScope.from(rawScope);
                String symbol = args.get("symbol") == null ? ""
                    : String.valueOf(args.get("symbol")).strip();
                if (scope == MemoryEntryScope.SYMBOL && symbol.isBlank()) {
                    return ToolResult.failed("scope=symbol 时必须提供 symbol（如 600519）。");
                }
                int ttlDays = intArg(args.get("ttl_days"), 0);
                if (ttlDays < 0 || ttlDays > 3650) {
                    return ToolResult.failed("ttl_days 必须在 0–3650 之间（0 = 不过期）。");
                }
                String now = java.time.Instant.now().toString();
                String expires = ttlDays == 0 ? ""
                    : java.time.Instant.now().plus(ttlDays, java.time.temporal.ChronoUnit.DAYS).toString();
                var saved = store.remember(actx.accountId(), kind, text, "tool",
                    scope, symbol, now, expires);
                if (saved == null) {
                    // 内容完全相同 → 目标状态已成立，是幂等成功，不是失败
                    return ToolResult.ok("没有写入：这条记忆已经存在（完全相同的内容只存一次）。");
                }
                return ToolResult.ok("已记住（id " + saved.id() + "，共 "
                    + store.count(actx.accountId()) + " 条）：" + saved.text());
            }
        };
    }

    private Tool forget(AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "memory_forget"; }
            @Override public String description() {
                return "删除一条长期记忆（用户说「忘掉那个 / 那条不对」时用）。\n"
                    + "id 必须来自 memory_search 的结果，不要自己编。";
            }
            @Override public String whenToUse() { return "用户要求删除或更正某条记忆时"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object",
                    "properties", Map.of("id", Map.of("type", "string",
                        "description", "记忆 id，形如 m-1a2b3c4d")),
                    "required", List.of("id"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String id = args.get("id") == null ? "" : String.valueOf(args.get("id")).strip();
                if (id.isEmpty()) {
                    return ToolResult.failed("没有删除：缺少 id（先用 memory_search 查）。");
                }
                if (store.forget(actx.accountId(), id)) {
                    return ToolResult.ok("已删除记忆 " + id + "，还剩 "
                        + store.count(actx.accountId()) + " 条。");
                }
                return ToolResult.failed("没有找到 id 为 " + id + " 的记忆。先用 memory_search 确认 id。");
            }
        };
    }

    private static MemoryEntryScope scopeArg(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) return null;
        String s = String.valueOf(raw).strip();
        if (!s.equalsIgnoreCase("account") && !s.equalsIgnoreCase("portfolio")
            && !s.equalsIgnoreCase("symbol") && !s.equalsIgnoreCase("session")) {
            return null;
        }
        return MemoryEntryScope.from(s);
    }

    private static int intArg(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        if (v == null) return fallback;
        try {
            return Integer.parseInt(String.valueOf(v).strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
