package com.jujin.agent.data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 公开数据根探查 —— 回答"这次启动该用哪个 {@code data} 目录"。
 *
 * <h2>为什么需要它</h2>
 * {@link StoragePaths#DATA} 写死为 {@code $APP/data}，而 Maven 构建出来的 APP 是
 * {@code target/}：{@code mvn clean} 会把 {@code target/data} 一起删掉。开发阶段
 * 必须能把公开数据放到工程外，部署阶段又要保持自包含。两条诉求没法用一个常量表达，
 * 所以就出现了这个探查器。
 *
 * <h2>探查顺序（env 优先，这是刻意的）</h2>
 * <ol>
 *   <li>{@code JJ_DATA} 显式指定 —— 设了就一定生效，不看别的候选</li>
 *   <li>{@code $APP/data} —— 自包含部署的标准位置</li>
 *   <li>都没有 → 在 {@code $APP/data} 上初始化</li>
 * </ol>
 *
 * <p><b>为什么 env 放最前而不是最后</b>：{@link StoragePaths#ensureRoots()} 会<b>无条件
 * 创建</b> {@code $APP/data}，所以"目录存在"永远为真——一旦跑过一次，任何把它放在 env
 * 之后的顺序都会命中那个空目录，导致 18G 真实数据"看不见"并触发重新采集。
 *
 * <p><b>为什么没有 {@code ~/.jujin8/data} 这个候选</b>：公开数据可重建、私有数据不可丢，
 * 把前者嵌进后者会让"备份 {@code ~/.jujin8}"拖上 16G 的 {@code factor.db}，
 * 也让"重置画像"顺手删掉全部行情。
 *
 * <h2>探针是内容探针，不是目录探针</h2>
 * {@link #MARKER} 记录布局版本。目录存在与否不作数（见上），只看 marker：
 * 版本低 → 迁移，版本高 → <b>拒绝启动</b>（别让旧二进制毁掉新数据）。
 *
 * <p>本类<b>只做决策与诊断，不做任何目录搬迁</b>；搬家归 {@code LayoutMigration}。
 */
public final class DataRootProbe {

    /** 公开数据根的覆盖变量。私有根仍是 {@code JJ_HOME}。 */
    public static final String ENV_DATA = "JJ_DATA";
    /** 私有根的覆盖变量（与 {@link StoragePaths#ENV_HOME} 同义，独立声明以免探查器依赖常量类）。 */
    public static final String ENV_HOME = "JJ_HOME";

    /** 公开数据根上的 marker —— 内容探针，也是布局版本来源。 */
    public static final String MARKER = ".jujin-data-root";
    /** 当前布局版本。改动数据根内部结构时 +1。 */
    public static final int LAYOUT_VERSION = 1;

    /** 新的私有根目录名。 */
    public static final String HOME_NAME = ".jujin8";
    /** 改名前的私有根目录名 —— 兼容期仍可被发现。 */
    public static final String LEGACY_HOME_NAME = ".jujin-agent";

    private DataRootProbe() {}

    /** 一条问题。{@link Kind#fatal()} 为真的会让启动中止。 */
    public record Problem(Kind kind, String detail) {
        public enum Kind {
            /** 解析出的 APP 在构建产物里（{@code target/} 或 Maven 工程根）。 */
            DATA_ROOT_IN_BUILD_DIR,
            /** 环境变量指向的目录还不存在 —— 首次启动会创建它。 */
            DATA_ROOT_MISSING,
            /** 公开数据根不可写 —— 不允许静默降级成只读，否则写失败会散落到各处。 */
            DATA_ROOT_NOT_WRITABLE,
            /** marker 里的布局版本比当前二进制新 —— 拒绝启动。 */
            LAYOUT_TOO_NEW,
            /** 用的是旧目录名 {@code ~/.jujin-agent}，建议改名。 */
            HOME_LEGACY_DIR;

            /** 是否必须中止启动。 */
            public boolean fatal() {
                return this == DATA_ROOT_NOT_WRITABLE || this == LAYOUT_TOO_NEW;
            }
        }

        public boolean fatal() { return kind.fatal(); }
    }

    /** 探查结果：布局 + 全部问题（含不致命的）。 */
    public record Finding(StorageLayout layout, List<Problem> problems) {
        /** 有致命问题时不该继续启动。 */
        public boolean fatal() {
            return problems.stream().anyMatch(Problem::fatal);
        }

        /** 一行日志。 */
        public String describe() {
            var sb = new StringBuilder(layout.describe());
            for (var p : problems) sb.append("\n  [").append(p.kind()).append("] ").append(p.detail());
            return sb.toString();
        }
    }

    /**
     * 纯函数探查 —— 不读进程环境、不建目录，全部输入由参数给。
     *
     * <p>这样测试才能覆盖"env 优先""构建目录""版本过高"这些分支，而不必去改真实环境变量
     * （同 JVM 内改不了，改了还会污染其他测试）。
     *
     * @param env      键值读取（生产传 {@code EnvCascade::resolve}，测试传 {@code Map::get}）
     * @param userHome 用户主目录（生产传 {@code System.getProperty("user.home")}）
     * @param appRoot  程序根（生产传 {@link StoragePaths#APP}，本类不重复解析它）
     */
    public static Finding resolve(Function<String, String> env, Path userHome, Path appRoot) {
        var problems = new ArrayList<Problem>();
        var home = resolveHome(env, userHome, problems);
        var app = appRoot.toAbsolutePath().normalize();
        var data = resolveData(env, userHome, app, problems);

        if (isBuildDir(app)) {
            problems.add(new Problem(Problem.Kind.DATA_ROOT_IN_BUILD_DIR,
                app + " 看起来是构建产物（target/ 或 Maven 工程）—— mvn clean 会删掉其中的 data/。"
                    + "开发阶段请设 " + ENV_DATA + " 指向工程外的数据根"));
        }

        if (Files.isDirectory(data.path())) {
            long marker = readLayoutVersion(data.path());
            if (marker > LAYOUT_VERSION) {
                problems.add(new Problem(Problem.Kind.LAYOUT_TOO_NEW,
                    data.path() + " 的布局版本是 " + marker + "，本程序只支持到 " + LAYOUT_VERSION
                        + " —— 数据由更新的版本写入，继续运行会损坏它"));
            }
            if (!Files.isWritable(data.path())) {
                problems.add(new Problem(Problem.Kind.DATA_ROOT_NOT_WRITABLE,
                    data.path() + " 不可写 —— 采集与预计算都会失败"));
            }
        }

        return new Finding(
            new StorageLayout(home.path(), app, data.path(), home.source(), data.source()),
            List.copyOf(problems));
    }

    /**
     * 初始化公开数据根：建目录 + 写 marker。幂等 —— 已初始化就跳过。
     *
     * @return true 表示本次真的创建了（首次启动）
     * @throws IOException 建目录失败。<b>不吞异常</b>：现在的 {@code ensureRoots()} 只 warn，
     *                     结果要等到开库才以 {@code SQLITE_CANTOPEN} 冒出来，根因完全丢失。
     */
    public static boolean initialize(StorageLayout layout) throws IOException {
        Path data = layout.data();
        Files.createDirectories(data);
        Path marker = data.resolve(MARKER);
        if (Files.exists(marker)) return false;
        Files.writeString(marker, "layout=" + LAYOUT_VERSION + "\n"
            + "created_at=" + java.time.OffsetDateTime.now() + "\n");
        return true;
    }

    // ── 内部 ────────────────────────────────────────────────

    private record Resolved<T>(Path path, T source) {}

    private static Resolved<StorageLayout.HomeSource> resolveHome(
            Function<String, String> env, Path userHome, List<Problem> problems) {
        String v = expand(env.apply(ENV_HOME), userHome);
        if (v != null) return new Resolved<>(Path.of(v).toAbsolutePath().normalize(),
            StorageLayout.HomeSource.ENV);

        Path current = userHome.resolve(HOME_NAME);
        Path legacy = userHome.resolve(LEGACY_HOME_NAME);
        if (Files.isDirectory(current)) {
            return new Resolved<>(current, StorageLayout.HomeSource.DEFAULT_HOME);
        }
        if (Files.isDirectory(legacy)) {
            problems.add(new Problem(Problem.Kind.HOME_LEGACY_DIR,
                "私有根仍是旧目录 " + legacy + "，建议改名（不自动搬，私有数据不可丢）："
                    + " mv " + legacy + " " + current));
            return new Resolved<>(legacy, StorageLayout.HomeSource.LEGACY_HOME);
        }
        return new Resolved<>(current, StorageLayout.HomeSource.DEFAULT_HOME);
    }

    private static Resolved<StorageLayout.DataSource> resolveData(
            Function<String, String> env, Path userHome, Path app, List<Problem> problems) {
        String v = expand(env.apply(ENV_DATA), userHome);
        if (v != null) {
            Path p = Path.of(v).toAbsolutePath().normalize();
            if (!Files.exists(p)) {
                problems.add(new Problem(Problem.Kind.DATA_ROOT_MISSING,
                    ENV_DATA + " 指向 " + p + "，该目录尚不存在 —— 首次启动会初始化"));
            }
            return new Resolved<>(p, StorageLayout.DataSource.ENV);
        }
        Path p = app.resolve("data");
        return new Resolved<>(p, Files.isDirectory(p)
            ? StorageLayout.DataSource.APP_DATA
            : StorageLayout.DataSource.APP_DATA_INIT);
    }

    /** APP 根是否为构建产物：路径里有 {@code target} 段，或自身就是 Maven 工程根。 */
    static boolean isBuildDir(Path app) {
        for (Path p = app; p != null; p = p.getParent()) {
            Path name = p.getFileName();
            if (name != null && "target".equals(name.toString())) return true;
        }
        return Files.exists(app.resolve("pom.xml"));
    }

    /** 读 marker 里的布局版本；文件不存在或格式不对返回 0（视为未初始化）。 */
    public static long readLayoutVersion(Path dataRoot) {
        Path marker = dataRoot.resolve(MARKER);
        if (!Files.isRegularFile(marker)) return 0;
        try {
            for (String line : Files.readAllLines(marker)) {
                String s = line.strip();
                if (s.startsWith("layout=")) {
                    return Long.parseLong(s.substring("layout=".length()).strip());
                }
            }
        } catch (IOException | NumberFormatException e) {
            // marker 坏掉按未初始化处理：重建 marker 无害，瞎猜版本才危险
            return 0;
        }
        return 0;
    }

    /** 展开 {@code ~} 前缀 —— {@code Path.of("~/x")} 会得到一个名叫 {@code ~} 的目录。 */
    static String expand(String raw, Path userHome) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.strip();
        if (v.equals("~")) return userHome.toString();
        if (v.startsWith("~/")) return userHome.resolve(v.substring(2)).toString();
        return v;
    }
}
