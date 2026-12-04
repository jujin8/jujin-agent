package com.jujin.agent.web;

import com.jujin.agent.local.web.HttpModule;

import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.freeway.ioc.Freeway;

/**
 * 只装 web 层的测试容器 —— 路由/契约测试不为真实密钥解析入口付代价。
 *
 * <p>{@link HttpModule} 的门控过滤器依赖 {@code LlmCredentialSource}；生产里由
 * {@code SharedAppModule} 绑定，这里给一个"永远未配置"的桩，测试只关心路由表本身。
 */
final class WebTestContainer {

    private WebTestContainer() {}

    static com.jujin.freeway.ioc.Container create() {
        return Freeway.create(binder -> {
            binder.bind(LlmCredentialSource.class).to(c -> account -> null);
            new HttpModule().bind(binder);
        });
    }
}
