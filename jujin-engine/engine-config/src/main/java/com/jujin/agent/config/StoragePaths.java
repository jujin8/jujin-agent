package com.jujin.agent.config;

import java.nio.file.Path;

/**
 * 统一存储路径常量 — 与 {@code STORAGE.md} 文档保持同步。
 *
 * <h2>目录结构（按内容生命周期分层）</h2>
 * <pre>{@code
 * ~/.jujin-agent/                 # 私有根：config / accounts / sessions / runtime / outputs / logs
 * <JJ_DATA>/                      # 公开根：quote.db / reference.db / factor.db（四库布局 = +账户库）
 * }</pre>
 *
 * <p>2026-11 起：原 fundamental.db / event.db / snapshot.db 合并为 {@code reference.db}
 * （旧名字保留为 deprecated 别名）。旧数据根不会被自动迁移 —— 启动时若检测到旧库
 * 且没有 reference.db，会硬失败并提示用 {@code scripts/migrate-four-db.sh} 在副本上迁移。
 *
 * <h2>分层说明</h2>
 * <table>
 * <tr><th>层</th><th>生命周期</th><th>可丢？</th><th>说明</th></tr>
 * <tr><td>{@code config.json}</td><td>部署时设定</td><td>否</td><td>LLM key、DB 连接、调度参数</td></tr>
 * <tr><td>{@code market/}</td><td>按需采集，随时重建</td><td>可</td><td>K线、新闻、资金流等外部数据</td></tr>
 * <tr><td>{@code store/}</td><td>随使用演化，永久保留</td><td>不可</td><td>自选、画像、诊断历史、记忆、账户库</td></tr>
 * <tr><td>{@code runtime/}</td><td>24h TTL</td><td>可</td><td>检查点、回填进度</td></tr>
 * <tr><td>{@code outputs/}</td><td>按需重新计算</td><td>可</td><td>回测结果、批量评分、推荐</td></tr>
 * <tr><td>{@code logs/}</td><td>30天轮转</td><td>可</td><td>应用日志、调度日志、回测日志</td></tr>
 * </table>
 *
 * <h2>命名规则</h2>
 * <ul>
 *   <li>{@code M = CN | US | HK} — 市场代码</li>
 *   <li>{@code C} — 股票代码（如 600519、AAPL、00700）</li>
 *   <li>{@code S} — 策略风格（如 momentum、value、garp、quant）</li>
 *   <li>{@code T} — 板块类型（industry | concept）</li>
 *   <li>{@code K线文件 suffix} — 日线无后缀、周线 {@code _W}、月线 {@code _M}</li>
 * </ul>
 *
 * <h2>使用方式</h2>
 * IoC 注入（推荐）：
 * <pre>{@code
 * baseDir.resolve(StoragePaths.MARKET_KLINE)
 * }</pre>
 * 静态工具类：
 * <pre>{@code
 * StoragePaths.home().resolve(StoragePaths.RUNTIME_CHECKPOINT)
 * }</pre>
 *
 * @see <a href="file:../../../../../../../../../../../STORAGE.md">STORAGE.md</a>
 */
public final class StoragePaths {

    private StoragePaths() {}

    /**
     * **私有根**（`JJ_HOME`）—— 用户目录下的 `.jujin-agent`。
     *
     * <p>只放**用户私有、不可重建**的东西：配置、账户库、产物、缓存、日志、运行时。
     * 实测 148M（去掉可轮转的 logs 只剩 21M）—— 所以"备份"只需要拷这一棵树。
     */
    private static volatile Path home = resolveHome();

    /** 私有根（设计说明见上方注释）。 */
    public static Path home() { return home; }


    /**
     * **程序根** —— jar 所在目录（`<app>/versions/<ver>/x.jar` 时取其两级上）。
     *
     * <p>没有写死的安装位置：拷贝到哪就在哪运行。升级形态仍是
     * 换 `versions/<ver>` + 改 `current` 链接，公开数据在 `<app>/data` 原地不动。
     */
    private static volatile Path app = resolveApp();

    /** 程序根（设计说明见上方注释）。 */
    public static Path app() { return app; }

    /**
     * **公开数据目录** —— 程序根下的 {@code data/}（与 {@code versions/} 平级）。
     *
     * <p><b>为什么在程序根下、且必须与 {@code versions/} 平级</b>：
     * 升级 = 换 {@code versions/<ver>} + 改 {@code current} 链接，{@code data/} 原地不动。
     * 若数据嵌在版本目录里，每次升级都得到一个空数据集 —— 等于让用户重采 60 分钟。
     *
     * <p><b>为什么不再单独一个根</b>（2026-11-06 由三根改两根）：
     * 少一个根、少一个环境变量、少一类跨根迁移（跨卷会退化成拷 4.6G）。
     * 代价是**程序根必须可写** —— 所以明确不支持 sudo 装到系统目录；
     * 真要支持系统级安装，公开数据就得搬出去。
     *
     * <p>仍与私有根分开（2026-11-10 实测：公开根 18G vs 私有根 14M）：账户库/产物要能整个备份，
     * 而这份"删了能重采"的数据不该进备份。
     */
    private static volatile Path data = resolveDataRoot();

    /** 公开数据根（设计说明见上方注释）。 */
    public static Path data() { return data; }

    /**
     * 已安装的布局；{@code null} 表示还没探查过（用默认值）。
     */
    private static volatile StorageLayout installedLayout;

    /**
     * **一次性**安装探查结果 —— 启动引导的第 0 步，必须在建容器之前调。
     *
     * <p>为什么要有这个入口：三个根原本是 {@code static final}，在类初始化时按环境变量
     * 求值一次，事后既改不了也说不清"为什么是这个目录"。探查（{@link DataRootProbe}）
     * 需要读到真实文件系统才知道该用哪个根，而那不是静态初始化能做的事。
     *
     * <p><b>只允许安装一次</b>：第二次直接抛异常。否则"到底哪个根生效"会随调用顺序变化，
     * 比出错更难查——这正是把决策收敛成单点要付出的代价，也是它的价值。
     *
     * @throws IllegalStateException 已经安装过
     */
    public static synchronized void install(StorageLayout layout) {
        if (layout == null) throw new IllegalArgumentException("layout 不能为 null");
        if (installedLayout != null) {
            throw new IllegalStateException("StorageLayout 已安装过（" + installedLayout.describe()
                + "），不允许重复安装为 " + layout.describe());
        }
        home = layout.home();
        app = layout.app();
        data = layout.data();
        installedLayout = layout;
    }

    /** 私有根环境变量名（备份/迁移/多实例/测试隔离都靠它）。 */
    public static final String ENV_HOME = "JJ_HOME";
    /**
     * 公开数据根环境变量名 —— **显式优先**，一设就生效。
     *
     * <p>为什么 {@link #data()} 自己也读它：只有启动引导会跑 {@code DataRootProbe}，
     * 而测试、工具、命令行子命令都不经过引导。若 env 只在探查器里读，这些路径就会
     * 静默用回 {@code <程序根>/data} —— 写测试时表现为"往源码树里拉数据"。
     * 一处定义、两处读取（{@code DataRootProbe} 的规则见那里），比各读各的安全。
     */
    public static final String ENV_DATA = "JJ_DATA";

    /** 公开数据根的初始值：{@code JJ_DATA} 优先，否则 {@code <程序根>/data}（规则同在 RootResolution）。 */
    private static Path resolveDataRoot() {
        return RootResolution.data(EnvCascade::resolve,
            Path.of(System.getProperty("user.home")), app);
    }

    private static Path resolveHome() {
        // 规则只有一份（RootResolution）；这里再写一遍就会出现"-D 改了探针没改静态块"那种分叉
        return RootResolution.home(EnvCascade::resolve,
            Path.of(System.getProperty("user.home")));
    }


    /**
     * 程序根 = **你把这个 jar 拷到哪里、就在哪里运行**。
     *
     * <h3>为什么不再有一个写死的安装路径</h3>
     * 以前是 mac {@code ~/Applications/jujin-agent} / linux {@code ~/.local/opt/jujin-agent}。
     * 那个路径没人装过，却每次启动都被建出来（空壳），还反过来影响"数据根存在吗"的判断。
     * 自包含的意思是"搬到哪都一样能跑"，那就没有理由替用户规定一个家。
     *
     * <h3>推导规则</h3>
     * <ul>
     *   <li>{@code <dir>/jujin-agent.jar} → 程序根 = {@code <dir>}</li>
     *   <li>{@code <app>/versions/<ver>/jujin-agent.jar} → 程序根 = {@code <app>}
     *       （公开数据必须跨版本存活，不能跟着版本目录走）</li>
     *   <li>不是从 jar 跑（IDE / classes 目录 / 测试）→ 用当前工作目录，
     *       正是"你在哪运行"（测试里由 surefire 的 {@code JJ_DATA} 固定数据位置）</li>
     * </ul>
     *
     * <p><b>没有 {@code JJ_APP} 了</b>：程序根不该由人配置（配置错=数据落错地方），
     * 它只由"这份代码在哪"决定。需要固定公开数据位置时用 {@code JJ_DATA}，那才是数据的事。
     */
    private static Path resolveApp() {
        Path derived = appRootOf(ownCodeSource());
        if (derived != null) return derived;
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    /** 解开父目录里的符号链接（失败就退回规范化绝对路径）。 */
    private static Path canonical(Path file) {
        try {
            return file.toRealPath();
        } catch (java.io.IOException e) {
            return file.toAbsolutePath().normalize();
        }
    }

    /** 本类自己的代码位置（jar 或 classes 目录）；拿不到返回 null。 */
    private static Path ownCodeSource() {
        try {
            var url = StoragePaths.class.getProtectionDomain().getCodeSource().getLocation();
            return url == null ? null : Path.of(url.toURI());
        } catch (RuntimeException | java.net.URISyntaxException e) {
            return null;
        }
    }

    /**
     * 由代码位置推程序根 —— **纯函数**，便于为每条拷贝形态钉死行为。
     *
     * @return {@code null} 表示"不是从 jar 跑的"，交给调用方回退到工作目录
     */
    static Path appRootOf(Path codeSource) {
        if (codeSource == null || !java.nio.file.Files.isRegularFile(codeSource)) return null;
        // **先解开符号链接**：安装布局是 <app>/current → versions/<ver>，
        // 用户通常 `java -jar <app>/current/jujin-agent.jar`。不解链接就会算出
        // app=<app>/current，公开数据落进 current/data —— 换个版本数据就"没了"。
        Path real = canonical(codeSource);
        Path dir = real.getParent();
        if (dir == null) return null;
        Path parent = dir.getParent();
        if (parent != null && parent.getFileName() != null
                && "versions".equals(parent.getFileName().toString())) {
            Path app = parent.getParent();                 // <app>/versions/<ver>/x.jar → <app>
            return app == null ? dir : app;
        }
        return dir;
    }

    // ═══════════════════════════════════════════════════════════
    // 公开库文件名 —— **按数据性质切分**（2026-11-06 定稿）
    //
    // 命名六条规矩（改动前先读）：
    //   1. **语义变了必须换名** —— 旧的 market.db 装的是 daily_chunk 快照，
    //      新库改用 quote.db；同名不同义会让旧文件被静默当成新库
    //   2. 库名精确等于内容（不能让名字承诺多于实际）
    //   3. 库名不得与其中表名重复（故叫 quote 而非 bars）
    //   4. 单数、小写、无下划线、无版本号（版本交给 _migrations）
    //   5. 名字要能回答"删了会怎样"
    //   6. 业务域词留给目录，词义留给文件名
    // ═══════════════════════════════════════════════════════════

    /** 日频行情（时序，全历史）：bars / adj_factor / market_context。 */
    public static final String DB_QUOTE = "quote.db";
    /**
     * **参考数据**（2026-11 四库布局）：原 fundamental / event / snapshot 三库合并。
     *
     * <p>表：fin_data、news、announcements、valuation、margin、fundflow、consensus、
     * sector_snapshot、sector_heat。合并理由：这三类都是"外部事实"，写入节奏慢、
     * 保留期按日/季滚动，分开建库只多三份连接池与三套迁移账本。
     *
     * <p>reference 同时是 **freeway 主库**（{@code freeway.db.url} 指向它）。
     */
    public static final String DB_REFERENCE = "reference.db";
    /**
     * @deprecated 旧 5 库布局的名字；自四库布局起指向 {@link #DB_REFERENCE}。
     *             保留是为了让大量既有调用方不必同时改（读到的表都在 reference 里）。
     */
    @Deprecated
    public static final String DB_FUNDAMENTAL = DB_REFERENCE;
    /** 批量重算的派生值（全历史）：precomputed_factors(_v2) / tech_indicators(_v2)。 */
    public static final String DB_FACTOR = "factor.db";
    /** @deprecated 同 {@link #DB_FUNDAMENTAL}：事件表已并入 {@link #DB_REFERENCE}。 */
    @Deprecated
    public static final String DB_EVENT = DB_REFERENCE;
    /** @deprecated 同 {@link #DB_FUNDAMENTAL}：快照表已并入 {@link #DB_REFERENCE}。 */
    @Deprecated
    public static final String DB_SNAPSHOT = DB_REFERENCE;

    /** factor 历史年份归档目录（相对公开数据根）：{@code factor-archive/factor-YYYY.db} + manifest.json。 */
    public static final String FACTOR_ARCHIVE_DIR = "factor-archive";

    /** 旧布局的文件名 —— 只给"检测到旧数据根"的守卫与迁移工具用，现行写入不再产生。 */
    public static final String LEGACY_DB_FUNDAMENTAL = "fundamental.db";
    public static final String LEGACY_DB_EVENT = "event.db";
    public static final String LEGACY_DB_SNAPSHOT = "snapshot.db";
    public static final java.util.List<String> LEGACY_PUBLIC_DBS = java.util.List.of(
        LEGACY_DB_FUNDAMENTAL, LEGACY_DB_EVENT, LEGACY_DB_SNAPSHOT);

    /**
     * 公开库（顺序即启动引导顺序：先行情，后参考数据，最后派生）。
     *
     * <p>账户库不在其中（私有根、按账户拆分，见 {@code AccountDatabases}）——
     * 四库布局 = account + quote + reference + factor。
     */
    public static final java.util.List<String> PUBLIC_DBS = java.util.List.of(
        DB_QUOTE, DB_REFERENCE, DB_FACTOR);

    /**
     * 公开数据根下的相对路径 —— **不建目录**（只拼路径）。
     *
     * <p>要连父目录一起建请用 {@link #dataDbFile}：SQLite 不会替你建父目录，
     * 父目录缺失时报的是 {@code SQLITE_CANTOPEN}，完全看不出是"目录没建"。
     */
    public static Path dataPath(String relative) {
        return data().resolve(relative);
    }

    /**
     * 建目录（幂等）：私有根与本次选定的公开数据根必建，程序根按需（见三参版）。
     * **任何开库之前必须调**。
     *
     * <p>sqlite 不会替你建父目录：父目录缺失时报的是
     * {@code SQLITE_CANTOPEN / Failed to warm up connection pool} ——
     * 完全看不出原因是"目录没建"。这个坑我们在账户库上踩过一次，不再踩第二次。
     */
    public static void ensureRoots() {
        ensureRoots(home(), app(), data());
    }

    /**
     * 按布局建目录 —— **程序根只在数据根落在它下面时才建**。
     *
     * <p>原来这里无条件建 {@code app()}，于是 {@code ~/Applications/jujin-agent}（mac 的默认程序根）
     * 每跑一次就被重建出来，哪怕数据全在 {@code JJ_DATA} 指的外面，这个目录从头到尾没人用过。
     * 空壳目录不只是碍眼：它会让"数据根已存在吗"这个问题永久为真（见
     * {@code DataRootProbe.resolveData} 的注释），是同一个坑的另一面。
     *
     * @param home 私有根（总是要建：配置、日志、账户库都在下面）
     * @param app  程序根
     * @param data 本次选定的公开数据根（可能就在 {@code app/data}，也可能在别处）
     */
    static void ensureRoots(Path home, Path app, Path data) {
        Path absApp = app.toAbsolutePath().normalize();
        Path absData = data.toAbsolutePath().normalize();
        mkdirs(home);
        // 只对 app 归一化、data 原样比较，会在含 ".." 或相对路径时误判"数据不在程序根下"，
        // 于是少建一个本该存在的目录。
        if (absData.startsWith(absApp)) mkdirs(absApp);
        mkdirs(absData);
    }

    private static void mkdirs(Path p) {
        try {
            java.nio.file.Files.createDirectories(p);
        } catch (java.io.IOException e) {
            org.slf4j.LoggerFactory.getLogger(StoragePaths.class)
                .warn("建目录失败 {}: {}", p, e.getMessage());
        }
    }

    /** 公开库文件路径（**先建目录**，再返回）。 */
    public static Path dataDbFile(String name) {
        Path file = data().resolve(name);
        try {
            java.nio.file.Files.createDirectories(file.getParent());
        } catch (java.io.IOException e) {
            org.slf4j.LoggerFactory.getLogger(StoragePaths.class)
                .warn("建公开库目录失败 {}: {}", file.getParent(), e.getMessage());
        }
        return file;
    }

    // ═══════════════════════════════════════════════════════════
    // Layer 1 — market/  市场数据，采集自外部API，可重建
    // ═══════════════════════════════════════════════════════════

    /**
     * K线二进制文件目录。
     * <p>格式: {@code market/kline/{M}/{C}{period}.bin}
     * <p>日线 56 bytes/record: date(4) + open(8) + high(8) + low(8) + close(8) + volume(8) + amount(8) + reserved(4)
     * <p>周线后缀 {@code _W}，月线后缀 {@code _M}，日线无后缀。
     */
    public static final String MARKET_KLINE = "market/kline";





    /**
     * 板块快照目录。
     * <p>格式: {@code market/sectors/{source}_{type}.jsonl}
     * <p>{@code source = eastmoney | derived | fuyao}，{@code type = industry | concept}
     */
    public static final String MARKET_SECTORS = "market/sectors";

    /** 全量股票富化信息索引（行业、概念标签），由 {@code StockInfoEnricher} 持久化 */
    public static final String MARKET_STOCK_INFO = "market/stock_info.jsonl";

    /** 股票名索引，启动时从 East Money 批量 API 加载，持久化以跳过重复拉取 */
    public static final String MARKET_STOCKS = "market/stocks.jsonl";

    // ═══════════════════════════════════════════════════════════
    // Layer 2 — store/  持久业务数据，应用写入，不可丢
    // ═══════════════════════════════════════════════════════════

    /**
     * 诊断历史 — 按市场+代码分区，append-only。
     * <p>格式: {@code store/diagnosis/history/{M}_{C}.jsonl}
     * <p>每条记录含完整 reasoning，写入后不修改。
     */
    public static final String STORE_DIAGNOSIS_HISTORY = "store/diagnosis/history";

    /**
     * 诊断索引 — 按市场+风格，跨股查询。
     * <p>格式: {@code store/diagnosis/index/{M}_{S}.jsonl}
     * <p>每条记录仅含关键决策字段，用于快速按风格筛选。
     */
    public static final String STORE_DIAGNOSIS_INDEX = "store/diagnosis/index";

    /**
     * 诊断记忆 — Phase A 暂存诊断决策，Phase B 回顾反思后填回报。
     * <p>格式: {@code store/diagnosis/memory/{C}_{S}.json}
     * <p>附带 {@code .last_reflections.json} 副表维护反思连续性。
     */
    /** 诊断记忆/反思（按股追加）。 */
    public static final String STORE_DIAGNOSIS_MEMORY = "store/diagnosis/memory";

    /** 分析师结果缓存（当天按股票，跨 investStyle 复用）。 */
    public static final String STORE_DIAGNOSIS_ANALYST_CACHE = "store/diagnosis/analyst-cache";

    /** 诊断节点明细缓存（按股票×日期×策略，命中时前端重放全部节点）。 */
    public static final String STORE_DIAGNOSIS_NODE_CACHE = "store/diagnosis/node-cache";

    // ═══════════════════════════════════════════════════════════
    // 账户分区（私有根内的维度）— accounts/<accountId>/
    // ═══════════════════════════════════════════════════════════

    /**
     * 账户数据根目录模板。
     *
     * <p>账户是**数据分区**：切账户即换这一层之下的全部路径，所以"看到别人的持仓"
     * 在结构上不可能发生 —— 拼路径这一步就拿不到对方目录（前提是 accountId 经
     * {@link #isValidAccountId} 校验，杜绝 {@code ../} 穿越）。
     */
    /** 账户元数据（列表 + 当前账户），位于数据根而非账户分区内。 */
    public static final String ACCOUNTS_DIR = "accounts";
    /** 账户元数据文件：{@code <私有根>/accounts/accounts.json}（**状态**，不是配置）。 */
    public static final String ACCOUNTS_FILE = "accounts/accounts.json";

    /** accountId 合法性：字母/数字/下划线/连字符，1..64 —— 同时作为路径片段的安全闸。 */
    public static boolean isValidAccountId(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }


    /**
     * 账户目录：{@code <私有根>/accounts/<id>}。
     *
     * <p>2026-11-06 三根改造：原来嵌在 {@code store/accounts/<id>}，
     * 与"私有数据统一在 accounts/ 下"的目标结构不符（备份时容易漏掉一半）。
     */
    public static String accountDir(String accountId) {
        if (!isValidAccountId(accountId)) {
            throw new IllegalArgumentException("accountId 非法: " + accountId);
        }
        return ACCOUNTS_DIR + "/" + accountId;
    }

    /** 账户内某文件/子目录：{@code accounts/<id>/<child>}。 */
    public static String accountPath(String accountId, String child) {
        return accountDir(accountId) + "/" + child;
    }

    // ── 账户内状态（2026-11-11：诊断记忆/历史、预警迁入账户目录）────────
    // 这几处原来是全局的，多账户下会串味（A 账户的诊断会成为 B 的"上次经验"）。
    // 迁移由各 store 在启动时做一次；旧位置常量保留，只服务那一次迁移。

    /** 账户内的诊断记忆目录：{@code accounts/<id>/diagnosis/memory}。 */
    public static String accountDiagnosisMemory(String accountId) {
        return accountPath(accountId, "diagnosis/memory");
    }

    /** 账户内的诊断历史目录：{@code accounts/<id>/diagnosis/history}。 */
    public static String accountDiagnosisHistory(String accountId) {
        return accountPath(accountId, "diagnosis/history");
    }

    /** 账户内的诊断索引目录：{@code accounts/<id>/diagnosis/index}。 */
    public static String accountDiagnosisIndex(String accountId) {
        return accountPath(accountId, "diagnosis/index");
    }

    /** 账户内的分析师缓存：{@code accounts/<id>/diagnosis/analyst-cache}。 */
    public static String accountDiagnosisAnalystCache(String accountId) {
        return accountPath(accountId, "diagnosis/analyst-cache");
    }

    /** 账户内的节点明细缓存：{@code accounts/<id>/diagnosis/node-cache}。 */
    public static String accountDiagnosisNodeCache(String accountId) {
        return accountPath(accountId, "diagnosis/node-cache");
    }

    /** 账户内的抽取正文目录：{@code accounts/<id>/documents}（索引在账户库）。 */
    public static String accountDocuments(String accountId) {
        return accountPath(accountId, "documents");
    }

    /** 账户内的报告存档：{@code accounts/<id>/reports}。 */
    public static String accountReports(String accountId) {
        return accountPath(accountId, "reports");
    }

    /** 账户内的价格预警文件：{@code accounts/<id>/alerts.json}。 */
    public static String accountAlerts(String accountId) {
        return accountPath(accountId, "alerts.json");
    }

    /**
     * 账户内的**长期记忆**目录：{@code accounts/<id>/agent-memory}。
     *
     * <p>与 {@code diagnosis/memory} 的区别：那份是**诊断引擎**对每只股票的历史判断，
     * 按标的组织；这一份是**对话 agent** 对用户本人的记忆，按人组织。
     * 两者混在一处会让"这只票上次怎么判的"和"这个人偏好什么"互相污染。
     */
    public static String accountAgentMemory(String accountId) {
        return accountPath(accountId, "agent-memory");
    }

    /**
     * 自选列表的**遗留位置**：{@code store/watchlist/<market>.json}（无账户维度）。
     *
     * <p>现行位置是 {@code accounts/<id>/watchlist/<market>.json}（见
     * {@link #accountPath}）。这个常量只服务于"首访时把旧文件搬进 local 账户"那一次迁移。
     */
    public static final String STORE_WATCHLIST = "store/watchlist";

    /** 投资画像 — 按用户分文件，引导问答后持久化，诊断时自动读取 */
    public static final String STORE_PROFILES = "store/profiles";

    /** 虚拟持仓 — 单一 JSON 文件，记录 Trade + Holding + 现金变动 */
    public static final String STORE_PORTFOLIO = "store/portfolio.json";

    /** 价格预警 — 单一 JSON 文件，启动时加载，触发后自动移除 */
    public static final String STORE_ALERTS = "store/alerts.json";



    // ── SQLite 连接串（单点定义，生产与工具复用，避免多处漂移）──────────

    /** SQLite JDBC URL 前缀。 */
    public static final String SQLITE_URL_PREFIX = "jdbc:sqlite:";

    /**
     * SQLite URL 参数。{@code journal_mode=WAL} 让读不被写阻塞（单写者模型必需）；
     * {@code busy_timeout=5000} 写锁冲突等 5s 而非立即 SQLITE_BUSY；
     * {@code synchronous=NORMAL} 在 WAL 下仍崩溃安全但少一半 fsync；
     * {@code foreign_keys=ON} 恢复外键（SQLite 默认关）。
     */
    public static final String SQLITE_URL_PARAMS =
        "?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL&foreign_keys=ON";

    /** SQLite 无用户名概念，但 freeway {@code PoolConfig} 要求非空 —— 统一占位值。 */
    public static final String SQLITE_USER = "sqlite";

    /** 由库文件路径拼出完整 SQLite URL。 */
    public static String sqliteUrl(Path dbFile) {
        return SQLITE_URL_PREFIX + dbFile + SQLITE_URL_PARAMS;
    }

    /**
     * 不带 {@code journal_mode=WAL} 的 URL —— **归档分区专用**。
     *
     * <p>普通 URL 每次打开都会把库切回 WAL；归档是只读产物，必须保持自包含
     * （DELETE 日志模式，没有 -wal/-shm）。这里只保留 busytimeout。
     */
    public static String sqliteUrlPlain(Path dbFile) {
        return SQLITE_URL_PREFIX + dbFile + "?busy_timeout=5000";
    }

    // ═══════════════════════════════════════════════════════════
    // Layer 3 — runtime/  瞬态，进程生命周期 / 24h TTL
    // ═══════════════════════════════════════════════════════════

    /** 守护进程 PID — 启动时写入，关闭时删除，防止多实例 */
    public static final String RUNTIME_PID = "runtime/agent.pid";

    /**
     * 长任务（run）的记录目录 —— {@code runtime/runs/<runId>.json}。
     *
     * <p>放 {@code runtime/} 是因为它**不是业务数据**：删掉不心疼（丢掉的是"某次跑到哪了"的观察记录，
     * 不是结论本身）。但**必须在重启后仍可读** —— 否则界面上会挂着一个永远"进行中"的 run。
     */
    public static final String RUNTIME_RUNS = "runtime/runs";

    /**
     * 长任务（回测/批量评分/预计算/回填）的状态目录 —— {@code runtime/jobs/<id>.json}。
     *
     * <p>同样是**观察记录**：只存状态/进度/少量业务快照，删掉不影响结论；
     * 但必须跨重启可读，否则状态面会挂着一个永远"进行中"的任务。
     */
    public static final String RUNTIME_JOBS = "runtime/jobs";

    /**
     * 诊断断点 — DAG 中间状态持久化。
     * <p>中断的诊断可从上次完成的节点恢复，而非从头重跑。
     * <p>格式: {@code runtime/checkpoint/{C}_{M}.json}，24h TTL 自动清理。
     */
    public static final String RUNTIME_CHECKPOINT = "runtime/checkpoint";

    /**
     * 回填进度 — 全量预采集进度的断点文件。
     * <p>记录阶段（stock_info → kline_daily → periods → ...）、窗口（近→远）和窗口内股票 cursor。
     */
    public static final String RUNTIME_BACKFILL = "runtime/backfill/progress.json";

    // ═══════════════════════════════════════════════════════════
    // Layer 4 — outputs/  产出，可重建的计算结果
    // ═══════════════════════════════════════════════════════════

    /**
     * 抽取物化目录 —— 网页/投喂文档的正文（按内容 SHA-256 命名，天然去重）。
     *
     * <p>放在 Layer 4（可重建）而不是 {@code store/}：正文随时可由源重建，
     * 放"不可丢"层只会让备份变大。{@code index.jsonl} 记来源锚点（URL / 抓取时间 / 长度 / 是否截断）。
     */
    public static final String OUTPUTS_EXTRACT = "outputs/extract";

    /**
     * 回测结果目录。
     * <p>每次回测写三份：
     * <ul>
     *   <li>{@code {S}_{start}_{end}_{ts}.json} — 带时间戳的完整结果</li>
     *   <li>{@code latest_<strategyId>_result.json} — 分策略覆盖式最新快照（兼容旧 latest_result.json）</li>
     *   <li>{@code log.jsonl} — 追加式运行摘要</li>
     * </ul>
     */
    public static final String OUTPUTS_BACKTEST = "outputs/backtest";



    /**
     * 批量评分目录。
     * <p>格式: {@code outputs/batch/{yyyy-MM-dd}/scores.jsonl}
     * <p>附带 {@code outputs/batch/latest → {date}} symlink 指向最新批次。
     */
    public static final String OUTPUTS_BATCH = "outputs/batch";


    /** 诊股报告（完整 HTML，文件名带时间戳）。 */
    public static final String OUTPUTS_REPORTS = "outputs/reports";

    // ═══════════════════════════════════════════════════════════
    // Layer 5 — logs/  日志
    // ═══════════════════════════════════════════════════════════

    /**
     * 日志目录 — SLF4J→JUL 统一输出。
     * <p>由 Freeway {@code freeway-logging.properties} 接管级别和轮转（100MB × 30）。
     * <p>内含:
     * <ul>
     *   <li>{@code agent.log} — 全量应用日志</li>
     *   <li>{@code scheduler.log} — 调度器独立日志</li>
     * </ul>
     */
    public static final String LOGS = "logs";

    // ═══════════════════════════════════════════════════════════
    // 根目录文件
    // ═══════════════════════════════════════════════════════════

    /**
     * 机器配置 — 唯一配置来源。
     * <p>优先级（低→高）: config.json → application.* → application-{profile}.* → FREEWAY_* env → CLI args
     * <p>嵌套键扁平化（如 {@code {"diagnosis":{"rounds":3}}} → {@code diagnosis.rounds=3}），
     * 并附 UPPER_SNAKE 别名（{@code DIAGNOSIS_ROUNDS=3}）。
     */
    public static final String CONFIG = "config.json";

    // ═══════════════════════════════════════════════════════════
    // 便利方法
    // ═══════════════════════════════════════════════════════════

    /**
     * 解析 homeDir 下的子路径。
     * <pre>{@code
     * StoragePaths.resolve(homeDir, StoragePaths.MARKET_KLINE)
     * // → ~/.jujin-agent/market/kline
     * }</pre>
     */
    public static Path resolve(Path homeDir, String subPath) {
        return homeDir.resolve(subPath);
    }

    /**
     * 构建带日期的批量评分目录路径。
     * <pre>{@code
     * StoragePaths.batchDir(homeDir, "2026-07-24")
     * // → ~/.jujin-agent/outputs/batch/2026-07-24
     * }</pre>
     */
    public static Path batchDir(Path homeDir, String date) {
        return homeDir.resolve(OUTPUTS_BATCH).resolve(date);
    }


    /**
     * 构建**旧版** K 线文件路径（{@code .bin}）。
     *
     * <p>⚠️ 生产已不读写这类文件：K 线真身在 {@code quote.db.bars}
     * （见 {@code KlineStore}）。这个方法只服务于"定位/清理历史残留文件"的
     * 迁移与诊断工具（如 {@code IndexKlineReimport} 备份旧指数文件）。
     * 新代码不要用它。
     *
     * <pre>{@code
     * StoragePaths.klineFile(homeDir, "CN", "600519", "")
     * // → <root>/market/kline/CN/600519.bin    (日线)
     * StoragePaths.klineFile(homeDir, "CN", "600519", "_W")
     * // → <root>/market/kline/CN/600519_W.bin  (周线)
     * }</pre>
     *
     * @param market 市场代码（CN | US | HK）
     * @param code 股票代码
     * @param periodSuffix 周期后缀（"" 日线 | "_W" 周线 | "_M" 月线）
     */
    public static Path klineFile(Path homeDir, String market, String code, String periodSuffix) {
        return homeDir.resolve(MARKET_KLINE).resolve(market).resolve(code + periodSuffix + ".bin");
    }
}
