package com.jujin.agent.web.handler;

import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 能力清单路由 —— 让客户端看见"这个 agent 会什么"。
 *
 * <p><b>为什么必须由服务端给</b>：Web 与 TUI 都要展示能力与工具，若各自推导，
 * 两处必然漂移（一个按名字前缀分组、另一个按硬编码列表）。
 * **能力 → 工具**这个结构只有一份真相，就在这里输出它。
 *
 * <p>返回的每个能力带：id/名称/说明/何时用/工具清单（含副作用与成本档）。
 */
public final class AbilityHandlers {

    private AbilityHandlers() {}

    /** `GET /api/abilities` —— 能力与工具的完整清单。 */
    public static final class ListAbilities implements RouteHandler {
        private final AbilityCatalog catalog;

        @Inject
        public ListAbilities(AbilityCatalog catalog) {
            this.catalog = catalog;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            // 用本地上下文探测结构（工具数量与作用域无关，只是闭包参数不同）
            var probe = AbilityContext.local("CN");
            var abilities = new ArrayList<Map<String, Object>>();

            for (var a : catalog.all()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("id", a.id());
                m.put("name", a.name());
                m.put("description", a.description());
                if (a.whenToUse() != null) m.put("whenToUse", a.whenToUse());

                List<ToolSpec> tools = a.toolsFor(probe).stream().map(t -> t.spec()).toList();
                var toolList = new ArrayList<Map<String, Object>>();
                for (var t : tools) {
                    var tm = new LinkedHashMap<String, Object>();
                    tm.put("name", t.name());
                    tm.put("description", t.description());
                    if (t.whenToUse() != null) tm.put("whenToUse", t.whenToUse());
                    // 副作用与成本是两个维度，都给出来 —— 前端据此标"会改东西/会花钱"
                    tm.put("sensitivity", t.sensitivity().name());
                    tm.put("mayNeedApproval", t.mayNeedApproval());
                    toolList.add(tm);
                }
                m.put("tools", toolList);
                m.put("toolCount", toolList.size());
                abilities.add(m);
            }

            var out = new LinkedHashMap<String, Object>();
            out.put("abilities", abilities);
            out.put("abilityCount", abilities.size());
            out.put("toolCount", abilities.stream()
                .mapToInt(x -> ((Number) x.get("toolCount")).intValue()).sum());
            // 需要审批的工具总表（HITL 页直接用，不必自己遍历）
            out.put("approvalRequired", catalog.registryFor(probe).sideEffectingNames());
            ctx.sendJson(200, out);
        }
    }

    /** `GET /api/abilities/{id}/tools` —— 单个能力的工具明细。 */
    public static final class AbilityTools implements RouteHandler {
        private final AbilityCatalog catalog;

        @Inject
        public AbilityTools(AbilityCatalog catalog) {
            this.catalog = catalog;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String id = com.jujin.agent.web.support.ApiSupport.pathVar(ctx, "id");
            if (id == null || id.isBlank()) throw com.jujin.agent.web.support.ApiSupport.badRequest("缺少能力 id");

            var ability = catalog.all().stream().filter(a -> a.id().equals(id)).findFirst();
            if (ability.isEmpty()) {
                // 未知能力要报"不存在 + 有哪些" —— 客户端能立刻纠正
                throw com.jujin.agent.web.support.ApiSupport.badRequest("未知能力：" + id
                    + "（可用：" + catalog.all().stream().map(a -> a.id()).toList() + "）");
            }
            var a = ability.get();
            var tools = new ArrayList<Map<String, Object>>();
            for (var t : a.toolsFor(AbilityContext.local("CN"))) {
                var spec = t.spec();
                var m = new LinkedHashMap<String, Object>();
                m.put("name", spec.name());
                m.put("description", spec.description());
                m.put("sensitivity", spec.sensitivity().name());
                m.put("schema", spec.parametersSchema());
                tools.add(m);
            }
            ctx.sendJson(200, Map.of(
                "id", a.id(), "name", a.name(),
                "description", a.description(),
                "tools", tools));
        }
    }
}
