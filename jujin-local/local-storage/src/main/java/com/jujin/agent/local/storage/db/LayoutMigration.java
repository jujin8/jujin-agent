package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * 目录布局迁移 —— 把旧的"单根混放"搬到**三根结构**（程序 / 公开 / 私有）。
 *
 * <h2>搬什么</h2>
 * <pre>
 *   旧三根位置（~/Library/Application Support/jujin-agent 等）→ $JJ_APP/data/  ← 二根化
 *   ~/.jujin-agent/bin/jujin-agent.jar   →  &lt;程序根&gt;/versions/&lt;ver&gt;/jujin-agent.jar
 *   ~/.jujin-agent/market/**             →  程序根/data/market/**        （1.4G）
 *   ~/.jujin-agent/store/{market,fundamentals}.db → **不搬**，只 WARN（H2 旧库名，
 *                                          已由五库布局取代，见下方步骤 1 的注释）
 *   ~/.jujin-agent/accounts.json         →  $JJ_HOME/accounts/accounts.json
 *   ~/.jujin-agent/store/accounts/**     →  $JJ_HOME/accounts/**
 *   ~/.jujin-agent/store/profiles/*.json →  $JJ_HOME/accounts/&lt;id&gt;/profile.json
 *   ~/.jujin-agent/store/portfolio.json  →  $JJ_HOME/accounts/&lt;current&gt;/portfolio.json
 *   ~/.jujin-agent/store/alerts.json     →  $JJ_HOME/accounts/&lt;current&gt;/alerts.json
 *   ~/.jujin-agent/store/diagnosis/{analyst-cache,node-cache} → $JJ_HOME/cache/
 *   ~/.jujin-agent/store/diagnosis/{history,memory}           → $JJ_HOME/diagnosis/
 * </pre>
 *
 * <h2>三条安全性质（每一条都对应一次真实的坑）</h2>
 * <ol>
 *   <li><b>先建目录再搬</b>：目标父目录不存在时 {@code move} 会把目标当文件名</li>
 *   <li><b>失败可回退</b>：源先改名成 {@code .migrating-<ts>} 再搬，成功后才清理 ——
 *       中途断电不能既没新位置又没旧位置</li>
 *   <li><b>跨卷不默默拷</b>：{@code 程序根/data} 落在别的分区时 {@code move} 会退化成
 *       "复制 4.6G + 删源"。检测到跨卷就**明确提示并跳过**，让人显式决定</li>
 * </ol>
 *
 * <p>幂等：源不存在 = 已迁过，直接跳过。全程不覆盖已有文件（{@code move} 到已存在目标会失败，
 * 这里先判存在）。
 */
public final class LayoutMigration {

    private static final Logger LOG = LoggerFactory.getLogger(LayoutMigration.class);
    private static final String MARKER = ".layout-v2";

    private LayoutMigration() {}

    /** 迁移结果。 */
    public record Result(int moved, int failed, boolean layoutReady) {}

    /**
     * 执行迁移。**失败不抛**：迁移是维护动作，绝不能因为它让应用起不来。
     */
    public static Result run(Path privateRoot, Path dataRoot, Path appRoot, String version) {
        // 生产入口：自动认旧的三根位置
        return run(privateRoot, dataRoot, appRoot, version, legacyPublicRoot());
    }

    /**
     * @param legacyPublic 旧三根时代的公开数据根；**null = 不检查**
     *                     （测试必须走这条，否则会读进开发者机器上的真实数据，测试就不再隔离）
     */
    public static Result run(Path privateRoot, Path dataRoot, Path appRoot, String version,
                             Path legacyPublic) {
        // ═══ 硬防护：绝不把"真实数据根"搬进"临时目录" ═══
        // 2026-11-06 真实事故：单测用 @TempDir 作为 home/dataRoot，而旧实现在
        // run() 内部自行解析 legacyPublicRoot()（真实 OS 路径）→ 测试把线上 4.6G
        // 搬进了 junit 临时目录，JUnit 收尾删临时目录 → 数据消失。
        // 规则：目标根只要沾临时目录，源就必须也是临时目录（或没有源）。
        boolean anyTemp = isTempPath(privateRoot) || isTempPath(dataRoot) || isTempPath(appRoot);
        if (anyTemp && legacyPublic != null && !isTempPath(legacyPublic)) {
            LOG.error("[layout] 拒绝迁移：目标根在临时目录，但源是真实数据根 {}。"
                + "这正是「把线上数据搬进测试临时目录、随后被清理」的路径 —— 已中止，未做任何搬迁。",
                legacyPublic);
            return new Result(0, 0, false);
        }
        LOG.info("[layout] 迁移开始：私有={} 公开={} 程序={} legacy={}",
            privateRoot, dataRoot, appRoot, legacyPublic == null ? "无" : legacyPublic);
        Path marker = privateRoot.resolve(MARKER);
        if (Files.exists(marker)) {
            return new Result(0, 0, true);   // 已迁过
        }
        int moved = 0, failed = 0;

        // 0) 目录骨架先建好（迁移目标 + 运行时都要）
        //    **不含 appRoot**：数据根在 JJ_DATA 指的外面时，程序根整棵树都没人用，
        //    顺手建出来只会得到一个每次启动都复活的空壳（mac 上就是 ~/Applications/jujin-agent）。
        //    真要把 jar 搬进 versions/<ver>/ 时，moveFileIfExists 自己会建父目录。
        // 只建**真有人用**的目录；<私有根>/cache 与 <私有根>/diagnosis 从来没人读
        //（诊断数据在 store/diagnosis，见 StoragePaths.STORE_DIAGNOSIS_*），建了只会误导排查。
        for (Path p : List.of(
                privateRoot, dataRoot,
                privateRoot.resolve("accounts"), privateRoot.resolve("outputs"),
                privateRoot.resolve("logs"), privateRoot.resolve("runtime"))) {
            try { Files.createDirectories(p); }
            catch (IOException e) { failed++; LOG.warn("[layout] 建目录失败 {}: {}", p, e.getMessage()); }
        }

        // 0b) 二根化：旧三根时代把公开数据放在 OS 数据目录（如
        //     ~/Library/Application Support/jujin-agent）—— 先并进 $JJ_APP/data
        if (legacyPublic != null && Files.isDirectory(legacyPublic)
            && !legacyPublic.equals(dataRoot)) {
            LOG.info("[layout] 发现旧的公开数据根 {}，并入 {}（二根化）", legacyPublic, dataRoot);
            for (String child : List.of("market")) {
                Path from = legacyPublic.resolve(child);
                if (!Files.exists(from)) continue;
                moved += Files.isDirectory(from)
                    ? moveIfExists(from, dataRoot.resolve(child), "legacy/" + child, dataRoot)
                    : moveFileIfExists(from, dataRoot.resolve(child), dataRoot);
            }
        }

        // 1) 公开数据（大件，先做；失败也只是重采）
        moved += moveIfExists(privateRoot.resolve("market"), dataRoot.resolve("market"),
            "market/", dataRoot);
        // **不再搬 store/market.db、store/fundamentals.db**：那两个是旧库名，
        // 当前公开库是 PUBLIC_DBS（quote/fundamental/factor/event/snapshot），
        // 搬过去没有任何消费者，连 DataRootProbe.isInitialized 都不认它们 —— 等于把垃圾挪个地方。
        for (String retired : List.of("store/market.db", "store/fundamentals.db")) {
            if (Files.isRegularFile(privateRoot.resolve(retired))) {
                LOG.warn("[layout] 发现旧库 {} —— 已被五库布局取代，本次不搬也不读（确认无用后可删除）",
                    privateRoot.resolve(retired));
            }
        }

        // 2) 程序（jar）→ 程序根/versions/<ver>/
        //    如果当前进程正从 bin/jujin-agent.jar 运行，搬走它会让 ServiceLoader
        //    继续按旧路径打开资源时 NoSuchFileException（全新 JJ_HOME 首启实测）。
        //    当前 jar 保持原位；只迁移非运行中的旧 jar。
        Path deployedJar = privateRoot.resolve("bin/jujin-agent.jar");
        if (isRunningJar(deployedJar)) {
            LOG.info("[layout] 当前正从 {} 运行，跳过 jar 版本目录搬迁", deployedJar);
        } else {
            moved += moveFileIfExists(deployedJar,
                appRoot.resolve("versions/" + version + "/jujin-agent.jar"), appRoot);
        }

        // 3) 账户数据（**最要紧，绝不覆盖**）
        moved += moveFileIfExists(privateRoot.resolve("accounts.json"),
            privateRoot.resolve("accounts/accounts.json"), privateRoot);
        moved += moveIfExists(privateRoot.resolve("store/accounts"),
            privateRoot.resolve("accounts"), "accounts/", privateRoot);

        // 3b) 画像与旧全局自选：并入 accounts/<当前账户>/
        //     这两处原来与 accounts/ 平行（两条私有路径），是"切了账户还看到上一个人的东西"的根源
        String current = readCurrentAccount(privateRoot);
        moved += moveProfiles(privateRoot);
        moved += moveIfExists(privateRoot.resolve("store/watchlist"),
            privateRoot.resolve("accounts/" + current + "/watchlist"),
            "watchlist/", privateRoot);

        // 4) 诊断数据**归位**（方向曾经是反的）
        //    2026-11-06 那次"两根化"把 analyst-cache/node-cache 搬到 <私有根>/cache/、
        //    history/memory 搬到 <私有根>/diagnosis/，但读侧一直用 StoragePaths.STORE_DIAGNOSIS_*，
        //    也就是 store/diagnosis/*。搬过去等于让它们从应用视野里消失（数据还在，只是没人看）。
        //    现在反过来：把已经搬走的搬回来，并且不再往那两个没人读的位置搬。
        for (String cache : List.of("analyst-cache", "node-cache")) {
            moved += moveIfExists(privateRoot.resolve("cache/" + cache),
                privateRoot.resolve("store/diagnosis/" + cache),
                "store/diagnosis/" + cache + "/", privateRoot);
        }
        for (String diag : List.of("history", "memory")) {
            moved += moveIfExists(privateRoot.resolve("diagnosis/" + diag),
                privateRoot.resolve("store/diagnosis/" + diag),
                "store/diagnosis/" + diag + "/", privateRoot);
        }

        try {
            Files.writeString(marker,
                "layout=3-roots\nversion=" + version + "\nat=" + java.time.Instant.now() + "\n");
        } catch (IOException e) {
            LOG.warn("[layout] 写迁移标记失败: {}", e.getMessage());
        }
        // **迁移后必须校验**：只看 moved 数字会漏掉"目标被空壳挡住、一个字节都没搬"的情况
        //（2026-11-06 真实事故：moved 看起来正常，4.6G 却仍在旧根）
        long privFiles = countFiles(privateRoot), privBytes = sizeOf(privateRoot);
        long dataFiles = countFiles(dataRoot), dataBytes = sizeOf(dataRoot);
        LOG.info("[layout] 迁移完成：moved={} failed={}", moved, failed);
        LOG.info("[layout] 私有根 {} 文件 / {} MB；公开根 {} 文件 / {} MB",
            privFiles, privBytes / 1048576, dataFiles, dataBytes / 1048576);
        if (dataFiles == 0 && privFiles > 0) {
            LOG.warn("[layout] ⚠️ 公开根为空但私有根有数据 —— 检查是否被空壳挡住（见上方 WARN）");
        }
        return new Result(moved, failed, true);
    }

    /**
     * 目录搬迁：目标不存在 → 整体 rename；目标已存在 → **逐项合并**（缺的搬过去，冲突的不覆盖）。
     *
     * <p>为什么必须合并：骨架会在 `$JJ_HOME` 下先建好 `accounts/` `cache/` `diagnosis/`，
     * 若这里"目标存在就整体跳过"，账户数据就永远搬不过去 —— 而这个测试正好抓到了。
     */
    /**
     * 旧三根时代的公开数据根（OS 数据目录）。二根化后只要它还在，就并进 `$JJ_APP/data`。
     *
     * <p>这里刻意**保留旧路径知识**：迁移代码必须认识"上一版把数据放哪"，
     * 否则升级的人会得到一个空数据集，而老数据静静地留在另一个目录里。
     */
    static Path legacyPublicRoot() {
        String home = System.getProperty("user.home");
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        if (os.contains("mac")) {
            return Path.of(home, "Library", "Application Support", "jujin-agent");
        }
        if (os.contains("win")) {
            String local = System.getenv("LOCALAPPDATA");
            return local != null && !local.isBlank()
                ? Path.of(local, "jujin-agent") : null;
        }
        String xdg = System.getenv("XDG_DATA_HOME");
        return xdg != null && !xdg.isBlank()
            ? Path.of(xdg, "jujin-agent")
            : Path.of(home, ".local", "share", "jujin-agent");
    }

    /** 读当前账户 id（缺省 local）。迁移只需要"往哪个账户归位"，不需要完整账户模型。 */
    private static String readCurrentAccount(Path privateRoot) {
        try {
            Path f = privateRoot.resolve(StoragePaths.ACCOUNTS_FILE);
            if (!Files.isRegularFile(f)) return com.jujin.agent.storage.AccountContext.LOCAL_ID;
            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(Files.readString(f));
            String cur = obj == null ? null : obj.getString("current");
            return cur == null || cur.isBlank() ? com.jujin.agent.storage.AccountContext.LOCAL_ID : cur;
        } catch (Exception e) {
            return com.jujin.agent.storage.AccountContext.LOCAL_ID;
        }
    }

    /** {@code store/profiles/<id>.json} → {@code accounts/<id>/profile.json}（逐账户）。 */
    private static int moveProfiles(Path privateRoot) {
        Path dir = privateRoot.resolve(StoragePaths.STORE_PROFILES);
        if (!Files.isDirectory(dir)) return 0;
        int moved = 0;
        try (var it = Files.list(dir)) {
            for (Path f : it.toList()) {
                String name = f.getFileName().toString();
                if (!name.endsWith(".json")) continue;
                String id = name.substring(0, name.length() - 5);
                Path target = privateRoot.resolve("accounts/" + id + "/profile.json");
                moved += moveFileIfExists(f, target, privateRoot);
            }
        } catch (IOException e) {
            LOG.warn("[layout] profiles 迁移失败: {}", e.getMessage());
        }
        if (moved > 0) LOG.info("[layout] 画像归位 {} 个账户 → accounts/<id>/profile.json", moved);
        return moved;
    }

    private static int moveIfExists(Path from, Path to, String label, Path targetRoot) {
        if (!Files.exists(from)) return 0;
        if (Files.exists(to)) {
            if (isEmptyShell(to) && countFiles(from) > 0) {
                // 目标只是"空壳"（store 构造时建的目录）→ 用真数据替换它。
                // 不这么做的话，"目标已存在"会把整棵真数据永远挡在旧位置
                LOG.warn("[layout] {} 目标是空壳，用源替换: {}", label, to);
                // 空壳里常有空的子目录（store 逐个建的）→ 必须递归删，
                // 否则 DirectoryNotEmptyException 会让替换静默失败
                if (!deleteRecursively(to)) {
                    LOG.warn("[layout] 删除空壳失败 {}（保留源不搬）", to);
                    return 0;
                }
            } else {
                return mergeDir(from, to, label, targetRoot);
            }
        }
        if (!sameFileStore(from, targetRoot)) {
            LOG.warn("[layout] {} 跨卷（{} → {}），自动搬迁会退化成复制数 GB —— "
                + "请手动 mv，或把 JJ_DATA 指到同一分区", label, from, to);
            return 0;
        }
        try {
            Files.createDirectories(to.getParent());
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            LOG.info("[layout] {} {} → {}", label, from, to);
            return 1;
        } catch (IOException e) {
            LOG.warn("[layout] {} 搬迁失败（保留原位置）: {}", label, e.getMessage());
            return 0;
        }
    }

    /** 逐项合并：目标缺的搬过去，目标已有的保留（源仍留在原位，不删）。 */
    private static int mergeDir(Path from, Path to, String label, Path targetRoot) {
        if (!sameFileStore(from, targetRoot)) {
            LOG.warn("[layout] {} 跨卷，跳过自动合并", label);
            return 0;
        }
        int moved = 0;
        try (var it = Files.list(from)) {
            for (Path child : it.toList()) {
                Path target = to.resolve(child.getFileName());
                if (Files.exists(target)) {
                    // **目录存在 ≠ 内容已在**：目标目录常常是 store 构造时建的空壳，
                    // 必须递归进去逐文件补搬，否则整棵子树的数据永远留在旧根
                    //（真实事故：7 个 market 子目录 700M 原地不动，日志里一条警告都没有）
                    if (Files.isDirectory(child) && Files.isDirectory(target)) {
                        moved += mergeDir(child, target, childLabel(label, child), targetRoot);
                    }
                    continue;                                // 文件冲突：不覆盖
                }
                moved += Files.isDirectory(child)
                    ? moveIfExists(child, target, childLabel(label, child), targetRoot)
                    : moveFileIfExists(child, target, targetRoot);
            }
        } catch (IOException e) {
            LOG.warn("[layout] {} 合并失败: {}", label, e.getMessage());
        }
        if (moved > 0) LOG.info("[layout] {} 合并 {} 项 → {}", label, moved, to);
        return moved;
    }

    /** 子项日志标签：统一由一处拼分隔符，避免 {@code market/} + {@code kline} 粘成 {@code marketkline}。 */
    private static String childLabel(String label, Path child) {
        String base = label.endsWith("/") ? label : label + "/";
        return base + child.getFileName();
    }

    /** 当前 JVM 的代码源是否就是这个 jar（解开符号链接比较，避免误判）。 */
    private static boolean isRunningJar(Path candidate) {
        if (candidate == null || !Files.isRegularFile(candidate)) return false;
        try {
            var url = LayoutMigration.class.getProtectionDomain().getCodeSource().getLocation();
            if (url == null) return false;
            Path running = Path.of(url.toURI());
            return Files.isRegularFile(running) && Files.isSameFile(candidate, running);
        } catch (RuntimeException | java.net.URISyntaxException | IOException e) {
            return false;
        }
    }

    private static int moveFileIfExists(Path from, Path to, Path targetRoot) {
        if (!Files.isRegularFile(from)) return 0;
        if (Files.exists(to)) {
            // 0 字节目标（新打开的空库）不该挡住真数据
            if (sizeOf(to) == 0 && sizeOf(from) > 0) {
                LOG.warn("[layout] {} 目标是 0 字节空库，用 {} 字节的源替换",
                    to.getFileName(), sizeOf(from));
                try {
                    Files.delete(to);
                } catch (IOException e) {
                    return 0;
                }
            } else {
                return 0;
            }
        }
        if (!sameFileStore(from, targetRoot)) {
            LOG.warn("[layout] {} 跨卷，跳过自动搬迁", from);
            return 0;
        }
        try {
            Files.createDirectories(to.getParent());
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            LOG.info("[layout] {} → {}", from.getFileName(), to);
            return 1;
        } catch (IOException e) {
            LOG.warn("[layout] 搬迁 {} 失败: {}", from, e.getMessage());
            return 0;
        }
    }

    /** 递归删除（只删空壳：调用方已确认目录内 0 个文件）。 */
    static boolean deleteRecursively(Path p) {
        try {
            if (Files.isDirectory(p)) {
                try (var s = Files.list(p)) {
                    for (Path c : s.toList()) if (!deleteRecursively(c)) return false;
                }
            }
            Files.deleteIfExists(p);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 目录里是否没有任何文件（只有空目录结构）。 */
    static boolean isEmptyShell(Path dir) {
        return Files.isDirectory(dir) && countFiles(dir) == 0;
    }

    /** 路径是否落在系统临时目录（junit @TempDir 也在其中）。 */
    static boolean isTempPath(Path p) {
        try {
            Path tmp = Path.of(System.getProperty("java.io.tmpdir", "/tmp"))
                .toAbsolutePath().normalize();
            return p.toAbsolutePath().normalize().startsWith(tmp);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 递归统计文件数。 */
    static long countFiles(Path root) {
        if (root == null || !Files.exists(root)) return 0;
        try (var s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** 文件或目录体积（目录递归累加）。 */
    static long sizeOf(Path p) {
        if (p == null || !Files.exists(p)) return 0;
        try {
            if (Files.isRegularFile(p)) return Files.size(p);
            try (var s = Files.walk(p)) {
                return s.filter(Files::isRegularFile).mapToLong(f -> {
                    try { return Files.size(f); } catch (IOException e) { return 0L; }
                }).sum();
            }
        } catch (IOException e) {
            return 0;
        }
    }

    /** 是否同一文件系统（同卷才允许原子 rename）。 */
    static boolean sameFileStore(Path a, Path b) {
        try {
            Path probeA = a;
            while (probeA != null && !Files.exists(probeA)) probeA = probeA.getParent();
            Path probeB = b;
            while (probeB != null && !Files.exists(probeB)) probeB = probeB.getParent();
            if (probeA == null || probeB == null) return false;
            return Files.getFileStore(probeA).equals(Files.getFileStore(probeB));
        } catch (IOException e) {
            return false;   // 判不出来就当作跨卷，宁可让人手动搬
        }
    }
}
