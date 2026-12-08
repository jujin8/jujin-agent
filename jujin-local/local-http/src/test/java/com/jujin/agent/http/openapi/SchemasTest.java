package com.jujin.agent.local.http.openapi;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.jujin.agent.local.http.openapi.Schemas.*;
import static org.junit.jupiter.api.Assertions.*;

/** 字典 schema（键任意、值同型）的渲染与引用收集。 */
class SchemasTest {

    @Test
    void typedMapRendersItsValueSchema() {
        var json = toJson(mapOf(integer(), "质量档 → 行数"));

        assertEquals("object", json.get("type"));
        assertEquals(Map.of("type", "integer"), json.get("additionalProperties"));
        assertEquals("质量档 → 行数", json.get("description"));
        // 键集合不固定，所以不是 properties
        assertFalse(json.containsKey("properties"));
    }

    @Test
    void typedMapKeepsNullableValues() {
        var json = toJson(mapOf(nullable(str())));

        @SuppressWarnings("unchecked")
        var values = (Map<String, Object>) json.get("additionalProperties");
        assertEquals(List.of(Map.of("type", "string"), Map.of("type", "null")), values.get("anyOf"));
    }

    @Test
    void collectRefsSeesThroughTypedMap() {
        var refs = new java.util.LinkedHashSet<String>();

        collectRefs(obj(req("byRole", mapOf(ref("RoleUsage")))), refs);

        assertEquals(Set.of("RoleUsage"), refs);
    }
}
