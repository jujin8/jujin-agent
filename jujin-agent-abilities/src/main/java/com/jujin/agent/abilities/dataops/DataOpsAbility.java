package com.jujin.agent.abilities.dataops;

import com.jujin.agent.abilities.support.dataops.DataCoverage;
import com.jujin.agent.abilities.support.dataops.DataRefreshService;
import com.jujin.agent.storage.maintenance.FactorArchiveMaintenance;
import com.jujin.agent.storage.port.DataQualityPort;
import com.jujin.agent.storage.model.DataQualityReport;
import com.jujin.agent.market.service.DataFeed;
import com.jujin.agent.market.service.RouteProfile;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 数据运维 —— **让 agent 自己把数据补齐**。
 *
 * <h2>为什么这是一个能力，而不是几个 HTTP 接口</h2>
 * 数据分成四库（`quote` / `reference` / `factor` + 账户库）之后，
 * "该不该刷、刷哪个、刷完够不够用"变成了**判断**，不是**触发**：
 * <ul>
 *   <li>用户问"帮我分析下茅台" → 先看行情够不够新鲜，不够就先刷这一只</li>
 *   <li>用户问"最近消息面怎么样" → 先看 event 库覆盖到哪天，再决定要不要先采</li>
 *   <li>用户问"系统怎么没数据" → 用覆盖度工具说清楚缺哪一类、缺多少</li>
 * </ul>
 * 这些判断写在 prompt 里就是靠猜；写成工具，模型就能**先查后做**。
 *
 * <h2>四条纪律（写进工具描述，因为模型靠描述决策）</h2>
 * <ol>
 *   <li><b>先查再刷</b>：`data_coverage` 是免费的，刷新可能几分钟 —— 先查</li>
 *   <li><b>先看台账</b>：`data_sources` 只读、不发网络请求，能回答"有哪些源、谁在供数、
 *       健康吗" —— 不要逐个数据源去试 fetch</li>
 *   <li><b>只刷需要的</b>：单只票用 `scope=codes`，别动不动全市场</li>
 *   <li><b>刷新是幂等的</b>：重复刷不会产生重复行（主键去重），但会花时间/流量</li>
 * </ol>
 */
public final class DataOpsAbility implements Ability {

    private final DataRefreshService refresher;
    private final DataCoverage coverage;
    private final com.jujin.agent.abilities.support.dataops.DataUpdateStatus status;
    /** 只读台账来源；构造时可为 null（测试/裁剪场景），工具会返回可读的不可用说明。 */
    private final DataFeed feed;
    /** 因子年度归档维护；测试/裁剪场景可为 null（工具会返回可读的不可用说明）。 */
    private final FactorArchiveMaintenance archiveMaintenance;
    /** L0 数据不变量校验端口（只读 quote/reference）；测试/裁剪场景可为 null。 */
    private final DataQualityPort dataCheck;

    @Inject
    public DataOpsAbility(DataRefreshService refresher, DataCoverage coverage,
                          com.jujin.agent.abilities.support.dataops.DataUpdateStatus status,
                          DataFeed feed, FactorArchiveMaintenance archiveMaintenance,
                          DataQualityPort dataCheck) {
        this.refresher = refresher;
        this.coverage = coverage;
        this.status = status;
        this.feed = feed;
        this.archiveMaintenance = archiveMaintenance;
        this.dataCheck = dataCheck;
    }

    /** 兼容旧测试：归档/校验工具在未接线时返回可读的不可用说明。 */
    public DataOpsAbility(DataRefreshService refresher, DataCoverage coverage,
                          com.jujin.agent.abilities.support.dataops.DataUpdateStatus status,
                          DataFeed feed, FactorArchiveMaintenance archiveMaintenance) {
        this(refresher, coverage, status, feed, archiveMaintenance, null);
    }

    public DataOpsAbility(DataRefreshService refresher, DataCoverage coverage,
                          com.jujin.agent.abilities.support.dataops.DataUpdateStatus status,
                          DataFeed feed) {
        this(refresher, coverage, status, feed, null, null);
    }

    @Override public String id() { return "dataops"; }
    @Override public String name() { return "数据运维"; }
    @Override public String description() {
        return "查看与补齐行情/财务/事件/快照数据：覆盖度、新鲜度、按需刷新。";
    }
    @Override public String whenToUse() {
        return "用户问「数据到哪天 / 怎么没数据 / 帮我更新一下 / 分析某只票之前」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(coverageTool(), sourcesTool(), refreshTool(), recomputeTool(),
            archiveTool(), updateStatusTool(), dataQualityTool());
    }

    /**
     * 只读数据源台账 —— **不触发任何上游请求**。
     *
     * <p>回答"有哪些源、各自覆盖什么、现在健康吗、最近一次多久"这四个问题。
     * 放在 coverage 之后、refresh 之前：先看覆盖面，再看是谁在供数，最后才决定刷不刷。
     */
    private Tool sourcesTool() {
        return new Tool() {
            @Override public String name() { return "data_sources"; }
            @Override public String description() {
                return "运行时数据源台账（只读，不会请求任何上游）：每个源的类型"
                    + "（LIVE 实时 / LOCAL_CACHE 本地缓存 / DERIVED 本地派生）、覆盖的 topic 与市场、"
                    + "注册顺序（数字越小越优先，FIRST_HIT 按此顺序降级）、"
                    + "可用性（available=配置/凭证可用；circuitOpen=连续失败熔断；"
                    + "routing=实际会不会被尝试）、连续失败/累计成功失败/最近成功失败/最近一次延迟、"
                    + "asOf 历史能力（ADAPTER 适配器可直接回放 / STORAGE 由本地存储按 asOf 读取 / NONE 不支持）、"
                    + "writeBack 会真正写入 KlineStore 的市场（刷新只认这些源）、"
                    + "最近错误的单行摘要（briefError：已脱敏、最多 160 字符），以及认证环境变量名（只有名字，没有值）。"
                    + "\n\n**先看台账，再决定刷新或解释缺数据** —— 不要逐个数据源去试 fetch。";
            }
            @Override public String whenToUse() {
                return "用户问「有哪些数据源 / 为什么没数据 / 数据从哪来」或准备刷新之前";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "topic", Map.of("type", "string", "enum", topicNames(),
                        "description", "只保留覆盖该 topic 的数据源（可选）"),
                    "market", Map.of("type", "string", "enum", marketNames(),
                        "description", "只保留覆盖该市场的数据源（可选）")));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderSources(args);
            }
        };
    }

    private ToolResult renderSources(Map<String, Object> args) {
        if (feed == null) {
            return ToolResult.failed("数据源台账不可用：DataFeed 未注入。");
        }
        String topicRaw = textArg(args, "topic");
        String marketRaw = textArg(args, "market");
        DataTopic topic = null;
        if (topicRaw != null) {
            try {
                topic = DataTopic.valueOf(topicRaw.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return ToolResult.failed("未知 topic: " + topicRaw
                    + "。允许值: " + String.join(", ", topicNames()));
            }
        }
        Market market = null;
        if (marketRaw != null) {
            try {
                market = Market.valueOf(marketRaw.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return ToolResult.failed("未知 market: " + marketRaw
                    + "。允许值: " + String.join(", ", marketNames()));
            }
        }
        DataTopic topicFilter = topic;
        Market marketFilter = market;
        var filtered = feed.sources().stream()
            .filter(s -> topicFilter == null || s.topics().contains(topicFilter))
            .filter(s -> marketFilter == null || s.markets().contains(marketFilter))
            .toList();
        String filterDesc = "topic=" + (topic == null ? "全部" : topic.name())
            + ", market=" + (market == null ? "全部" : market.name());
        if (filtered.isEmpty()) {
            // 空结果不是失败（docs/tool-result-status.md）：查询成功，只是没有匹配项。
            return ToolResult.ok("没有匹配的数据源（" + filterDesc + "）；可用 topic 见工具参数。");
        }

        var sb = new StringBuilder();
        sb.append("运行时数据源台账（按注册顺序 = 优先级，共 ").append(filtered.size()).append(" 个");
        if (topic != null || market != null) sb.append("；筛选 ").append(filterDesc);
        sb.append("）\n");
        for (var s : filtered) {
            sb.append(String.format(Locale.ROOT, "[%02d] ", s.registrationOrder() + 1))
                .append("id=").append(s.id())
                .append(" provider=").append(s.provider())
                .append(" mode=").append(s.mode())
                .append(" asOf=").append(s.asOf())
                .append(" cost=").append(s.costTier())
                .append(" writeBack=").append(s.writeBackMarkets().isEmpty()
                    ? "-" : joinNames(s.writeBackMarkets()))
                .append(" available=").append(s.available())
                .append(" circuitOpen=").append(s.circuitOpen())
                .append(" routing=").append(s.routingEnabled())
                .append(" topics=").append(joinNames(s.topics()))
                .append(" markets=").append(joinNames(s.markets()))
                .append(" consecutiveFailures=").append(s.consecutiveFailures())
                .append(" success=").append(s.successCount())
                .append(" failure=").append(s.failureCount())
                .append(" lastSuccess=").append(s.lastSuccess() == null ? "-" : s.lastSuccess())
                .append(" lastFailure=").append(s.lastFailure() == null ? "-" : s.lastFailure())
                .append(" lastLatencyMs=").append(s.lastLatencyMs() == null ? "-" : s.lastLatencyMs())
                .append(" briefError=").append(s.briefError())
                .append(" authEnv=").append(s.authEnv() == null ? "-" : s.authEnv())
                .append(" notes=").append(s.notes().isBlank() ? "-" : s.notes())
                .append('\n');
        }
        return ToolResult.ok(sb.toString().stripTrailing());
    }

    private static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        Object v = args == null ? null : args.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).strip().toLowerCase(Locale.ROOT);
        if (s.equals("true")) return true;
        if (s.equals("false")) return false;
        return def;
    }

    private static Integer intArg(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String textArg(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

    private static String joinNames(Collection<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).sorted().collect(Collectors.joining(","));
    }

    private static List<String> topicNames() {
        return java.util.Arrays.stream(DataTopic.values()).map(Enum::name).toList();
    }

    private static List<String> marketNames() {
        return java.util.Arrays.stream(Market.values()).map(Enum::name).toList();
    }

    private Tool coverageTool() {
        return new Tool() {
            @Override public String name() { return "data_coverage"; }
            @Override public String description() {
                return "数据覆盖度与新鲜度（四库布局：quote / reference / factor）：quote（行情）/ "
                    + "fundamental（财报）/ factor（因子）/ event（新闻公告）/ snapshot（估值两融板块），"
                    + "其中财报/事件/快照都已并入 reference.db。"
                    + "\n\n**先调这个再决定要不要刷新** —— 它是纯读，不花时间也不花钱。"
                    + "\n\n返回每类的：是否有数据、覆盖到哪一天、多少标的、落后几个交易日。";
            }
            @Override public String whenToUse() {
                return "任何时候想知道「数据够不够用」「为什么没数据」；分析个股之前也应该先看一眼";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                return coverage.report();
            }
        };
    }

    private Tool refreshTool() {
        return new Tool() {
            @Override public String name() { return "refresh_data"; }
            @Override public String description() {
                return "按类别刷新公开数据。**幂等**：同一份数据刷两次不会重复，但会花时间。"
                    + "\n\n类别："
                    + "\n- `quote` 行情 K 线（全市场约 60~90 分钟；指定 codes 时只刷这几只，秒级）"
                    + "\n- `fundamental` 财报（季频，通常不用手动刷）"
                    + "\n- `event` 新闻与公告"
                    + "\n- `snapshot` 估值/两融/资金流/板块（收盘后跑）"
                    + "\n\n**只刷需要的**：分析单只票就传 codes=[\"600519\"]，不要全市场。"
                    + "\n\n**本版行情刷新只支持 CN**：HK/US 读取可用，但写库暂停（非 CN codes 直接失败，"
                    + "不是网络无数据）。"
                    + "写库口径统一为「不复权真实价 / 成交量手 / 成交额万元」，刷新只认真正写库的 CN 源。"
                    + "\n\n`profile` 只影响 quote 刷新的取源策略：quality（默认，并行多源合并，"
                    + "**不代表数据一定更好**）/ speed（按实测延迟选源）/ cost（免费优先）/ "
                    + "local_first（本地优先；刷新时本地缓存已排除，实际在网络源之间排序）。"
                    + "\n\n`source`（可选，仅 quote）：强制只走指定网络源，失败/0 根直接失败、不回落；"
                    + "来源 id 用 `data_sources` 查；本地缓存/派生源不可用于刷新。source 与 profile 同时传时 source 优先。"
                    + "其余类别仍走既有链路。";
            }
            @Override public String whenToUse() {
                return "确认数据落后（data_coverage 显示的日期不够新）且用户要基于当前数据做判断时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "kind", Map.of("type", "string",
                        "enum", List.of("quote", "fundamental", "event", "snapshot"),
                        "description", "要刷新哪一类"),
                    "codes", Map.of("type", "array", "items", Map.of("type", "string"),
                        "description", "只刷这几只（可选；不传=全市场，很慢）"),
                    "max_age_days", Map.of("type", "integer",
                        "description", "只刷落后超过 N 天的（可选，默认 0=只要不是最新就刷）；全部已是最新时返回「已是最新」，这是正常无操作，不是失败"),
                    "profile", Map.of("type", "string", "enum", RouteProfile.names(),
                        "description", "quote 取源策略（可选，默认 quality）：quality / speed / cost / local_first"),
                    "source", Map.of("type", "string",
                        "description", "强制单源（可选，仅 quote）：只调用该网络源，失败不回落；"
                            + "用 data_sources 查看 id；本地缓存/派生源不可用；与 profile 同时传时 source 优先")),
                    "required", List.of("kind"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String kind = args.get("kind") == null ? "" : String.valueOf(args.get("kind")).strip();
                List<String> codes = toStringList(args.get("codes"));
                int maxAge = args.get("max_age_days") instanceof Number n ? n.intValue() : 0;
                String profileRaw = textArg(args, "profile");
                String source = textArg(args, "source");
                RouteProfile profileArg;
                if (source != null) {
                    // source 优先：**不因非法 profile 报错**，只把能解析的 profile 作为展示信息。
                    RouteProfile parsed = null;
                    if (profileRaw != null) {
                        try {
                            parsed = RouteProfile.parse(profileRaw);
                        } catch (IllegalArgumentException ignored) {
                            // source 覆盖时 profile 不参与路由，非法值直接忽略
                        }
                    }
                    profileArg = parsed;
                } else {
                    try {
                        profileArg = RouteProfile.parse(profileRaw);
                    } catch (IllegalArgumentException e) {
                        return ToolResult.failed(e.getMessage());
                    }
                }
                return refresher.refreshResult(kind, codes, maxAge, profileArg, source);
            }
        };
    }

    private Tool recomputeTool() {
        return new Tool() {
            @Override public String name() { return "recompute_factors"; }
            @Override public String description() {
                return "重算因子与技术指标（写 `factor.db`）。"
                    + "\n\n**什么时候需要**：行情补了新的交易日之后，因子还是旧的 —— "
                    + "此时诊断/回测读到的因子与行情对不上。"
                    + "\n\n约 8 分钟（727 个交易日全市场）。改因子口径时也走这个。";
            }
            @Override public String whenToUse() {
                return "刚补过行情、或用户问「因子是不是旧的」时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "from", Map.of("type", "string", "description", "起始日 yyyy-MM-dd（可选）"),
                    "to", Map.of("type", "string", "description", "截止日 yyyy-MM-dd（可选，默认今天）")));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String from = args.get("from") == null ? null : String.valueOf(args.get("from"));
                String to = args.get("to") == null ? null : String.valueOf(args.get("to"));
                return refresher.recomputeFactorsResult(from, to);
            }
        };
    }

    /** 进度查询：**回答"跑到哪了"，不编预计时间**。 */
    /**
     * 因子年度归档维护 —— **写操作**：默认 dry_run 只检查；dry_run=false 会删活动库旧年份行并 VACUUM。
     */
    private Tool archiveTool() {
        return new Tool() {
            @Override public String name() { return "archive_factor"; }
            @Override public String description() {
                return "把 factor 活动库中早于保留窗口的年份归档为只读分区（factor-archive/factor-YYYY.db + manifest），"
                    + "并清理活动库这些年份的 JSON/v2 行、VACUUM 回收空间。"
                    + "\n\n**写操作（HITL 会请求确认）**：只有 dry_run=false 才执行；默认 dry_run=true，"
                    + "只检查并说明会不会归档/为什么不动，不修改任何数据。"
                    + "\n\n条件不满足时一律维持现状并说明原因：活动库只有旧 JSON 没 v2（需先 compact）、"
                    + "因子预计算运行中、因子写入进行中、磁盘空间不足、归档目录/清单损坏、没有早于保留窗口的年份。"
                    + "\n\n成功后再次调用会 no-op（不会重复删行/重复计数）。"
                    + "清理后 factor.store.read=json 不适用于已归档年份（归档只有 v2）；auto/v2 正常。"
                    + "\n参数：dry_run（默认 true）、keep_years（可选，默认 factor.archive.keep-years=2）。";
            }
            @Override public String whenToUse() {
                return "用户要求「归档旧因子 / 缩小 factor.db / 释放磁盘」且明确确认要执行写操作时；"
                    + "先用 dry_run 看会发生什么";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "dry_run", Map.of("type", "boolean",
                        "description", "默认 true：只检查不写；false 才执行归档/清理/VACUUM（会请求确认）"),
                    "keep_years", Map.of("type", "integer",
                        "description", "活动库保留年数（含当前年）；缺省读 factor.archive.keep-years，默认 2")));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return renderArchive(args);
            }
        };
    }

    private ToolResult renderArchive(Map<String, Object> args) {
        if (archiveMaintenance == null) {
            return ToolResult.failed("因子归档维护不可用：服务未注入（裁剪/测试场景）。");
        }
        boolean dryRun = boolArg(args, "dry_run", true);
        Integer keepYears = intArg(args, "keep_years");
        if (keepYears != null && keepYears < 1) {
            return ToolResult.failed("keep_years 必须 >= 1（收到 " + keepYears + "）。");
        }
        FactorArchiveMaintenance.Report r;
        try {
            r = archiveMaintenance.maintain(dryRun, keepYears,
                com.jujin.agent.quant.precompute.FactorPrecomputeService.isRunning());
        } catch (RuntimeException e) {
            return ToolResult.failed("因子归档维护失败：" + e.getMessage());
        }
        String text = "【因子归档】状态=" + r.outcome()
            + "，dry_run=" + r.dryRun()
            + "，keep_years=" + r.keepYears()
            + "，活动年份=" + r.activeYears()
            + "，待归档=" + r.pendingYears()
            + "，本次已归档=" + r.archivedYears()
            + (r.activeRowsBefore() >= 0 ? "，活动行 " + r.activeRowsBefore()
                + " → " + r.activeRowsAfter() : "")
            + (r.archiveBytes() >= 0 ? "，归档分区合计 " + (r.archiveBytes() / 1024 / 1024) + " MB" : "")
            + "。\n" + r.message();
        return switch (r.outcome()) {
            case FAILED -> ToolResult.failed(text);
            case PARTIAL -> ToolResult.partial(text, r.archivedYears().size(), 1);
            default -> ToolResult.ok(text);
        };
    }

    private Tool updateStatusTool() {
        return new Tool() {
            @Override public String name() { return "data_update_status"; }
            @Override public String description() {
                return "查询数据更新任务的进度：当前第几步、步名、已运行多久、上次结果。"
                    + "\n\n**用途**：用户问「采集跑完了吗 / 卡住了吗 / 后台在干什么」时用它。"
                    + "\n\n**纪律**：只报事实 —— 不提供「预计还需 X 分钟」，"
                    + "因为各步耗时差两个数量级（预热 5 秒 vs 全市场 60 分钟），任何 ETA 都是编的。"
                    + "\n\n不传 task 则返回全部任务。";
            }
            @Override public String whenToUse() {
                return "用户问数据更新/采集/预计算跑到哪一步、完成没有、是不是卡住了时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "task", Map.of("type", "string",
                        "description", "任务 id（collect / weekly-collect / batch / reflect / cleanup）；不传=全部")));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                Object t = args.get("task");
                return status.report(t == null ? null : String.valueOf(t));
            }
        };
    }

    private static List<String> toStringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        return list.stream().map(String::valueOf).filter(s -> !s.isBlank()).toList();
    }

    // ── data_quality_check ──────────────────────────────────

    /**
     * L0 数据不变量校验 —— 与定时任务共用同一份 `DataL0Check` 判据（不做脚本副本）。
     * 只读 quote/reference；表不存在按 0 处理（DataL0Check 语义），不因此报违规。
     */
    private Tool dataQualityTool() {
        return new Tool() {
            @Override public String name() { return "data_quality_check"; }
            @Override public String description() {
                return "跑一遍 L0 数据不变量校验：OHLC 关系、非正价/负量、量单位、复权因子单调性、"
                    + "板块涨跌幅越界等，输出每条规则的违规行数。"
                    + "\n\n**只读**（quote/reference），不写库、不触发采集；"
                    + "表不存在按 0 处理。它证明「数据没被写坏」，不证明「数值等于上游」。";
            }
            @Override public String whenToUse() {
                return "用户问「数据质量怎么样/有没有坏数据」，或分析结果可疑、怀疑数据被写坏时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                if (dataCheck == null) return ToolResult.failed("L0 数据校验未注入（裁剪/测试场景）。");
                DataQualityReport report;
                try {
                    report = dataCheck.quality();
                } catch (RuntimeException e) {
                    return ToolResult.failed("L0 校验执行失败：" + e.getMessage());
                }
                var sb = new StringBuilder(report.summary()).append("\n");
                report.violations().forEach((rule, count) ->
                    sb.append("- ").append(rule).append("：").append(count)
                        .append(count > 0 ? "（违规）" : " ✓").append('\n'));
                sb.append("\n违规合计：").append(report.total()).append(" 行");
                if (report.ok()) {
                    sb.append("（全部通过）");
                } else {
                    sb.append("。注意：这是本地结构校验，不代表上游数值正确（L2 口径另测）。");
                }
                return ToolResult.ok(sb.toString().trim());
            }
        };
    }

}
