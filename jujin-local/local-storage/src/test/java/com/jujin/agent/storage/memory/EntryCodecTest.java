package com.jujin.agent.storage.memory;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 记忆条目解码：缺省字段、未知 kind、空正文的默认口径（文件/Postgres 共用）。 */
class EntryCodecTest {

    @Test
    void missingFieldsUseDocumentedDefaults() {
        var o = JsonUtils.parseObject("{\"text\":\"不碰 ST\",\"kind\":\"weird\"}");
        var entry = EntryCodec.fromJson(o, 3);

        assertNotNull(entry);
        assertEquals("m-3", entry.id(), "缺 id 按位置补，避免 null id 无法 forget");
        assertEquals(AgentMemoryStore.KIND_NOTE, entry.kind(), "未知 kind 落成 note");
        assertEquals("不碰 ST", entry.text());
        assertEquals("manual", entry.source());
        assertEquals("account", entry.scope());
        assertEquals("", entry.symbol());
        assertEquals("", entry.observedAt());
        assertEquals("", entry.expiresAt());
    }

    @Test
    void blankTextIsSkipped() {
        assertNull(EntryCodec.fromJson(JsonUtils.parseObject("{\"text\":\"   \"}"), 0));
        assertNull(EntryCodec.fromJson(null, 0));
    }
}
