package com.jujin.agent.http.handlers.profile;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.RoleView;
import com.jujin.agent.http.dto.CatalogViews;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;

/** 角色目录的只读 API，供 AgentView 渲染角色面。 */
public final class RoleHandlers {

    private RoleHandlers() { }

    public static final class ListRoles implements RouteHandler {
        @Override public void handle(HttpExchange ctx) throws Exception {
            var roles = RoleCatalog.STANDARD.visible().stream()
                .map(RoleView::from)
                .map(r -> new CatalogViews.Role(r.id(), r.label(), r.responsibility(),
                    r.identity(), r.markets(), r.agentAccess(), r.kind()))
                .toList();
            ctx.sendJson(200, new CatalogViews.RoleList(roles, roles.size()));
        }
    }
}
