package com.jujin.agent.assess.core;

import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;

import java.util.List;
import java.util.Map;

/**
 * 诊断内的**工具构造器** —— 把"名字 + 说明 + 敏感度 + 参数 schema + 实现"拼成一个 {@link Tool}。
 *
 * <h2>为什么在 core</h2>
 * 它原本是 {@code ResearchManager} 的私有方法。agent 模式引入后，{@code manager} 与
 * {@code agent} 两个包都要造工具：留一份在 manager 会让 agent 反向依赖 manager 的内部实现，
 * 各写一份又必然漂移（工具名/敏感度/必填项是**模型看到的契约**，漂移等于换产品行为）。
 * 按"下沉"的惯例放到 {@code core}，两边共用同一份拼装。
 *
 * <p>它与 {@link com.jujin.agent.assess.core.KEY} 一样是纯描述，不含任何策略：
 * 放不放行由 {@code ToolGate} 决定，什么时候调由模型决定。
 */
public final class ToolSpecs {

    private ToolSpecs() {}

    /** 允许抛受检异常的工具体（行情/新闻客户端多数声明 throws IOException）。 */
    @FunctionalInterface
    public interface Body {
        String apply(Map<String, Object> args) throws Exception;
    }

    public static Tool tool(String name, String desc,
                            com.jujin.agent.runtime.core.Sensitivity sensitivity,
                            Map<String, Object> properties,
                            List<String> required, Body body) {
        Map<String, Object> schema = Map.of(
            "type", "object", "properties", properties, "required", required);
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return desc; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return sensitivity;
            }
            @Override public Map<String, Object> parametersSchema() { return schema; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) throws Exception {
                return body.apply(args);
            }
        };
    }
}
