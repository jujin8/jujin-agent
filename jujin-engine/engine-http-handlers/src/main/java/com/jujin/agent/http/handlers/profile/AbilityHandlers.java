package com.jujin.agent.http.handlers.profile;

import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.List;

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
            var abilities = new ArrayList<com.jujin.agent.http.dto.CatalogViews.Ability>();

            for (var a : catalog.all()) {
                List<ToolSpec> tools = a.toolsFor(probe).stream().map(t -> t.spec()).toList();
                var toolList = new ArrayList<com.jujin.agent.http.dto.CatalogViews.Tool>();
                for (var t : tools) {
                    // 副作用与成本是两个维度，都给出来 —— 前端据此标"会改东西/会花钱"
                    toolList.add(new com.jujin.agent.http.dto.CatalogViews.Tool(
                        t.name(), t.description(), t.whenToUse(),
                        t.sensitivity().name(), t.mayNeedApproval()));
                }
                abilities.add(new com.jujin.agent.http.dto.CatalogViews.Ability(
                    a.id(), a.name(), a.description(), a.whenToUse(), toolList, toolList.size()));
            }

            int toolCount = abilities.stream()
                .mapToInt(com.jujin.agent.http.dto.CatalogViews.Ability::toolCount).sum();
            ctx.sendJson(200, new com.jujin.agent.http.dto.CatalogViews.AbilityList(
                abilities, abilities.size(), toolCount,
                // 需要审批的工具总表（HITL 页直接用，不必自己遍历）
                catalog.registryFor(probe).sideEffectingNames()));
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
            String id = com.jujin.agent.http.support.ApiSupport.pathVar(ctx, "id");
            if (id == null || id.isBlank()) throw com.jujin.agent.http.support.ApiSupport.badRequest("缺少能力 id");

            var ability = catalog.all().stream().filter(a -> a.id().equals(id)).findFirst();
            if (ability.isEmpty()) {
                // 未知能力要报"不存在 + 有哪些" —— 客户端能立刻纠正
                throw com.jujin.agent.http.support.ApiSupport.badRequest("未知能力：" + id
                    + "（可用：" + catalog.all().stream().map(a -> a.id()).toList() + "）");
            }
            var a = ability.get();
            var tools = new ArrayList<com.jujin.agent.http.dto.CatalogViews.ToolDetail>();
            for (var t : a.toolsFor(AbilityContext.local("CN"))) {
                var spec = t.spec();
                tools.add(new com.jujin.agent.http.dto.CatalogViews.ToolDetail(
                    spec.name(), spec.description(), spec.sensitivity().name(),
                    spec.parametersSchema()));
            }
            ctx.sendJson(200, new com.jujin.agent.http.dto.CatalogViews.AbilityDetail(
                a.id(), a.name(), a.description(), tools));
        }
    }
}
