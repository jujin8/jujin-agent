package com.jujin.agent.local;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * **启动守卫：你跑的这个 jar，是不是当前源码构建的？**
 *
 * <h2>它防的是什么</h2>
 * 改完代码 → 只跑 {@code mvn test}（编译 classes）→ {@code java -jar target/jujin-agent.jar}
 * → 跑的是**上一份产物**。现象是"改了没生效"，然后开始怀疑代码、配置、框架 —— 实际上什么都没错。
 * 2026-11-10 为此浪费了两轮"验证"，还据此得出过错误结论。
 *
 * <h2>为什么放在启动时，而不是 mvn verify 里</h2>
 * verify 的顺序是 {@code test → package}：测试跑在打包**之前**，所以在测试里比"jar 比源码旧"
 * 永远成立 —— 正常开发流程会被它自己判红；而跳过它又正好漏掉真实的危险场景。
 * 真正能判断的时刻是"**准备跑这个 jar**"的那一刻，也就是启动时。
 *
 * <h2>为什么不会误伤生产</h2>
 * 只在"jar 位于源码树里（同级能找到 {@code jujin-local/local-app/src/main/java}）"时才检查。
 * 部署出去的 jar 旁边没有源码，直接跳过。
 *
 * <h2>开关</h2>
 * {@code -Djj.jar.freshness=error|warn|off}（默认 {@code error}）：
 * 开发机上跑旧包是最坏的习惯，默认就让它起不来；确实要跑旧包时显式降级。
 */
public final class BuildFreshness {

    /** 认为"陈旧"时要检查的源码后缀（与 {@code scripts/check-jar-fresh.sh} 保持一致）。 */
    private static final List<String> SOURCE_SUFFIXES = List.of(".java", ".properties", ".sql");

    /**
     * 检查结果。
     *
     * @param checked 是否真的检查了（不是 jar / 不在源码树里 → false，调用方应放行）
     * @param jar     被测产物
     * @param newer   比 jar 新的源文件（最多列 5 个，够定位就行）
     */
    public record Result(boolean checked, Path jar, List<Path> newer) {
        public boolean fresh() {
            return !checked || newer.isEmpty();
        }
    }

    private BuildFreshness() { }

    /** 按本应用自身的代码位置检查。 */
    public static Result check() {
        return check0(null);
    }

    /** 检查指定的产物（测试用；生产走 {@link #check()}）。 */
    private static Result check0(Path explicit) {
        if (explicit != null) return check(explicit);
        Path codeSource;
        try {
            // 运行在 jar 里时是 jar 的路径；运行在 classes 目录时是那个目录
            codeSource = Path.of(BuildFreshness.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            return new Result(false, null, List.of());     // 拿不到自己的位置就别拦
        }
        return check(codeSource);
    }

    /**
     * @param codeSource jar 文件（或 classes 目录 —— 那种情况不检查：IDE/测试里 classes 本来就是新的）
     */
    public static Result check(Path codeSource) {
        if (codeSource == null || !Files.isRegularFile(codeSource)
                || !codeSource.getFileName().toString().endsWith(".jar")) {
            return new Result(false, codeSource, List.of());
        }
        Path repoRoot = findRepoRoot(codeSource);
        if (repoRoot == null) {
            return new Result(false, codeSource, List.of());   // 部署产物：旁边没有源码
        }
        long jarTime;
        try {
            jarTime = Files.getLastModifiedTime(codeSource).toMillis();
        } catch (IOException e) {
            return new Result(false, codeSource, List.of());
        }
        var newer = new ArrayList<Path>();
        try (Stream<Path> paths = Files.walk(repoRoot)) {
            paths.filter(p -> p.toString().contains("/src/main/"))
                .filter(Files::isRegularFile)
                .filter(BuildFreshness::isSource)
                .filter(p -> modifiedAfter(p, jarTime))
                .forEach(p -> {
                    if (newer.size() < 5) newer.add(repoRoot.relativize(p));
                });
        } catch (IOException | RuntimeException e) {
            return new Result(false, codeSource, List.of());   // 扫不动就别拦着启动
        }
        return new Result(true, codeSource, List.copyOf(newer));
    }

    private static boolean isSource(Path p) {
        String name = p.getFileName().toString();
        for (String suffix : SOURCE_SUFFIXES) if (name.endsWith(suffix)) return true;
        return false;
    }

    private static boolean modifiedAfter(Path p, long time) {
        try {
            return Files.getLastModifiedTime(p).toMillis() > time;
        } catch (IOException e) {
            return false;
        }
    }

    /** 从 jar 往上找仓库根（含 {@code jujin-local/local-app/src/main/java} 的那一层）。 */
    private static Path findRepoRoot(Path jar) {
        for (Path p = jar.toAbsolutePath().getParent(); p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("jujin-local/local-app/src/main/java"))) return p;
        }
        return null;
    }

    /**
     * 启动时执行：陈旧就按开关处理。
     *
     * @param mode {@code error}（默认，起不来）/ {@code warn} / {@code off}
     * @throws IllegalStateException mode=error 且 jar 陈旧
     */
    public static void enforce(String mode, java.util.function.Consumer<String> warn)
        throws IllegalStateException {
        enforce(mode, warn, null);
    }

    /** 指定产物版本（测试用；生产走 {@link #enforce(String, java.util.function.Consumer)}）。 */
    public static void enforce(String mode, java.util.function.Consumer<String> warn, Path codeSource)
        throws IllegalStateException {
        if (mode == null || "off".equalsIgnoreCase(mode)) return;
        var r = check0(codeSource);
        if (r.fresh()) return;
        var sb = new StringBuilder()
            .append("这个 jar 比源码旧，你跑的不是当前代码：").append(r.jar()).append('\n');
        for (var p : r.newer()) sb.append("    更新的源文件: ").append(p).append('\n');
        sb.append("  重新打包：mvn -o -DskipFrontend=true -pl jujin-local-app -am package\n")
            .append("  确实要跑旧包：加 -Djj.jar.freshness=warn（只警告）或 off（不检查）");
        String msg = sb.toString();
        if ("warn".equalsIgnoreCase(mode)) {
            warn.accept(msg);
            return;
        }
        throw new IllegalStateException(msg);
    }

    /** 便于测试：按 mtime 排序取最新那个（诊断用）。 */
    static Path newest(List<Path> paths, Path base) {
        return paths.stream().max(Comparator.comparing(p -> base.resolve(p).toString())).orElse(null);
    }
}
