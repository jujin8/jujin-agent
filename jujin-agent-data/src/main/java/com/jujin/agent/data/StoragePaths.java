package com.jujin.agent.data;

import java.nio.file.Path;

/**
 * 统一存储路径常量 — 与 {@code STORAGE.md} 文档保持同步。
 *
 * <h2>目录结构（按内容生命周期分层）</h2>
 * <pre>{@code
 * ~/.jujin-agent/
 * ├── config.json                 # 唯一机器配置 (LLM key/DB/调度参数)
 * │
 * ├── market/                     # Layer 1 — 市场数据，采集自外部API，可重建
 * │   ├── kline/{M}/{C}.bin       #   K线 — 56 bytes/record (日/周/月)
 * │   ├── news/{C}.jsonl          #   新闻缓存
 * │   ├── fundflow/{C}.jsonl      #   资金流缓存
 * │   ├── announcements/{C}.jsonl #   公告缓存
 * │   ├── consensus/{C}.jsonl     #   一致预期
 * │   ├── sectors/{S}_{T}.jsonl   #   板块快照
 * │   ├── stock_info.jsonl        #   全量股票信息索引
 * │   └── stocks.jsonl            #   股票名索引
 * │
 * ├── store/                      # Layer 2 — 持久业务数据，应用写入，不可丢
 * │   ├── diagnosis/
 * │   │   ├── history/{M}_{C}.jsonl  # 诊断历史 (append-only)
 * │   │   ├── memory/{C}_{S}.json    # 诊断记忆
 * │   │   └── index/{M}_{S}.jsonl    # 风格索引
 * │   ├── watchlist/{M}.json         # 自选列表
 * │   ├── profiles/{uid}.json        # 投资画像
 * │   ├── portfolio.json             # 虚拟持仓
 * │   ├── alerts.json                # 价格预警
 * │   └── fundamentals.mv.db         # H2 数据库 (基本面+预计算+回测)
 * │
 * ├── runtime/                    # Layer 3 — 瞬态，进程生命周期 / 24h TTL
 * │   ├── agent.pid               #   守护进程 PID
 * │   ├── checkpoint/{C}_{M}.json #   诊断断点
 * │   └── backfill/progress.json  #   回填进度
 * │
 * ├── outputs/                    # Layer 4 — 产出，可重建的计算结果
 * │   ├── backtest/{S}_{start}_{end}_{ts}.json  # 回测结果
 * │   ├── backtest/latest_result.json           # 最新回测快照
 * │   ├── batch/{date}/scores.jsonl             # 批量评分
 * │   └── recommendations/
 * │       ├── today.json          # 今日推荐
 * │       └── daily.jsonl         # 推荐历史
 * │
 * └── logs/                        # Layer 5 — 日志
 *     ├── agent.log               # 全量 (100MB x 30 轮转)
 *     ├── scheduler.log           # 调度器
 *     └── backtest-{S}-{ts}.log   # 回测交易日志 (每趟独立)
 * }</pre>
 *
 * <h2>分层说明</h2>
 * <table>
 * <tr><th>层</th><th>生命周期</th><th>可丢？</th><th>说明</th></tr>
 * <tr><td>{@code config.json}</td><td>部署时设定</td><td>否</td><td>LLM key、DB 连接、调度参数</td></tr>
 * <tr><td>{@code market/}</td><td>按需采集，随时重建</td><td>可</td><td>K线、新闻、资金流等外部数据</td></tr>
 * <tr><td>{@code store/}</td><td>随使用演化，永久保留</td><td>不可</td><td>自选、画像、诊断历史、记忆、H2 数据库</td></tr>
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
 * StoragePaths.ROOT.resolve(StoragePaths.RUNTIME_CHECKPOINT)
 * }</pre>
 *
 * @see <a href="file:../../../../../../../../../../../STORAGE.md">STORAGE.md</a>
 */
public final class StoragePaths {

    private StoragePaths() {}

    /**
     * 根目录 {@code ~/.jujin-agent}
     * <p>供无法使用 IoC 注入的静态类使用。IoC 类应通过 {@code @Inject("appDir") Path} 获取。
     */
    public static final Path ROOT = Path.of(
        System.getProperty("user.home"), ".jujin-agent");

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

    /** 新闻缓存 — 按股分文件，每行一条日期键索引的 JSON */
    public static final String MARKET_NEWS = "market/news";

    /** 资金流缓存 — 按股分文件，每行一条日期键索引的 JSON */
    public static final String MARKET_FUNDFLOW = "market/fundflow";
    public static final String MARKET_MARGIN = "market/margin";
    public static final String MARKET_VALUATION = "market/valuation";

    /** 公告缓存 — 按股分文件，每行一条日期键索引的 JSON */
    public static final String MARKET_ANNOUNCEMENTS = "market/announcements";

    /** 一致预期 — 按股分文件，每行一条日期键索引的 JSON */
    public static final String MARKET_CONSENSUS = "market/consensus";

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

    /** 自选列表 — 按市场分文件，启动时加载，手动编辑后即时回写 */
    public static final String STORE_WATCHLIST = "store/watchlist";

    /** 投资画像 — 按用户分文件，引导问答后持久化，诊断时自动读取 */
    public static final String STORE_PROFILES = "store/profiles";

    /** 虚拟持仓 — 单一 JSON 文件，记录 Trade + Holding + 现金变动 */
    public static final String STORE_PORTFOLIO = "store/portfolio.json";

    /** 价格预警 — 单一 JSON 文件，启动时加载，触发后自动移除 */
    public static final String STORE_ALERTS = "store/alerts.json";

    /**
     * H2 嵌入式数据库 — 基本面、预计算因子、回测结果。
     * <p>启动时自动创建（若不存在），AUTO_SERVER=TRUE 允许多连接。
     */
    public static final String STORE_FUNDAMENTALS = "store/fundamentals";

    /** H2 回测快照库 — daily_chunk + market_context（可独立归档/重建）。 */
    public static final String STORE_MARKET = "store/market";

    // ═══════════════════════════════════════════════════════════
    // Layer 3 — runtime/  瞬态，进程生命周期 / 24h TTL
    // ═══════════════════════════════════════════════════════════

    /** 守护进程 PID — 启动时写入，关闭时删除，防止多实例 */
    public static final String RUNTIME_PID = "runtime/agent.pid";

    /**
     * 诊断断点 — DAG 中间状态持久化。
     * <p>中断的诊断可从上次完成的节点恢复，而非从头重跑。
     * <p>格式: {@code runtime/checkpoint/{C}_{M}.json}，24h TTL 自动清理。
     */
    public static final String RUNTIME_CHECKPOINT = "runtime/checkpoint";

    /**
     * 回填进度 — 全量预采集进度的断点文件。
     * <p>记录阶段（stock_info → kline_daily → ... → announcements）和完成百分比。
     */
    public static final String RUNTIME_BACKFILL = "runtime/backfill/progress.json";

    // ═══════════════════════════════════════════════════════════
    // Layer 4 — outputs/  产出，可重建的计算结果
    // ═══════════════════════════════════════════════════════════

    /**
     * 回测结果目录。
     * <p>每次回测写三份：
     * <ul>
     *   <li>{@code {S}_{start}_{end}_{ts}.json} — 带时间戳的完整结果</li>
     *   <li>{@code latest_result.json} — 覆盖式最新快照</li>
     *   <li>{@code log.jsonl} — 追加式运行摘要</li>
     * </ul>
     */
    public static final String OUTPUTS_BACKTEST = "outputs/backtest";

    /** 最新回测快照 — 每次回测覆盖写入 */
    public static final String OUTPUTS_BACKTEST_LATEST = "outputs/backtest/latest_result.json";

    /** 回测运行日志 — 追加式，记录每次回测的关键指标摘要 */
    public static final String OUTPUTS_BACKTEST_LOG = "outputs/backtest/log.jsonl";

    /**
     * 批量评分目录。
     * <p>格式: {@code outputs/batch/{yyyy-MM-dd}/scores.jsonl}
     * <p>附带 {@code outputs/batch/latest → {date}} symlink 指向最新批次。
     */
    public static final String OUTPUTS_BATCH = "outputs/batch";

    /**
     * 每日推荐产出目录。
     * <p>每次生成两份：
     * <ul>
     *   <li>{@code today.json} — 覆盖式当天推荐（前端快速读取）</li>
     *   <li>{@code daily.jsonl} — 追加式推荐历史</li>
     * </ul>
     */
    public static final String OUTPUTS_RECOMMENDATIONS = "outputs/recommendations";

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
     * 解析 appDir 下的子路径。
     * <pre>{@code
     * StoragePaths.resolve(appDir, StoragePaths.MARKET_KLINE)
     * // → ~/.jujin-agent/market/kline
     * }</pre>
     */
    public static Path resolve(Path appDir, String subPath) {
        return appDir.resolve(subPath);
    }

    /**
     * 构建带日期的批量评分目录路径。
     * <pre>{@code
     * StoragePaths.batchDir(appDir, "2026-07-24")
     * // → ~/.jujin-agent/outputs/batch/2026-07-24
     * }</pre>
     */
    public static Path batchDir(Path appDir, String date) {
        return appDir.resolve(OUTPUTS_BATCH).resolve(date);
    }


    /**
     * 构建 K 线文件路径。
     * <pre>{@code
     * StoragePaths.klineFile(appDir, "CN", "600519", "")
     * // → ~/.jujin-agent/market/kline/CN/600519.bin    (日线)
     * StoragePaths.klineFile(appDir, "CN", "600519", "_W")
     * // → ~/.jujin-agent/market/kline/CN/600519_W.bin  (周线)
     * }</pre>
     *
     * @param market 市场代码（CN | US | HK）
     * @param code 股票代码
     * @param periodSuffix 周期后缀（"" 日线 | "_W" 周线 | "_M" 月线）
     */
    public static Path klineFile(Path appDir, String market, String code, String periodSuffix) {
        return appDir.resolve(MARKET_KLINE).resolve(market).resolve(code + periodSuffix + ".bin");
    }
}
