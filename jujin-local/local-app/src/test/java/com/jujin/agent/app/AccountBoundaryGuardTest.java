package com.jujin.agent.app;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 账户边界守卫 —— 源码层的“棘轮”：
 *
 * <ul>
 *   <li>Handler 不得再用 {@code accounts.currentId()/current()} 隐式取账户；</li>
 *   <li>Watchlist/Portfolio/Schedule 的存储与服务不得再依赖 AccountStore。</li>
 * </ul>
 *
 * <p>反射测试只能锁已加载的类；这里直接扫源码，防止新文件重新长出一条隐式路径。
 */
class AccountBoundaryGuardTest {

    @Test
    void handlersMustNotReadCurrentAccount() throws Exception {
        Path root = repoRoot();
        var leaks = new java.util.ArrayList<String>();
        for (String dir : List.of(
                "jujin-local/local-http/src/main/java/com/jujin/agent/local/http/handler",
                "jujin-engine/engine-http-handlers/src/main/java/com/jujin/agent/http/handlers")) {
            try (var files = Files.walk(root.resolve(dir))) {
                for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String code = codeOnly(Files.readString(p));
                    if (code.contains("accounts.currentId(") || code.contains("accounts.current(")) {
                        leaks.add(root.relativize(p).toString());
                    }
                }
            }
        }
        assertTrue(leaks.isEmpty(),
            "Handler 必须通过 RequestAccounts 显式取账户，以下文件还在隐式取当前账户：" + leaks);
    }

    @Test
    void storesAndServicesMustNotDependOnCurrentAccount() throws Exception {
        Path root = repoRoot();
        List<Path> targets = List.of(
            root.resolve("jujin-local/local-storage/src/main/java/com/jujin/agent/local/storage/account/WatchlistStore.java"),
            root.resolve("jujin-engine/engine-quant/src/main/java/com/jujin/agent/quant/portfolio/PortfolioService.java"),
            root.resolve("jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduleService.java"),
            root.resolve("jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduleRunner.java"));
        var leaks = new java.util.ArrayList<String>();
        for (Path p : targets) {
            String code = codeOnly(Files.readString(p));
            if (code.contains("AccountStore") || code.contains(".currentId(") || code.contains(".current(")) {
                leaks.add(root.relativize(p).toString());
            }
        }
        assertTrue(leaks.isEmpty(),
            "账户存储/服务必须显式接收 accountId，以下文件又读当前账户或 AccountStore：" + leaks);
    }

    /** 去掉注释，避免“注释里说不要用”被当成代码命中。 */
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
