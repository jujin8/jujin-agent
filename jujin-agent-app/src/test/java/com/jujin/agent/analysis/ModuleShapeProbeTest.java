package com.jujin.agent.analysis;

import com.jujin.agent.data.DataModule;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.RuntimeHook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 临时探针（C3 用，拆分完成后删除）：把容器里真实的 contribution 与关键 Bean 打出来，
 * 拆分前后各跑一次逐行 diff —— 116 处 bind 里错一处，测试不一定红，但这份清单会变。
 */
class ModuleShapeProbeTest {

    @TempDir
    Path home;

    private String originalUserHome;

    @BeforeEach
    void redirect() {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        System.setProperty("freeway.db.url", StoragePaths.sqliteUrl(home.resolve("probe.db")));
        System.setProperty("freeway.db.username", StoragePaths.SQLITE_USER);
    }

    @AfterEach
    void restore() {
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.db.username");
        if (originalUserHome != null) System.setProperty("user.home", originalUserHome);
    }

    @Test
    void dumpShape() {
        var realHome = Path.of(originalUserHome);
        var sharesReal = StoragePaths.root().equals(realHome.resolve(".jujin-agent"))
            || StoragePaths.root().equals(realHome.resolve(".jujin8"));
        assumeTrue(!sharesReal, "StoragePaths 指到真实私有根，跳过");

        var out = new ArrayList<String>();
        try (Container c = Freeway.create(
                new DataModule(), new AnalysisModule(), new DbModule(), new FlowModule())) {
            dump(out, c, "Ability", com.jujin.agent.runtime.Ability.class);
            dump(out, c, "Analyst", com.jujin.agent.analyst.analyst.Analyst.class);
            dump(out, c, "StrategyPlugin", com.jujin.agent.quant.strategy.StrategyPlugin.class);
            dump(out, c, "FlowDriver", FlowDriver.class);
            dump(out, c, "FlowInterceptor", com.jujin.freeway.flow.FlowInterceptor.class);
            dump(out, c, "HealthCheck", HealthCheck.class);
            dump(out, c, "RuntimeHook", RuntimeHook.class);

            for (var type : new Class<?>[]{
                com.jujin.agent.analyst.DiagnosisEngine.class,
                com.jujin.agent.quant.FactorEngine.class,
                com.jujin.agent.quant.BatchScoringService.class,
                com.jujin.agent.quant.backtest.BacktestJobService.class,
                com.jujin.agent.analysis.StrategyHealthService.class,
                com.jujin.agent.harness.session.SessionHub.class,
                com.jujin.agent.harness.loop.TurnRunner.class,
                com.jujin.agent.harness.agent.AgentTurn.class,
                com.jujin.agent.harness.ability.AbilityCatalog.class,
                com.jujin.agent.scheduler.ScheduleManager.class,
                com.jujin.agent.scheduler.ScheduleService.class,
                com.jujin.agent.abilities.support.profile.ProfileFacts.class,
                com.jujin.agent.abilities.support.dataops.DataCoverage.class,
                com.jujin.agent.abilities.document.DocumentAbility.class,
                com.jujin.agent.analyst.DiagnosisPort.class,
                com.jujin.agent.analyst.manager.ResearchManager.class,
                com.jujin.freeway.http.filter.HealthCheck.class,
            }) {
                out.add("GET " + type.getSimpleName() + " → " + resolve(c, type));
            }
            out.add("LLM fast → " + c.get(com.jujin.agent.analyst.LlmClient.class, "fast").getClass().getSimpleName());
            out.add("LLM deep → " + c.get(com.jujin.agent.analyst.LlmClient.class, "deep").getClass().getSimpleName());
            out.add("LLM thinking → " + c.get(com.jujin.agent.analyst.LlmClient.class, "thinking").getClass().getSimpleName());
        }
        out.sort(String::compareTo);
        System.out.println("@@SHAPE-BEGIN@@");
        out.forEach(System.out::println);
        System.out.println("@@SHAPE-END@@");
    }

    private static String resolve(Container c, Class<?> type) {
        try {
            return c.get(type).getClass().getSimpleName();
        } catch (Exception e) {
            return "FAIL " + e.getClass().getSimpleName();
        }
    }

    private static <T> void dump(List<String> out, Container c, String label, Class<T> type) {
        try {
            var map = c.extension(type).asMap();
            out.add(label + " count=" + map.size());
            map.forEach((name, bean) -> out.add(
                label + " [" + name + "] → " + bean.getClass().getSimpleName()));
        } catch (Exception e) {
            out.add(label + " FAIL " + e.getClass().getSimpleName());
        }
    }
}
