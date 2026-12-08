package com.jujin.agent.local.http.openapi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** schema 工厂 + OpenAPI JSON 渲染。 */
public final class Schemas {

    private Schemas() {}

    public static Schema str() { return new Schema.Value("string", null, List.of(), null); }
    public static Schema str(String format) { return new Schema.Value("string", format, List.of(), null); }
    public static Schema date() { return str("date"); }
    public static Schema dateTime() { return str("date-time"); }
    public static Schema integer() { return new Schema.Value("integer", null, List.of(), null); }
    public static Schema integer(String format) { return new Schema.Value("integer", format, List.of(), null); }
    public static Schema number() { return new Schema.Value("number", null, List.of(), null); }
    public static Schema number(String description) {
        return new Schema.Value("number", null, List.of(), description);
    }
    public static Schema bool() { return new Schema.Value("boolean", null, List.of(), null); }
    public static Schema enumOf(List<String> values) {
        return new Schema.Value("string", null, List.copyOf(values), null);
    }
    public static Schema arr(Schema items) { return new Schema.ArrayOf(items, null); }
    public static Schema freeform(String description) { return new Schema.Freeform(description); }
    /** 任意 JSON（空 schema）：用于形状由外部定义/运行时决定的值。 */
    public static Schema anyJson() { return new Schema.Any(null); }
    public static Schema anyJson(String description) { return new Schema.Any(description); }
    /** 字典：键任意、值同型。 */
    public static Schema mapOf(Schema values) { return new Schema.MapOf(values, null); }
    public static Schema mapOf(Schema values, String description) {
        return new Schema.MapOf(values, description);
    }
    public static Schema ref(String name) { return new Schema.Ref(name); }
    public static Schema nullable(Schema inner) { return new Schema.Nullable(inner, null); }
    public static Schema nullable(Schema inner, String description) {
        return new Schema.Nullable(inner, description);
    }

    /** 属性声明：{@code req} = 必填，{@code opt} = 可空/可缺省。 */
    public record Prop(String name, Schema schema, boolean required) {}
    public static Prop req(String name, Schema schema) { return new Prop(name, schema, true); }
    public static Prop opt(String name, Schema schema) { return new Prop(name, schema, false); }

    /** 对象工厂：保持声明顺序，required 只收 {@code req}。 */
    public static Schema obj(Prop... props) {
        var properties = new LinkedHashMap<String, Schema>();
        var required = new ArrayList<String>();
        for (Prop p : props) {
            properties.put(p.name(), p.schema());
            if (p.required()) required.add(p.name());
        }
        return new Schema.ObjectOf(properties, List.copyOf(required), null);
    }

    public static Schema obj(String description, Prop... props) {
        var base = (Schema.ObjectOf) obj(props);
        return new Schema.ObjectOf(base.properties(), base.required(), description);
    }

    /** 渲染成 OpenAPI JSON 节点（有序，便于快照 diff）。 */
    public static Map<String, Object> toJson(Schema schema) {
        var m = new LinkedHashMap<String, Object>();
        switch (schema) {
            case Schema.Ref r -> m.put("$ref", "#/components/schemas/" + r.name());
            case Schema.Value v -> {
                m.put("type", v.type());
                if (v.format() != null && !v.format().isBlank()) m.put("format", v.format());
                if (!v.enumValues().isEmpty()) m.put("enum", v.enumValues());
                if (v.description() != null && !v.description().isBlank()) {
                    m.put("description", v.description());
                }
            }
            case Schema.ArrayOf a -> {
                m.put("type", "array");
                m.put("items", toJson(a.items()));
                if (a.description() != null && !a.description().isBlank()) {
                    m.put("description", a.description());
                }
            }
            case Schema.ObjectOf o -> {
                m.put("type", "object");
                if (!o.properties().isEmpty()) {
                    var props = new LinkedHashMap<String, Object>();
                    o.properties().forEach((k, v) -> props.put(k, toJson(v)));
                    m.put("properties", props);
                }
                if (!o.required().isEmpty()) m.put("required", o.required());
                if (o.description() != null && !o.description().isBlank()) {
                    m.put("description", o.description());
                }
            }
            case Schema.Freeform f -> {
                m.put("type", "object");
                m.put("additionalProperties", true);
                if (f.description() != null && !f.description().isBlank()) {
                    m.put("description", f.description());
                }
            }
            case Schema.MapOf d -> {
                m.put("type", "object");
                m.put("additionalProperties", toJson(d.values()));
                if (d.description() != null && !d.description().isBlank()) {
                    m.put("description", d.description());
                }
            }
            case Schema.Any a -> {
                // OpenAPI 3.1 空 schema = 任意 JSON；description 只作说明
                if (a.description() != null && !a.description().isBlank()) {
                    m.put("description", a.description());
                }
            }
            case Schema.Nullable n -> {
                m.put("anyOf", List.of(toJson(n.inner()), Map.of("type", "null")));
                if (n.description() != null && !n.description().isBlank()) {
                    m.put("description", n.description());
                }
            }
        }
        return m;
    }

    /** 递归收集所有 {@code $ref} 名称（用于 components 裁剪与悬空引用检查）。 */
    public static void collectRefs(Schema schema, java.util.Set<String> out) {
        switch (schema) {
            case Schema.Ref r -> out.add(r.name());
            case Schema.ArrayOf a -> collectRefs(a.items(), out);
            case Schema.ObjectOf o -> o.properties().values().forEach(v -> collectRefs(v, out));
            case Schema.MapOf d -> collectRefs(d.values(), out);
            case Schema.Value ignored -> { }
            case Schema.Freeform ignored -> { }
            case Schema.Any ignored -> { }
            case Schema.Nullable n -> collectRefs(n.inner(), out);
        }
    }
}
