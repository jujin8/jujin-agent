package com.jujin.agent.local;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.app.SharedAppModule;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.local.http.LocalAccountContextFilter;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * local profile 的应用壳 —— 在共享装配之外，只多两件事：
 *
 * <ol>
 *   <li>绑定 local 账户目录（{@code AccountDirectoryPort → AccountStore}）；</li>
 *   <li>注册 local 请求账户过滤器（默认当前 local，{@code X-JJ-Account} 可切本地账户）。</li>
 * </ol>
 *
 * <p>cloud profile 使用 {@link SharedAppModule} + 自己的 {@code CloudAuthFilter} 与账户目录，
 * 不会绑定本地过滤器。这样“本地默认账户”不会成为云端请求的回退路径。
 */
public final class AppModule implements ModuleEx {

    private final SharedAppModule shared = new SharedAppModule();
    private final LocalAppModule local = new LocalAppModule();
    private final LocalAdapterModule adapters = new LocalAdapterModule();

    @Override
    public void bind(Binder binder) {
        binder.bind(HostProfile.class).to(c -> HostProfile.local());
        binder.bind(AccountDirectoryPort.class).to(AccountStore.class);
        binder.contribute(HttpFilter.class).addDeferred(LocalAccountContextFilter.class);
        adapters.bind(binder);
        shared.bind(binder);
        local.bind(binder);
    }
}
