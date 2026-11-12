package com.jujin.agent.abilities.dataops;

import com.jujin.agent.abilities.support.dataops.DataCoverage;
import com.jujin.agent.abilities.support.dataops.DataRefreshService;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

/**
 * 数据运维 —— **让 agent 自己把数据补齐**。
 *
 * <h2>为什么这是一个能力，而不是几个 HTTP 接口</h2>
 * 数据分成了五个库（`quote` / `fundamental` / `factor` / `event` / `snapshot`）之后，
 * "该不该刷、刷哪个、刷完够不够用"变成了**判断**，不是**触发**：
 * <ul>
 *   <li>用户问"帮我分析下茅台" → 先看行情够不够新鲜，不够就先刷这一只</li>
 *   <li>用户问"最近消息面怎么样" → 先看 event 库覆盖到哪天，再决定要不要先采</li>
 *   <li>用户问"系统怎么没数据" → 用覆盖度工具说清楚缺哪一类、缺多少</li>
 * </ul>
 * 这些判断写在 prompt 里就是靠猜；写成工具，模型就能**先查后做**。
 *
 * <h2>三条纪律（写进工具描述，因为模型靠描述决策）</h2>
 * <ol>
 *   <li><b>先查再刷</b>：`data_coverage` 是免费的，刷新可能几分钟 —— 先查</li>
 *   <li><b>只刷需要的</b>：单只票用 `scope=codes`，别动不动全市场</li>
 *   <li><b>刷新是幂等的</b>：重复刷不会产生重复行（主键去重），但会花时间/流量</li>
 * </ol>
 */
public final class DataOpsAbility implements Ability {

    private final DataRefreshService refresher;
    private final DataCoverage coverage;
    private final com.jujin.agent.abilities.support.dataops.DataUpdateStatus status;

    @Inject
    public DataOpsAbility(DataRefreshService refresher, DataCoverage coverage,
                          com.jujin.agent.abilities.support.dataops.DataUpdateStatus status) {
        this.refresher = refresher;
        this.coverage = coverage;
        this.status = status;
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
        return List.of(coverageTool(), refreshTool(), recomputeTool(), updateStatusTool());
    }

    private Tool coverageTool() {
        return new Tool() {
            @Override public String name() { return "data_coverage"; }
            @Override public String description() {
                return "五个公开库的覆盖度与新鲜度：quote（行情）/ fundamental（财报）/ "
                    + "factor（因子）/ event（新闻公告）/ snapshot（估值两融板块）。"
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
                    + "\n\n**只刷需要的**：分析单只票就传 codes=[\"600519\"]，不要全市场。";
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
                        "description", "只刷落后超过 N 天的（可选，默认 0=只要不是最新就刷）")),
                    "required", List.of("kind"));
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String kind = args.get("kind") == null ? "" : String.valueOf(args.get("kind")).strip();
                List<String> codes = toStringList(args.get("codes"));
                int maxAge = args.get("max_age_days") instanceof Number n ? n.intValue() : 0;
                return refresher.refreshResult(kind, codes, maxAge);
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
}
