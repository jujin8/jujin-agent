package com.jujin.agent.cloud.runner;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import com.jujin.freeway.ioc.symbol.SymbolSource;

/**
 * Runner role 的装配：按 kind 注册 CloudJobHandler，只启动 durable 消费循环，
 * 不注册 BFF 路由。Cloud 只承载诊断/内容任务，不再注册回测/批量评分/预计算。
 */
public final class CloudRunnerModule implements ModuleEx {

    /** 测试/运维可关闭 cloud-runner；默认开启。旧 run-worker 配置键继续兼容。 */
    private static final SymbolSpec<Boolean> ENABLED = SymbolSpec.of(
        "agent.cloud.runner.enabled", Boolean.class, true, Boolean::parseBoolean);
    private static final SymbolSpec<String> LEGACY_ENABLED = SymbolSpec.of(
        "agent.cloud.run-worker.enabled", String.class, "", value -> value);

    @Override
    public void bind(Binder binder) {
        binder.bind(DiagnosisCloudJobHandler.class).to(DiagnosisCloudJobHandler.class);
        binder.contribute(CloudJobHandler.class).addDeferred(DiagnosisCloudJobHandler.class);
        binder.bind(CloudJobRunner.class).to(CloudJobRunner.class);
        binder.contribute(RuntimeHook.class).add("cloud.runner", new RuntimeHook() {
            @Override public void start(Container c) {
                var symbols = c.get(SymbolSource.class);
                String legacy = symbols.resolve(LEGACY_ENABLED);
                boolean enabled = legacy == null || legacy.isBlank()
                    ? symbols.resolve(ENABLED) : Boolean.parseBoolean(legacy.strip());
                if (enabled) c.get(CloudJobRunner.class).start();
            }

            @Override public void stop(Container c) {
                try { c.get(CloudJobRunner.class).close(); } catch (Exception ignored) {}
            }
        }).after("data.warmup");
    }
}
