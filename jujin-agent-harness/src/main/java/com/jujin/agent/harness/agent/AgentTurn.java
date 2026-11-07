package com.jujin.agent.harness.agent;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.Market;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.runtime.AbilityContext;
import com.jujin.agent.runtime.AgentLoop;
import com.jujin.agent.runtime.AgentModel;
import com.jujin.agent.runtime.ApprovalPolicy;
import com.jujin.agent.runtime.ToolRegistry;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * agent 路径的一轮 —— **工具的唯一来源是能力池**。
 *
 * <p>这是"能力 → 工具 → 真实请求"接通的最后一环。在此之前：
 * <ul>
 *   <li>{@code AbilityCatalog} 只有容器绑定与测试在用</li>
 *   <li>真实请求走 {@code ChatAgent} 的规则路由（8 个 case），工具从别处来</li>
 * </ul>
 * 于是"agent 会什么"这个问题有两个答案，而它们必然漂移。
 *
 * <p><b>工具从能力池取</b>（不是硬编码）：账户与市场决定作用域，能力池决定范围 ——
 * 与 shadow 实验用的是同一份，所以对照结论才有意义。
 *
 * <p><b>挂起语义接在这里</b>：本轮若有工具被审批闸拦成"需用户确认"，
 * 这一轮就不是"完成"，而是"在等答复"。这个判断由 {@link Result#awaitingApproval()} 传给
 * {@code TurnRunner}，最终落成 {@code AWAITING_USER} 状态 —— 用户答复后接得上。
 */
public final class AgentTurn {

    private static final Logger LOG = LoggerFactory.getLogger(AgentTurn.class);

    private final AbilityCatalog catalog;
    private final AgentModel model;
    private final ApprovalPolicy approvals;
    /** 是否启用 token 级流式（模型正文增量推给会话事件流）。 */
    private final boolean streaming;

    @Inject
    public AgentTurn(AbilityCatalog catalog, AgentModel model) {
        this(catalog, model, ApprovalPolicy.permissive());
    }

    public AgentTurn(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals) {
        this(catalog, model, approvals, true);
    }

    /**
     * @param streaming 是否推 token 级增量（`model_delta` 事件）。
     *                  默认开启 —— 模型思考的十几秒里，用户需要看到"它在写"。
     */
    public AgentTurn(AbilityCatalog catalog, AgentModel model, ApprovalPolicy approvals,
                     boolean streaming) {
        this.catalog = catalog;
        this.model = model;
        this.approvals = approvals == null ? ApprovalPolicy.permissive() : approvals;
        this.streaming = streaming;
    }

    /** 本轮结果（给 TurnRunner 的返回值）。 */
    public record Result(String text, boolean awaitingApproval, String stop, int turns,
                         int toolCalls, int toolFailures) {}

    /** 这一轮"在等用户答复"吗 —— 直接交给 {@code TurnRunner.run(..., onAwaiting)}。 */
    public static boolean isAwaiting(Result r) {
        return r != null && r.awaitingApproval();
    }

    /**
     * 生成本轮正文。
     *
     * @param account 当前账户（工具作用域）
     * @param market  市场
     */
    public TurnRunner.Body<Result> body(AccountContext account, Market market, String userMessage) {
        return ctx -> body(account, market, userMessage, AbilityContext.EventSink.NOOP).run(ctx);
    }

    /**
     * 带进度出口的版本 —— **长任务（如深挖诊断）靠它把节点进度送进会话事件流**。
     *
     * <p>出口由调用方（`TurnRunner`）挂在会话上，所以 Web 与 TUI 从同一条流看进度，
     * 不再需要旧路那种"只有网页能订阅的独立 SSE"。
     */
    public TurnRunner.Body<Result> body(AccountContext account, Market market, String userMessage,
                                        AbilityContext.EventSink events) {
        return ctx -> {
            ToolRegistry tools = catalog.registryFor(new AbilityContext(
                account == null ? AccountContext.LOCAL_ID : account.accountId(),
                account == null ? AccountContext.LOCAL_ID : account.accountName(),
                market == null ? "CN" : market.name(),
                events,
                // 长任务（回测/深挖诊断）靠它轮询"用户按了停止没有"
                ctx::cancelled));

            if (tools.specs().isEmpty()) {
                // 空工具集要明说：否则模型只能干聊，用户会以为"它不会用工具"
                return new Result("当前没有可用能力（能力池为空）—— 这是部署问题，请检查能力注册。",
                    false, "NO_TOOLS", 0, 0, 0);
            }
            if (model == null) {
                return new Result("agent 路径不可用：未配置 LLM 客户端。", false, "NO_MODEL", 0, 0, 0);
            }

            // token 级增量：包装成一个"带回调的模型"，回调把文本推进会话流。
            // 注意解析与归并仍在 LlmStreamParser 里，这里只是转发。
            AgentModel effectiveModel = (streaming && model instanceof
                    com.jujin.agent.analyst.runtime.LlmAgentModel)
                ? withDelta(model, events)
                : model;

            // **循环事件也要进会话流**：turn_started / model_responded / tool_started /
            // tool_finished 是"它在干什么"的唯一凭据。之前 sink 传 null，
            // 于是客户端只看得到 turn_state 的 RUNNING/IDLE，中间调了什么完全黑盒。
            var loop = new AgentLoop(AgentLoop.DEFAULT_MAX_TURNS,
                AgentLoop.DEFAULT_MAX_TOOL_CALLS_PER_TURN,
                e -> events.accept(com.jujin.agent.runtime.EventProtocol.typeOf(e),
                    com.jujin.agent.runtime.EventProtocol.dataOf(e)),
                approvals);
            var outcome = loop.run(effectiveModel, tools, userMessage);

            // 结构化判定，不做文案匹配：文案一改就静默失效，
            // 而失效的表现是"该等的没等" —— 用户下一轮答复就接不上。
            boolean awaiting = outcome.awaitingApproval();
            if (outcome.error() != null) {
                LOG.warn("[agent-turn] 本轮失败: {}", outcome.error());
            }
            return new Result(outcome.finalText(), awaiting, outcome.stop().name(),
                outcome.turns(), outcome.toolCalls(), outcome.toolFailures());
        };
    }

    /**
     * 把"带增量回调的模型"接出来。
     *
     * <p>为什么不在 {@link AgentModel} 端口上加 `onDelta`：端口是**模型无关**的契约，
     * 流式是**某个实现的能力**。给端口加回调，会让所有实现（含测试替身）都被迫关心流式。
     */
    private static AgentModel withDelta(AgentModel model,
                                        com.jujin.agent.runtime.AbilityContext.EventSink events) {
        var impl = (com.jujin.agent.analyst.runtime.LlmAgentModel) model;
        return impl.withDelta(d -> events.accept("model_delta", java.util.Map.of("text", d)));
    }

}
