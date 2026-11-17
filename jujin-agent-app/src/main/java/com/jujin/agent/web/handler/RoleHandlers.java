package com.jujin.agent.web.handler;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.RoleView;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

import java.util.Map;

/** 角色目录的只读 API，供 AgentView 渲染角色面。 */
public final class RoleHandlers {

    private RoleHandlers() { }

    public static final class ListRoles implements RouteHandler {
        @Override public void handle(HttpExchange ctx) throws Exception {
            var roles = RoleCatalog.STANDARD.visible().stream().map(RoleView::from).toList();
            ctx.sendJson(200, Map.of("roles", roles, "count", roles.size()));
        }
    }
}
