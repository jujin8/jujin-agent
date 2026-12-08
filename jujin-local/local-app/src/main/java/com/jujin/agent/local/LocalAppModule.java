package com.jujin.agent.local;

import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * local shell 专属装配：设置页、首启向导和前端静态资源。
 *
 * <p>这些能力不属于 cloud 的内部 API；cloud 只装配
 * {@link SharedAppModule} 的共享服务，不再绑定本模块。
 */
public final class LocalAppModule implements ModuleEx {

    @Override
    public void bind(Binder binder) {
        // 设置页：全局 config.json + 账户级 secret 的读写入口；cloud 不绑定。
        binder.bind(com.jujin.agent.local.http.settings.ApiKeyStore.class)
            .to(com.jujin.agent.local.http.settings.ApiKeyStore.class);

        // 单机首启向导只在 local 路由面存在；cloud 不实例化这些服务。
        binder.bind(com.jujin.agent.local.http.setup.SetupVerificationCache.class)
            .to(com.jujin.agent.local.http.setup.SetupVerificationCache.class);
        binder.bind(com.jujin.agent.local.http.setup.BackfillStatusSource.class)
            .to(com.jujin.agent.local.http.setup.DataBackfillSetupSource.class);
        binder.bind(com.jujin.agent.local.http.setup.StockIndexSize.class)
            .to(com.jujin.agent.local.http.setup.StockInfoIndexSize.class);
        binder.bind(com.jujin.agent.llm.SetupLlmTester.class)
            .to(com.jujin.agent.llm.SetupLlmTester.class);
        binder.bind(com.jujin.agent.local.http.setup.SetupStatusService.class)
            .to(com.jujin.agent.local.http.setup.SetupStatusService.class);

        // local 前端 SPA；cloud 不挂载静态资源。
        var frontend = StaticResourceMount.classpath("/", "/frontend");
        boolean hasFrontendIndex = LocalAppModule.class.getClassLoader()
            .getResource("frontend/index.html") != null;
        frontend = hasFrontendIndex
            ? frontend.withSpaFallback(true)
            : frontend.withRouteFallback(true);
        binder.contribute(StaticResourceMount.class).add(frontend);
        // /api/** 不是前端页面：用最具体的无资源 mount 挡住 SPA fallback。
        binder.contribute(StaticResourceMount.class)
            .add(StaticResourceMount.classpath("/api", "/frontend/__api_is_not_static"));
    }
}
