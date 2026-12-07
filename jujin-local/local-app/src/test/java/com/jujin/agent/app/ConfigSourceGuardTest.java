package com.jujin.agent.app;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 配置来源守卫 —— 业务代码只能读容器 {@code SymbolSource}，不能自己碰环境。
 *
 * <p>2026-11-18 审计 P1-8 的教训：同一类 key（{@code LLM_*} / {@code AGENT_SCHEDULER_*}
 * / {@code config.json}）由不同代码各自读，就会出现"环境变量设了却不生效"。
 * 现在只剩一个 provider 链，**启动期例外**必须在这里登记；新增一处直接读取
 * 会让构建失败，而不是等运维去猜优先级。
 *
 * <p>例外清单只放三类：
 * <ul>
 *   <li>低层 provider（{@code EnvCascade} / {@code AgentConfigLoader}）；</li>
 *   <li>启动期/平台路径（jar 新鲜度、三根、OS 目录、旧版目录探测）；</li>
 *   <li>把历史别名接进配置链的 provider（{@code SchedulerEnvAliases}）。</li>
 * </ul>
 * CLI 模块是独立可执行程序（TUI），不参与 Agent 容器的配置链，单独排除。
 */
class ConfigSourceGuardTest {

    /** 直接读配置的代码特征（注释会被剥掉，注释里提一句不算）。 */
    private static final List<String> PATTERNS = List.of(
        "System.getenv(", "System.getProperty(",
        "EnvCascade.resolve(", "EnvCascade.hit(");

    /** 声明的启动期/低层例外（仓库相对路径）。 */
    private static final Set<String> ALLOWED = Set.of(
        // 低层级联本身：sysprop → env → FREEWAY_env
        "jujin-engine/engine-config/src/main/java/com/jujin/agent/config/EnvCascade.java",
        // 三根解析（容器尚未存在）
        "jujin-engine/engine-config/src/main/java/com/jujin/agent/config/StoragePaths.java",
        // OS 平台目录（LOCALAPPDATA / XDG_DATA_HOME / user.home）
        "jujin-local/local-storage/src/main/java/com/jujin/agent/storage/db/LayoutMigration.java",
        // 旧版目录探测（user.home 下的 .freeway-agent）
        "jujin-local/local-market/src/main/java/com/jujin/agent/market/wiring/StorageWiring.java",
        // cloud 自己的部署根目录（容器尚未就绪，需在 bind 阶段解析）；
        // 不读取任何 Agent 业务配置，业务配置仍只走 SymbolSource。
        "jujin-cloud/cloud-core/src/main/java/com/jujin/agent/cloud/module/CloudMarketModule.java",
        // 运维 CLI：启动早期解析 cloud home/data 路径，不参与 Agent 业务配置链。
        "jujin-cloud/cloud-core/src/main/java/com/jujin/agent/cloud/imports/CloudDerivedRebuildApp.java",
        // 应用唯一 config provider
        "jujin-engine/engine-config/src/main/java/com/jujin/agent/app/AgentConfigLoader.java",
        // jar 新鲜度 + 布局探针（启动前）
        "jujin-local/local-app/src/main/java/com/jujin/agent/local/AgentApp.java",
        // 启动期配置的唯一读取点
        "jujin-engine/engine-app/src/main/java/com/jujin/agent/app/BootstrapConfig.java",
        // AGENT_SCHEDULER_* 别名 → 配置链的一层
        "jujin-engine/engine-app/src/main/java/com/jujin/agent/scheduler/SchedulerEnvAliases.java",
        // 设置页密钥存储：读写 config.json 本体（写回要保留其它键）并按层报告来源，
        // 不是业务代码在偷读某个配置值；完整密钥从不回传
        "jujin-local/local-app/src/main/java/com/jujin/agent/local/settings/ApiKeyStore.java",
        // 运行形态（local/cloud）由 CloudApp 启动前设置的 sysprop 决定，不是业务配置；
        // 把分散在各模块的字符串比较收在这里
        "jujin-engine/engine-runtime/src/main/java/com/jujin/agent/runtime/config/LocalProfile.java");

    @Test
    void directConfigReadsStayInsideDeclaredExceptions() throws Exception {
        Path root = repoRoot();
        var offenders = new LinkedHashSet<String>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files
                    .filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> f.toString().contains("/src/main/java/"))
                    .filter(f -> !f.toString().contains("/target/"))
                    .filter(f -> !f.toString().contains("/jujin-local/local-cli/"))
                    // BFF 是独立部署边界，有自己的环境变量契约，不参与 Agent 容器配置链。
                    .filter(f -> !f.toString().contains("/jujin-bff/"))
                    .toList()) {
                String code = codeOnly(Files.readString(p));
                if (PATTERNS.stream().noneMatch(code::contains)) continue;
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!ALLOWED.contains(rel)) offenders.add(rel);
            }
        }
        assertTrue(offenders.isEmpty(),
            "这些文件绕过 SymbolSource 直接读配置；改为注入/解析容器配置，或把启动期例外登记到 "
                + "ConfigSourceGuardTest.ALLOWED 并说明原因：" + offenders);
    }

    @Test
    void allowlistHasNoStaleEntries() throws Exception {
        Path root = repoRoot();
        for (String rel : ALLOWED) {
            Path p = root.resolve(rel);
            assertTrue(Files.isRegularFile(p), "例外清单里的文件不存在: " + rel);
            String code = codeOnly(Files.readString(p));
            assertTrue(PATTERNS.stream().anyMatch(code::contains),
                "例外清单已过期（文件不再直接读配置，请删掉这一行）: " + rel);
        }
    }

    /** 去掉注释，避免“旧实现读 System.getProperty”这类说明被当成代码命中。 */
    private static String codeOnly(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "")
            .replaceAll("//[^\\n]*", "");
    }

    private static Path repoRoot() {
        var base = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
        for (var p = base; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("docs"))) return p;
        }
        return base;
    }
}
