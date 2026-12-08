package com.jujin.agent.analysis;

import com.jujin.agent.assess.flow.TaskGraphDriver;
import com.jujin.agent.assess.assembly.PipelineAssembly;
import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.local.market.wiring.DataModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.runtime.config.HostProfile;
import com.jujin.agent.http.LlmGateFilter;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 诊股管线装配回归 — 真实容器装配 Data/Analysis/Db/Flow 四模块并跑
 * {@code PipelineAssembly.ensureReady()}：全部 handler 可解析、PipelineContract 通过、
 * FlowDriver 并行覆盖生效、画像/门控/健康服务可解析。
 *
 * <p>SQLite 临时库 + user.home 重定向到 {@code @TempDir}，全程不碰真实数据、
 * 不调网络/LLM（blank-key 客户端只构造不调用）。
 */
class DiagnosisPipelineAssemblyTest {

    @TempDir
    Path home;

    private String originalUserHome;

    @BeforeEach
    void redirect() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        System.setProperty("freeway.db.url",
            com.jujin.agent.config.StoragePaths.sqliteUrl(home.resolve("pipeline.db")));
        // SQLite 无用户名概念，但 PoolConfig 要求非空（生产由 AgentConfigLoader 内嵌默认值提供，
        // 本测试走裸容器，需自行给出）
        System.setProperty("freeway.db.username", com.jujin.agent.config.StoragePaths.SQLITE_USER);
    }

    @AfterEach
    void restore() {
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.db.username");
        if (originalUserHome != null) System.setProperty("user.home", originalUserHome);
    }

    @Test
    void pipelineAssemblesAndGraphValidates() {
        // StoragePaths.home() 在类初始化时求值一次，之后不再跟随 user.home。
        // 若本 JVM 内已有测试先把它定成了**真实**私有根，重定向无效 ——
        // 此时跳过，而不是去操作真实数据。
        var realHome = Path.of(originalUserHome);
        var sharesReal = StoragePaths.home().equals(realHome.resolve(".jujin-agent"));
        assumeTrue(!sharesReal,
            "StoragePaths 已解析到真实私有根 " + StoragePaths.home() + "，跳过（防污染真实数据）");
        try (Container c = Freeway.create(
                new DataModule(), new SessionModule(), new AnalysisModule(), new com.jujin.agent.local.LocalAdapterModule(), new DbModule(),
                new FlowModule(),
                // 密钥解析在真实装配里由 SharedAppModule 提供；这里只验证管线图，
                // 给一个"永远未配置"的桩即可。
                binder -> {
                    binder.bind(HostProfile.class).to(x -> HostProfile.local());
                    binder.bind(com.jujin.agent.storage.secret.AccountSecretLookup.class)
                        .to(x -> (account, key) -> null);
                    binder.bind(com.jujin.agent.llm.LlmCredentialSource.class)
                        .to(x -> account -> null);
                    binder.bind(com.jujin.agent.llm.LlmSettingsSource.class)
                        .to(x -> (account, tier) -> null);
                    binder.bind(com.jujin.agent.assess.core.LlmModelKeySource.class)
                        .to(x -> account -> null);
                    binder.bind(com.jujin.agent.storage.setting.LlmGatewayLookup.class)
                        .to(x -> account -> null);
                })) {
            // 装配：handler 表注册 + 图校验 + 契约校验，任一 mismatch 即抛
            var setup = c.get(PipelineAssembly.class);
            assertDoesNotThrow(setup::ensureReady);
            // 46 = 原 39 + degraded_gate + 两组风险 fork/join + light assumptions/pre-PM join
            assertEquals(46, setup.getGraph().nodes().size());
            assertNotNull(setup.getDagJson());

            // 并行驱动覆盖生效（非框架内置顺序驱动）
            var drivers = c.extension(FlowDriver.class).asMap();
            assertInstanceOf(TaskGraphDriver.class, drivers.get("default"));

            // 画像 / 门控 / 健康服务可解析（DiagnosisEngine 实例化即校验
            // AnalyseGraph 经 @Inject 消费容器绑定的 InvestStyle，而非自建）
            assertNotNull(c.get(InvestStyle.class));
            assertNotNull(c.get(com.jujin.agent.assess.engine.DiagnosisEngine.class));
            assertNotNull(c.create(LlmGateFilter.class));
            assertNotNull(c.get(HealthCheck.class).check());
        }
    }
}
