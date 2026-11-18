package com.jujin.agent.web.openapi;

import java.util.List;
import java.util.Map;

/**
 * OpenAPI 3.1 的 schema 子集 —— 只覆盖本项目用得到的形状。
 *
 * <p>为什么用代码而不是手写 JSON：路由表已经是代码，schema 再手写一份就必然漂移。
 * 这里把"类型、字段、是否必填"变成可编译对象，由 {@link OpenApiDocument} 统一渲染，
 * 并有测试保证每个 $ref 都能解析到 components。
 */
public sealed interface Schema {

    /** 引用 {@code #/components/schemas/<name>}。 */
    record Ref(String name) implements Schema {}

    /** 标量：string / integer / number / boolean，可带 format、enum、description。 */
    record Value(String type, String format, List<String> enumValues, String description)
        implements Schema {}

    /** 数组；{@code items} 必填（OpenAPI 3.1 允许省略，但省略等于没有契约）。 */
    record ArrayOf(Schema items, String description) implements Schema {}

    /** 对象：固定属性 + 必填列表。 */
    record ObjectOf(Map<String, Schema> properties, List<String> required, String description)
        implements Schema {}

    /** 自由对象：{"type":"object","additionalProperties":true}。用于尚未建模的嵌套 payload。 */
    record Freeform(String description) implements Schema {}

    /** 可空：OpenAPI 3.1 用 anyOf + type:null 表达（type 单值不再隐含可空）。 */
    record Nullable(Schema inner) implements Schema {}
}
