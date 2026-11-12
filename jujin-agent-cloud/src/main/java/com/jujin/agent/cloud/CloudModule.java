package com.jujin.agent.cloud;

import com.jujin.agent.account.AccountDirectoryPort;
import com.jujin.agent.app.SharedAppModule;
import com.jujin.agent.web.handler.AnalysisCnDiagnosisHandlers;
import com.jujin.agent.web.handler.ChatHandlers;
import com.jujin.agent.web.handler.SessionHandlers;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * cloud profile 的模块装配 —— 与 local 共用业务/HTTP 装配，但**不注册 local 过滤器**。
 *
 * <ul>
 *   <li>身份入口：{@link CloudAuthFilter}（内部 JWT → RequestContext）；</li>
 *   <li>账户目录：{@link CloudAccountDirectory}（只认 JWT 里的账户，不读本地文件）；</li>
 *   <li>内部路由：{@code /internal/v1/*} 是 BFF 的入口别名；复用的 handler 与 local 完全同一套，
 *       避免出现“云端专用业务实现”第二条管线。</li>
 * </ul>
 *
 * <p>当前 cloud 入口仍复用 {@code DataModule}/{@code SessionModule} 的本地端口实现；
 * Postgres/对象存储适配器只需要替换端口绑定（下一步），不需要改这里或 handler。
 */
public final class CloudModule implements ModuleEx {

    private final SharedAppModule shared = new SharedAppModule();

    @Override
    public void bind(Binder binder) {
        binder.bind(AccountDirectoryPort.class).to(CloudAccountDirectory.class);
        binder.contribute(HttpFilter.class).add(CloudAuthFilter.class);

        var routes = binder.contribute(Route.class);
        routes.add(Route.post("/internal/v1/chat", ChatHandlers.SendMessage.class));
        routes.add(Route.post("/internal/v1/chat/async", ChatHandlers.SendMessageAsync.class));
        routes.add(Route.get("/internal/v1/sessions", SessionHandlers.ListSessions.class));
        routes.add(Route.get("/internal/v1/sessions/{id}/events", SessionHandlers.Events.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/interrupt", SessionHandlers.Interrupt.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/continue", SessionHandlers.ContinueQueue.class));
        routes.add(Route.post("/internal/v1/sessions/{id}/steer", SessionHandlers.Steer.class));
        routes.add(Route.get("/internal/v1/diagnose/{code}",
            AnalysisCnDiagnosisHandlers.Diagnose.class));
        routes.add(Route.get("/internal/v1/diagnose/{code}/stream",
            AnalysisCnDiagnosisHandlers.DiagnoseStream.class));

        shared.bind(binder);
    }
}
