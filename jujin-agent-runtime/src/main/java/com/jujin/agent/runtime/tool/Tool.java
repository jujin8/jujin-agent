package com.jujin.agent.runtime.tool;

import java.util.List;
import java.util.Map;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.ToolSpec;

/**
 * Tool —— 一个**自描述**的工具。
 *
 * <p>取代旧形态「一个 {@code static List<Tool>} 声明 schema + 一段 {@code if/else if}
 * 按工具名分发」：那种写法把工具的"声明"和"执行"放在两个地方，**改名只改一处就静默失效**
 * （模型调的仍是旧名、执行器落进 else、模型收到 "Unknown tool" 后反复重试）。
 *
 * <p>这里把三件事绑在一个对象上：名字、给模型看的 schema、真正干活的实现。
 * 注册表按名字查找，**声明与执行不可能漂移**。
 *
 * <p>实现类应无状态或线程安全：同一个 ability 会被并发调用。
 */
public interface Tool {

    /** 工具名（模型侧标识，须与 {@link #parametersSchema()} 一致地对外可见）。 */
    String name();

    /** 给模型看的一句话说明（何时该用、边界在哪）。 */
    String description();

    /** JSON Schema 形式的参数描述（{@code {"type":"object","properties":{...},"required":[...]}}）。 */
    Map<String, Object> parametersSchema();

    /**
     * 执行。
     *
     * @param args 已解析的参数（键为 schema 中声明的名字）
     * @return 给模型看的文本结果
     * @throws Exception 工具自身失败；注册表会保留原始错误信息，而不是笼统报 "Unknown tool"
     */
    String invoke(Map<String, Object> args) throws Exception;

    /**
     * 结构化执行入口 —— 默认把 {@link #invoke} 的文本包成 {@link ToolStatus#OK}。
     *
     * <p><b>存量工具不需要改</b>：批量/部分成功的工具（如 refresh_data、holding_review）
     * 以后可以在自己的实现里覆盖它，返回 {@link ToolResult#partial}，循环与守卫就能拿到
     * succeeded / failed，而不是从中文文本里猜。
     *
     * <p>注意：覆盖了本方法的工具仍要实现 {@link #invoke}（供旧的直接调用方）；
     * 循环只走本方法。
     */
    default ToolResult invokeResult(Map<String, Object> args) throws Exception {
        return ToolResult.ok(invoke(args));
    }

    /**
     * "什么场景该想起我" —— 与 {@link #description()}（我干什么）分工不同。
     *
     * <p>为什么分成两个：description 是给**模型选工具**看的（越具体越好）；
     * whenToUse 是给**编排/分层**看的（"出现价格问题先 get_quote"这类路由知识）。
     * 混在一句里，两种读者互相干扰：模型要短，编排要准。
     *
     * @return 可空（不填则视为"无额外适用说明"）
     */
    default String whenToUse() {
        return null;
    }

    /**
     * 副作用等级 —— 审批依据，与 {@link #costTier()} 正交。
     *
     * <p><b>默认 {@link Sensitivity#WRITE}（fail-closed）</b>：忘声明的后果必须是
     * "多问一句"，不能是"该审批的悄悄放行"。
     *
     * <p>这里曾经默认 {@code READ}，理由写的是"默认假设无害，强制作者显式声明"——
     * 但默认值恰恰是作者忘声明时生效的那个，于是"强制"从未发生：新工具一行不写就
     * 拿到了免审批。改默认后真正的只读工具必须自己写出来（当前 3 个：
     * list_strategies / get_backtest_capacity / get_profile）。
     *
     * <p>三种审批策略下的效果：permissive 不受影响（本地单用户默认）；
     * 交互式 hitl 会就写操作问一次；unattended **拒绝**未经登记为可无人值守的写操作。
     */
    default Sensitivity sensitivity() {
        return Sensitivity.WRITE;
    }

    /**
     * 成本档位。默认 {@link CostTier#FREE}。
     *
     * <p>与 {@link #sensitivity()} 是两个维度：diagnosis(full) 很贵但只读；
     * add_to_watchlist 很便宜但要审批。混成一个字段必然有一边判错。
     */
    default CostTier costTier() {
        return CostTier.FREE;
    }

    /** 供 LlmClient 使用的声明快照（名字/说明/何时用/副作用/参数），与执行体同源。 */
    default ToolSpec spec() {
        return new ToolSpec(name(), description(), whenToUse(), sensitivity(), parametersSchema());
    }

    /** 参数声明里的必填项（缺省空）。 */
    @SuppressWarnings("unchecked")
    default List<String> requiredParams() {
        Object r = parametersSchema().get("required");
        return r instanceof List<?> l ? (List<String>) l : List.of();
    }
}
