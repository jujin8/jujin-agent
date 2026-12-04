package com.jujin.agent.storage.memory;

import com.jujin.freeway.commons.json.JsonObject;

/**
 * 记忆条目的**唯一解码实现** —— 本地文件与 Postgres 两个仓储共用。
 *
 * <p>{@link AgentMemoryStore.Entry#writeJson} 已经是共享编码器；此前 decode 却各写一份，
 * 缺省字段（source/scope/symbol/时间）只要一边改了默认值，换存储就会变语义。
 */
public final class EntryCodec {

    private EntryCodec() {}

    /**
     * 解析一条；正文为空返回 null（调用方跳过）。
     *
     * <p>缺 {@code id} 时按位置补 {@code m-<index>}（沿用旧文件实现的口径），
     * 避免 cloud 旧数据出现 null id 后无法 forget/去重。
     */
    public static AgentMemoryStore.Entry fromJson(JsonObject o, int index) {
        if (o == null) return null;
        String text = AgentMemoryStore.clean(o.getString("text"));
        if (text.isEmpty()) return null;
        return new AgentMemoryStore.Entry(
            o.getString("id") == null ? "m-" + index : o.getString("id"),
            AgentMemoryStore.normalizeKind(o.getString("kind")),
            text,
            o.getString("createdAt") == null ? "" : o.getString("createdAt"),
            o.getString("updatedAt") == null ? "" : o.getString("updatedAt"),
            o.getString("source") == null ? "manual" : o.getString("source"),
            o.getString("scope") == null ? "account" : o.getString("scope"),
            o.getString("symbol") == null ? "" : o.getString("symbol"),
            o.getString("observedAt") == null ? "" : o.getString("observedAt"),
            o.getString("expiresAt") == null ? "" : o.getString("expiresAt"));
    }
}
