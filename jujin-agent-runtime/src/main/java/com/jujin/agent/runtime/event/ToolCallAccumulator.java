package com.jujin.agent.runtime.event;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;

/**
 * 流式 {@code tool_calls} 分片累积器。
 *
 * <p><b>为什么需要它</b>：非流式时一次响应里 {@code tool_calls} 是完整 JSON 数组，
 * 直接读就行。开了 {@code stream:true} 之后，同一个工具调用被拆成多片陆续到达：
 *
 * <pre>
 * {"index":0,"id":"call_a","function":{"name":"search","arguments":"{\"q\":"}}
 * {"index":0,"function":{"arguments":"\"茅台\"}"}}
 * </pre>
 *
 * <p>三条与直觉相反、但必须按协议处理的规则：
 * <ol>
 *   <li><b>按 {@code index} 归并，不是按到达顺序</b>：并行调用时两路分片会交错
 *       （index 0、1、0、1…）。按顺序拼会把两个调用的参数搅在一起。</li>
 *   <li><b>{@code id} 和 {@code name} 通常只在第一片出现</b>：后续分片只有
 *       {@code arguments}。所以 id/name 取"首个非空值"，不能每次覆盖。</li>
 *   <li><b>{@code arguments} 是字符串增量</b>：必须拼接后再解析；
 *       中途每一片都不是合法 JSON，不能边收边解析。</li>
 * </ol>
 *
 * <p>本类**纯逻辑、无 IO**，因此流式路径的核心正确性可以在没有网络的情况下被完整测试。
 */
public final class ToolCallAccumulator {

    /** 单调用 id/name 累积状态。 */
    private static final class Slot {
        String id;
        String name;
        final StringBuilder args = new StringBuilder();
    }

    private final Map<Integer, Slot> slots = new TreeMap<>();

    /**
     * 喂入一个分片。
     *
     * @param delta 一个 {@code choices[0].delta.tool_calls[i]} 对象（允许为 null，忽略）
     */
    public void accept(Map<String, Object> delta) {
        if (delta == null) return;

        int index = asInt(delta.get("index"), slots.size());
        var slot = slots.computeIfAbsent(index, k -> new Slot());

        String id = asString(delta.get("id"));
        if (slot.id == null && id != null && !id.isBlank()) slot.id = id;

        // name 的两种常见形状：顶层 name，或嵌在 function 里
        String name = asString(delta.get("name"));
        Object fnObj = delta.get("function");
        Map<String, Object> fn = asMap(fnObj);
        if (name == null || name.isBlank()) name = asString(fn.get("name"));
        if (slot.name == null && name != null && !name.isBlank()) slot.name = name;

        String argsFragment = asString(fn.get("arguments"));
        if (argsFragment == null) argsFragment = asString(delta.get("arguments"));
        if (argsFragment != null) slot.args.append(argsFragment);
    }

    /** 是否有任何分片。 */
    public boolean isEmpty() {
        return slots.isEmpty();
    }

    /**
     * 收敛为调用列表（按 index 升序）。
     *
     * <p>{@code arguments} 解析失败时**不丢调用**：产物里 args 为空 Map，
     * 但 name 保留 —— 让上层能把"参数坏了"作为工具错误回灌给模型，
     * 而不是静默少一个调用（静默少调用会让模型以为没调）。
     */
    public List<AgentToolCall> finish() {
        var out = new ArrayList<AgentToolCall>(slots.size());
        for (var e : slots.entrySet()) {
            var slot = e.getValue();
            if (slot.name == null || slot.name.isBlank()) continue;   // 无名调用无法执行，丢弃
            Map<String, Object> args = parseArgs(slot.args.toString());
            String id = slot.id != null ? slot.id : slot.name + "#" + e.getKey();
            out.add(new AgentToolCall(id, slot.name, args));
        }
        return List.copyOf(out);
    }

    /** 累积到的原始参数文本（诊断用：解析失败时能看到原文）。 */
    public String rawArguments(int index) {
        var slot = slots.get(index);
        return slot == null ? null : slot.args.toString();
    }

    // ── 解析辅助 ─────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Object parsed = com.jujin.freeway.commons.json.JsonUtils.parse(json);
            // freeway 的 parse 返回 JsonObject（不是 java.util.Map）—— 只判 Map 会静默得空参数，
            // 现象是"工具收到空参数"，排查会一路跑到工具实现里去（实测踩过）。
            if (parsed instanceof com.jujin.freeway.commons.json.JsonObject jo) {
                return jo.toMap();
            }
            if (parsed instanceof Map<?, ?> m) {
                var out = new LinkedHashMap<String, Object>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            return Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int asInt(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) { }
        }
        return fallback;
    }
}
