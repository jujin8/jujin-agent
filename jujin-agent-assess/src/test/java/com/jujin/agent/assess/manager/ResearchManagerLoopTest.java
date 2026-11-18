package com.jujin.agent.assess.manager;

import com.jujin.agent.assess.llm.LlmClient;

import com.jujin.agent.storage.Market;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * manager 节点换循环后的两条护栏。
 *
 * <p>为什么需要：这一步把"工具循环"从 `LlmClient.chatWithTools` 挪到了 `AgentLoop`。
 * 循环本身的行为由 runtime 的 `AgentLoopTest` 覆盖，这里只锁**这次迁移特有的两件事**：
 * <ol>
 *   <li><b>工具面不能被顺手改掉</b> —— 换循环最容易出的事是"工具名/参数/副作用等级"漂移，
 *       而模型看到的说明变了就等于换了产品行为。</li>
 *   <li><b>审批闸真的在</b> —— 旧路径完全没有审批；新路径若策略配错（比如误用 permissive），
 *       等于什么都没做。</li>
 * </ol>
 *
 * <p>`toolsFor` / `parseJson` 是包内可见的（D1 时为可测性放宽），不对外暴露。
 */
class ResearchManagerLoopTest {

    /** 只为了拿工具面：不触发工具执行，所以依赖全部可以为 null。 */
    private static List<ToolSpec> specs() {
        return new ResearchManager(null, null, null, null, null, null)
            .toolsFor(null, "600519", Market.CN, null)
            .specs();
    }

    /** 工具名与顺序稳定（顺序会影响提示词缓存命中）。 */
    @Test
    void toolNamesAreStable() {
        assertEquals(List.of("search_news", "get_fund_flow", "deepen_data",
                "ask_analyst", "ask_analysts"),
            specs().stream().map(ToolSpec::name).toList());
    }

    /**
     * 副作用等级必须显式声明 —— 旧实现四个工具全部走默认 {@code READ}，
     * 连联网取数的三个也是。声明错了，审批闸就是空的。
     */
    @Test
    void networkToolsAreDeclaredAsNetwork() {
        var byName = specs().stream().collect(java.util.stream.Collectors.toMap(
            ToolSpec::name, ToolSpec::sensitivity));

        assertEquals(Sensitivity.NETWORK, byName.get("search_news"));
        assertEquals(Sensitivity.NETWORK, byName.get("get_fund_flow"));
        assertEquals(Sensitivity.NETWORK, byName.get("deepen_data"), "重取数据会触发外部请求");
        assertEquals(Sensitivity.READ, byName.get("ask_analyst"), "追问只在进程内调模型");
        assertEquals(Sensitivity.READ, byName.get("ask_analysts"), "批量追问同样只读");
    }

    /** 必填参数与属性名是模型的调用契约，改名等于让模型调不通。 */
    @Test
    void requiredParametersAreStable() {
        var byName = specs().stream().collect(java.util.stream.Collectors.toMap(
            ToolSpec::name, ToolSpec::parametersSchema));

        assertEquals(List.of("query"), required(byName.get("search_news")));
        assertEquals(List.of("code"), required(byName.get("get_fund_flow")));
        assertEquals(List.of("topic"), required(byName.get("deepen_data")));
        assertEquals(List.of("role", "question"), required(byName.get("ask_analyst")));
        assertEquals(List.of("questions"), required(byName.get("ask_analysts")));
    }

    @SuppressWarnings("unchecked")
    private static List<String> required(Map<String, Object> schema) {
        return (List<String>) schema.get("required");
    }

    // ── 审批闸 ──────────────────────────────────────────────

    /** 现有四个工具在无人值守策略下全部放行（它们都不是写操作）。 */
    @Test
    void unattendedPolicyAllowsAllCurrentTools() {
        for (var spec : specs()) {
            assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, ResearchManager.TOOL_APPROVAL.decide(spec),
                "工具 " + spec.name() + " 不该被拦 —— 策略配错会让 manager 直接跑不动");
        }
    }

    /**
     * 但**写工具会被拒**，且不产生 ASK。
     *
     * <p>这正是旧路径缺的那道闸：将来谁给 manager 加一个写工具，
     * 在无人值守时会拿到"策略拒绝"而不是静默执行。
     */
    @Test
    void writeToolIsDeniedNotAsked() {
        var write = new Tool() {
            @Override public String name() { return "delete_everything"; }
            @Override public String description() { return "写操作"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return ""; }
        };

        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY, ResearchManager.TOOL_APPROVAL.decide(write),
            "无人值守不能 ASK —— 没人回答，ASK 会把节点永远挂住");
    }

    // ── 结构化输出解析 ──────────────────────────────────────

    @Test
    void parsesPlainJson() {
        var t = ResearchManager.parseJson("{\"thesis\":\"看多\"}");
        assertNotNull(t);
        assertEquals("看多", t.getString("thesis"));
    }

    /** 模型常把 JSON 包在围栏里；不剥就等于每次多打一次模型。 */
    @Test
    void parsesFencedJson() {
        var t = ResearchManager.parseJson("```json\n{\"thesis\":\"看多\"}\n```");
        assertNotNull(t, "围栏内的 JSON 应被解析出来");
        assertEquals("看多", t.getString("thesis"));
    }

    /** 散文不是 JSON —— 必须返回 null 交给兜底，而不是当成结论落库。 */
    @Test
    void proseIsNotJson() {
        assertNull(ResearchManager.parseJson("我觉得可以买"));
        assertNull(ResearchManager.parseJson(""));
        assertNull(ResearchManager.parseJson(null));
    }
}
