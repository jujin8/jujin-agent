package com.jujin.agent.storage.memory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 记忆注入/摘要/索引的渲染器 —— 从 {@link AgentMemoryStore} 抽出的纯格式化逻辑。
 *
 * <p>这些逻辑只回答“这一轮该让模型看到什么”，不碰读写与并发；抽出来之后
 * "选哪些条目"（founding + 最新修正）和"怎么截断"可以被独立测试/评审。
 */
final class MemoryPromptRenderer {

    static final int DIGEST_ENTRIES = 12;
    static final int DIGEST_MAX_CHARS = 1_500;
    static final int INJECT_CORE_ENTRIES = 30;
    static final int INJECT_CORE_CHARS = 2_000;
    static final int INJECT_FOUNDING = 4;
    static final int INJECT_RECENT_ENTRIES = 6;
    static final int INJECT_RECENT_CHARS = 600;
    static final int INDEX_MAX_LINES = 18;
    static final int INDEX_LINE_CHARS = 80;
    static final int INDEX_MAX_CHARS = 1_600;

    private MemoryPromptRenderer() {}

    /** "最近 N 条"的摘要（没有记忆时返回空串）。 */
    static String digest(List<AgentMemoryStore.Entry> entries, int maxEntries, int maxChars) {
        int cap = maxEntries > 0 ? maxEntries : DIGEST_ENTRIES;
        int budget = maxChars > 0 ? maxChars : DIGEST_MAX_CHARS;
        if (entries.isEmpty()) return "";

        var sb = new StringBuilder();
        int used = 0;
        for (var e : entries) {
            String line = render(e);
            if (used + line.length() > budget) break;
            if (--cap < 0) break;
            sb.append(line);
            used += line.length();
        }
        return sb.toString();
    }

    /** 注入系统提示：长期约束常驻 + 近期事实补充。入参约定 newest-first。 */
    static String injectForPrompt(List<AgentMemoryStore.Entry> entries) {
        if (entries.isEmpty()) return "";

        var coreNewest = new ArrayList<AgentMemoryStore.Entry>();
        var recentNewest = new ArrayList<AgentMemoryStore.Entry>();
        for (var e : entries) {
            if (AgentMemoryStore.KIND_PREFERENCE.equals(e.kind())
                    || AgentMemoryStore.KIND_DECISION.equals(e.kind())) {
                coreNewest.add(e);
            } else {
                recentNewest.add(e);
            }
        }
        var core = new ArrayList<>(coreNewest);
        Collections.reverse(core);   // 选 founding / latest 使用 chronological 顺序

        var chosen = new ArrayList<AgentMemoryStore.Entry>();
        int hidden = 0;
        if (core.size() <= INJECT_CORE_ENTRIES) {
            chosen.addAll(core);
        } else {
            chosen.addAll(core.subList(0, INJECT_FOUNDING));
            int keep = INJECT_CORE_ENTRIES - INJECT_FOUNDING;
            chosen.addAll(core.subList(core.size() - keep, core.size()));
            hidden = core.size() - chosen.size();
        }

        var sb = new StringBuilder();
        int used = 0;
        int rendered = 0;
        for (; rendered < chosen.size(); rendered++) {
            String line = render(chosen.get(rendered));
            if (used + line.length() > INJECT_CORE_CHARS) break;
            sb.append(line);
            used += line.length();
        }
        hidden += chosen.size() - rendered;

        if (hidden > 0) {
            sb.append("（另有 ").append(hidden)
                .append(" 条长期约束未列出，需要时用 memory_search 查）\n");
        }

        int recentUsed = 0;
        for (int i = 0; i < recentNewest.size() && i < INJECT_RECENT_ENTRIES; i++) {
            String line = render(recentNewest.get(i));
            if (recentUsed + line.length() > INJECT_RECENT_CHARS) break;
            sb.append(line);
            recentUsed += line.length();
        }
        return sb.toString();
    }

    /** 只读索引：正文不贴，只列 id + 一行摘要，并明确“未列出的不要假设”。 */
    static String injectIndexForPrompt(List<AgentMemoryStore.Entry> entries) {
        if (entries.isEmpty()) return "";

        var coreNewest = new ArrayList<AgentMemoryStore.Entry>();
        var symbolsNewest = new ArrayList<AgentMemoryStore.Entry>();
        var recentNewest = new ArrayList<AgentMemoryStore.Entry>();
        for (var e : entries) {
            if (e.scopeType() == MemoryEntryScope.SYMBOL) symbolsNewest.add(e);
            else if (AgentMemoryStore.KIND_PREFERENCE.equals(e.kind())
                    || AgentMemoryStore.KIND_DECISION.equals(e.kind())) coreNewest.add(e);
            else recentNewest.add(e);
        }
        var core = new ArrayList<>(coreNewest);
        Collections.reverse(core);
        var chosen = new ArrayList<AgentMemoryStore.Entry>();
        if (core.size() <= INJECT_CORE_ENTRIES) {
            chosen.addAll(core);
        } else {
            chosen.addAll(core.subList(0, INJECT_FOUNDING));
            int keep = INJECT_CORE_ENTRIES - INJECT_FOUNDING;
            chosen.addAll(core.subList(core.size() - keep, core.size()));
        }
        int symbolBudget = Math.min(6, Math.max(0, INDEX_MAX_LINES - chosen.size()));
        for (int i = 0; i < symbolsNewest.size() && symbolBudget > 0; i++, symbolBudget--) {
            chosen.add(symbolsNewest.get(i));
        }
        int recentBudget = Math.min(4, Math.max(0, INDEX_MAX_LINES - chosen.size()));
        for (int i = 0; i < recentNewest.size() && recentBudget > 0; i++, recentBudget--) {
            chosen.add(recentNewest.get(i));
        }

        var sb = new StringBuilder("### 记忆索引（共 ").append(entries.size())
            .append(" 条；正文用 memory_read(id) 取，未列出的不要假设）\n");
        int used = sb.length();
        int rendered = 0;
        for (; rendered < chosen.size(); rendered++) {
            String line = indexLine(chosen.get(rendered));
            if (used + line.length() > INDEX_MAX_CHARS) break;
            sb.append(line);
            used += line.length();
        }
        int hidden = entries.size() - rendered;
        if (hidden > 0) {
            sb.append("（另有 ").append(hidden)
                .append(" 条未列出，需要时用 memory_search 查）\n");
        }
        return sb.toString();
    }

    /** 单条记忆的索引行；正文截断，id/scope 保留，供 memory_read 定位。 */
    private static String indexLine(AgentMemoryStore.Entry e) {
        String scope = e.scopeType() == MemoryEntryScope.SYMBOL && !e.symbol().isBlank()
            ? "个股 " + e.symbol() : "账户";
        String text = e.text() == null ? "" : e.text();
        if (text.length() > INDEX_LINE_CHARS) text = text.substring(0, INDEX_LINE_CHARS) + "…";
        return "- [" + AgentMemoryStore.kindLabel(e.kind()) + "|" + scope + "] " + text
            + "（id " + e.id() + "）\n";
    }

    /** 一行记忆的渲染（注入与摘要共用同一形状，避免两处格式漂移）。 */
    private static String render(AgentMemoryStore.Entry e) {
        return "- [" + AgentMemoryStore.kindLabel(e.kind()) + "] " + e.text() + "\n";
    }

    /** 补漏只认 decision：用户明确"定下来"的规则，补错的空间最小。 */
    static boolean isDecision(AgentMemoryStore.Entry e) {
        return AgentMemoryStore.KIND_DECISION.equals(e.kind());
    }

    /** decision 的候选顺序：最早 founding + 最新修正。 */
    static List<AgentMemoryStore.Entry> decisionSelection(
            List<AgentMemoryStore.Entry> newestFirst, int cap) {
        var chronological = new ArrayList<>(newestFirst);
        Collections.reverse(chronological);
        var decisions = new ArrayList<AgentMemoryStore.Entry>();
        for (var e : chronological) {
            if (isDecision(e)) decisions.add(e);
        }
        if (decisions.size() <= cap) return decisions;
        var out = new ArrayList<AgentMemoryStore.Entry>(cap);
        out.addAll(decisions.subList(0, INJECT_FOUNDING));
        out.addAll(decisions.subList(decisions.size() - (cap - INJECT_FOUNDING), decisions.size()));
        return out;
    }
}
