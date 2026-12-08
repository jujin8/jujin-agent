package com.jujin.agent.local.http.openapi;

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

    /**
     * 字典：键是任意字符串，值是同一形状 —— {"type":"object","additionalProperties":<值 schema>}。
     *
     * <p>与 {@link Freeform} 的区别就是"值有没有类型"：`qualityCounts` 是
     * `Map<String,Integer>`，写成自由对象等于把计数器的类型也丢了，前端只能 `Number(...)`
     * 兜底；键集合本身仍然不固定（新质量档位会出现），所以不能写成固定属性。
     */
    record MapOf(Schema values, String description) implements Schema {}

    /** 自由对象：{"type":"object","additionalProperties":true}。用于尚未建模的嵌套 payload。 */
    record Freeform(String description) implements Schema {}

    /**
     * 任意 JSON：OpenAPI 3.1 的**空 schema** `{}`（允许任何值）。
     *
     * <p>与 {@link Freeform} 的区别是"是不是待办"：`Freeform` 表示"还没建模"，
     * 而 Any 是**明确声明**——这个值的形状由外部定义或运行时决定（工具参数、
     * 参数 JSON Schema 本身、回测结果文件），再包一层 schema 只会编造。
     */
    record Any(String description) implements Schema {}

    /** 可空：OpenAPI 3.1 用 anyOf + type:null 表达（type 单值不再隐含可空）。 */
    record Nullable(Schema inner, String description) implements Schema {}
}
