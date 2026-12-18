package com.jujin.agent.config;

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
 * 公开数据根的默认值是 {@code <程序根>/data}，而 Maven 构建出来的程序根是
 * {@code target/}：{@code mvn clean} 会把 {@code target/data} 一起删掉。开发阶段
 * 必须能把公开数据放到工程外，部署阶段又要保持自包含。两条诉求没法用一个默认值表达，
 * 所以就出现了这个探查器（{@link StoragePaths#data()} 自己只认 {@code JJ_DATA} 与默认值，
 * "哪个才算数据根"的判断集中在这里）。
 *
 * <h2>探查顺序（有数据优先，env 只是首选目标）</h2>
 * <ol>
 *   <li>{@code JJ_DATA} 已初始化 —— 用 env 根</li>
 *   <li>env 根空/不存在，程序根下的 {@code data/} 已初始化 —— 回退 app 根并告警</li>
 *   <li>两处都没有数据 —— 用显式 {@code JJ_DATA} 做首次初始化；没设则用 app 根</li>
 * </ol>
 *
 * <p><b>为什么不能只看目录是否存在</b>：一次历史启动建出来的空目录会让 18G 真实数据
 * "看不见"并触发重采。所以"是不是数据根"按内容判定；env 根也必须先证明自己有数据，
 * 空 env 不能挡住已初始化的 app 数据。
 *
 * <p><b>为什么没有"私有根下的 data"这个候选</b>：公开数据可重建、私有数据不可丢，
 * 把前者嵌进后者会让"备份 {@code ~/.jujin-agent}"拖上十七 GB 的 {@code factor.db}（实测），
 * 也让"重置画像"顺手删掉全部行情。
 *
 * <h2>探针是内容探针，不是目录探针</h2>
 * "是不是数据根"按**内容**判定：有 {@link #MARKER}，或至少一个公开库文件（老数据根可能没有
 * marker）。版本高 → <b>拒绝启动</b>（别让旧二进制毁掉新数据）；无 marker 的有内容目录视作
 * 版本 0，由 {@link #initialize} 补写当前版本。
 *
 * <p>本类<b>只做决策、诊断，以及初始化空目录与 marker</b>；不再搬迁任何旧布局数据。
 */
public final class DataRootProbe {

    /** 公开数据根的覆盖变量（唯一定义在 {@link StoragePaths#ENV_DATA}，这里只是别名）。 */
    public static final String ENV_DATA = StoragePaths.ENV_DATA;
    /** 私有根的覆盖变量（同上，见 {@link StoragePaths#ENV_HOME}）。 */
    public static final String ENV_HOME = StoragePaths.ENV_HOME;

    /** 公开数据根上的 marker —— 内容探针，也是布局版本来源。 */
    public static final String MARKER = ".jujin-data-root";
    /** 当前布局版本。改动数据根内部结构时 +1。 */
    public static final int LAYOUT_VERSION = 1;

    /** 私有根目录名 —— **固定**，不随版本改名（改名会让"备份哪棵树"变成一道追忆题）。 */
    public static final String HOME_NAME = ".jujin-agent";
    /**
     * 曾经计划要改成的名字，**已撤案**。
     *
     * <p>这个常量只为一件事存在：{@code ~/.jujin8} 存在而 {@code ~/.jujin-agent} 不存在时**拒绝启动**。
     * 曾经有个版本在文档里建议用户 `mv ~/.jujin-agent ~/.jujin8`；照做过的机器，
     * 现在会拿到一个全新的空私有根，而账户库还躺在旧名字里 —— 那是"数据明明在，却看不见"的经典事故。
     * 程序不替人搬家，只把人拦住说清楚。真要改回来：{@code mv ~/.jujin8 ~/.jujin-agent}。
     */
    private static final String RETIRED_HOME_NAME = ".jujin8";

    private DataRootProbe() {}

    /** 一条问题。{@link Kind#fatal()} 为真的会让启动中止。 */
    public record Problem(Kind kind, String detail) {
        public enum Kind {
            /** 解析出的 APP 在构建产物里（{@code target/} 或 Maven 工程根）。 */
            APP_ROOT_IN_BUILD_DIR,
            /** 环境变量指向的目录还不存在 —— 首次启动会创建它。 */
            DATA_ROOT_MISSING,
            /** 公开数据根不可写 —— 不允许静默降级成只读，否则写失败会散落到各处。 */
            DATA_ROOT_NOT_WRITABLE,
            /** marker 里的布局版本比当前二进制新 —— 拒绝启动。 */
            LAYOUT_TOO_NEW,
            /** 发现已撤案的 {@code ~/.jujin8} —— 拒绝启动，避免对着空私有根重开一套账户。 */
            HOME_RETIRED_DIR,
            /**
             * 程序根下的 {@code data/} 是个**空壳**（目录在、没有 marker 也没有库）。
             *
             * <p>它不是数据根，只是以前某次启动建出来的空目录。必须说清楚"它不算数"，
             * 否则下次很容易被当成"已有数据"而把 JJ_DATA 挡在外面。
             */
            DATA_ROOT_EMPTY_SHELL,
            /**
             * 两处都有数据：程序根下的 {@code data/} 已初始化，同时又设了 {@code JJ_DATA}。
             * 本次按 {@code JJ_DATA} 走，app 里那份**没有**被用 —— 这件事必须说出来，
             * 否则用户会对着一个不生效的数据目录排查半天。
             */
            DATA_ROOT_IGNORED,
            /**
             * {@code JJ_DATA} 指向的目录没有数据（不存在或空壳），而程序根下的 data 已初始化。
             * 本次回退到 app data；不能继续使用空 env 目录，否则真实数据会被重新采集。
             */
            DATA_ROOT_ENV_EMPTY;

            /** 是否必须中止启动。 */
            public boolean fatal() {
                return this == DATA_ROOT_NOT_WRITABLE || this == LAYOUT_TOO_NEW
                    || this == HOME_RETIRED_DIR;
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
     * @param programRoot 程序根（生产传 {@link StoragePaths#app()}，本类不重复解析它）
     */
    public static Finding resolve(Function<String, String> env, Path userHome, Path appRoot) {
        var problems = new ArrayList<Problem>();
        var home = resolveHome(env, userHome, problems);
        var app = appRoot.toAbsolutePath().normalize();
        var data = resolveData(env, userHome, app, problems);

        if (isBuildDir(app)) {
            problems.add(new Problem(Problem.Kind.APP_ROOT_IN_BUILD_DIR,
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
     * @return true 表示本次写入/重写了 marker（首次启动，或 marker 已损坏）
     * @throws IOException 建目录失败。<b>不吞异常</b>：现在的 {@code ensureRoots()} 只 warn，
     *                     结果要等到开库才以 {@code SQLITE_CANTOPEN} 冒出来，根因完全丢失。
     */
    public static boolean initialize(Path dataRoot) throws IOException {
        Files.createDirectories(dataRoot);
        Path marker = dataRoot.resolve(MARKER);
        // 有 marker 且**读得出**才算就绪；读不出（空文件、被截断、手改坏）就重写 ——
        // 否则 readLayoutVersion() 永远返回 0，"版本过高拒绝启动"这道保护会一直失效。
        if (Files.isRegularFile(marker) && readLayoutVersion(dataRoot) > 0) return false;
        Files.writeString(marker, "layout=" + LAYOUT_VERSION + "\n"
            + "created_at=" + java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC) + "\n");
        return true;
    }

    // ── 内部 ────────────────────────────────────────────────

    private record Resolved<T>(Path path, T source) {}

    private static Resolved<StorageLayout.HomeSource> resolveHome(
            Function<String, String> env, Path userHome, List<Problem> problems) {
        String v = expand(env.apply(ENV_HOME), userHome);
        if (v != null) {
            return new Resolved<>(RootResolution.home(env, userHome), StorageLayout.HomeSource.ENV);
        }

        Path home = RootResolution.home(env, userHome);
        Path retired = userHome.resolve(RETIRED_HOME_NAME);
        // 只有一个名字。唯一例外是"有人真的按旧文档改过名" —— 那时**拦住**，
        // 而不是在旁边新建一个空私有根，让他的账户库从此看不见。
        if (!Files.isDirectory(home) && Files.isDirectory(retired)) {
            problems.add(new Problem(Problem.Kind.HOME_RETIRED_DIR,
                "发现 " + retired + "，但私有根固定是 " + home + "（改名方案已撤案）。"
                    + "现在启动会新建一个空私有根，原来的账户库/配置仍留在旧名字下。"
                    + "请先改回来： mv " + retired + " " + home
                    + "（或设 " + ENV_HOME + " 指向它）"));
        }
        return new Resolved<>(home, StorageLayout.HomeSource.DEFAULT_HOME);
    }

    /**
     * 定公开数据根。
     *
     * <h3>规则（默认自包含，显式指定优先）</h3>
     * <ol>
     *   <li>{@code JJ_DATA} 已初始化 → 用它；它代表"人明确说了数据在哪"，
     *       不该被一个历史遗留目录静默盖掉。</li>
     *   <li>{@code JJ_DATA} 指向空目录/不存在，但程序根下的 {@code data/} 已初始化
     *       → 回退 app data，并把这件事告警出来。</li>
     *   <li>两处都没有数据 → 用显式 {@code JJ_DATA} 作为首次初始化目标；
     *       没设 {@code JJ_DATA} 才在程序根下的 {@code data/} 初始化。</li>
     * </ol>
     *
     * <h3>为什么必须区分"目录存在"和"已初始化"</h3>
     * {@code ensureRoots()} 曾经无条件建 程序根下的 {@code data/}，于是"目录存在"恒为真：
     * 把它当成"已有数据"，18G 真实数据就永远看不见，还会触发重采。
     * 现在只有**含 marker 或至少一个库文件**才算已初始化；空目录算空壳，明确报出来。
     */
    private static Resolved<StorageLayout.DataSource> resolveData(
            Function<String, String> env, Path userHome, Path app, List<Problem> problems) {
        Path appData = app.resolve("data");
        boolean appInitialized = isInitialized(appData);

        String v = expand(env.apply(ENV_DATA), userHome);
        if (v != null) {
            Path p = RootResolution.data(env, userHome, app);   // 同一份展开规则（~ 等）
            boolean envInitialized = isInitialized(p);
            if (envInitialized) {
                if (appInitialized && !p.equals(appData)) {
                    problems.add(new Problem(Problem.Kind.DATA_ROOT_IGNORED,
                        appData + " 也是已初始化的数据根，但本次按 " + ENV_DATA + " 用 " + p
                            + " —— app 里那份不会被读也不会被写"));
                }
                return new Resolved<>(p, StorageLayout.DataSource.ENV);
            }
            // env 目录没数据：先看 app data，避免空 env 把真实数据重新采集。
            if (appInitialized) {
                problems.add(new Problem(Problem.Kind.DATA_ROOT_ENV_EMPTY,
                    ENV_DATA + " 指向 " + p + "，但该目录"
                        + (Files.exists(p) ? "没有数据" : "不存在")
                        + " —— 本次改用已初始化的 " + appData
                        + "；如确实要用 env 根，请先把数据放进去或显式迁移"));
                return new Resolved<>(appData, StorageLayout.DataSource.APP_DATA);
            }
            if (!Files.exists(p)) {
                problems.add(new Problem(Problem.Kind.DATA_ROOT_MISSING,
                    ENV_DATA + " 指向 " + p + "，该目录尚不存在 —— 首次启动会初始化"));
            }
            return new Resolved<>(p, StorageLayout.DataSource.ENV);
        }

        if (appInitialized) {
            return new Resolved<>(appData, StorageLayout.DataSource.APP_DATA);
        }
        if (Files.isDirectory(appData)) {
            problems.add(new Problem(Problem.Kind.DATA_ROOT_EMPTY_SHELL,
                appData + " 存在但没有 marker 也没有库 —— 按未初始化处理，直接在上面初始化"));
        }
        return new Resolved<>(appData, StorageLayout.DataSource.APP_DATA);
    }

    /** 这个目录**是不是**一个数据根：有 marker，或者至少有一个公开库文件（含旧布局的库）。 */
    public static boolean isInitialized(Path dataRoot) {
        if (dataRoot == null || !Files.isDirectory(dataRoot)) return false;
        if (Files.isRegularFile(dataRoot.resolve(MARKER))) return true;
        for (String db : com.jujin.agent.config.StoragePaths.PUBLIC_DBS) {
            if (Files.isRegularFile(dataRoot.resolve(db))) return true;
        }
        // 旧 5 库布局也算"已初始化"：不能因为缺 reference.db 就把它当空目录，
        // 否则探查会悄悄换到另一个根，旧数据永远看不到。真正的拒绝启动在
        // PublicDatabases.bootstrapAll() → LegacyLayoutGuard。
        for (String db : com.jujin.agent.config.StoragePaths.LEGACY_PUBLIC_DBS) {
            if (Files.isRegularFile(dataRoot.resolve(db))) return true;
        }
        return false;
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
        return RootResolution.expand(raw, userHome);   // 规则唯一一份
    }
}
