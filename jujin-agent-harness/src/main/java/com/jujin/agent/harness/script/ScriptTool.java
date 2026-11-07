package com.jujin.agent.harness.script;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.Market;
import com.jujin.agent.runtime.Tool;
import com.jujin.agent.runtime.ToolRegistry;
import com.jujin.agent.runtime.ToolSpec;
import com.jujin.agent.script.ScriptHost;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * `run_script` —— **整个改造里「改」字的落点**。
 *
 * <p>Java 侧的能力（harness）是固定的；需要新玩法时，agent 写一段脚本把已有能力串起来。
 * 想改变行为，改脚本，不改 Java。这就是"改体现在 harness 之间的管线搭接上"。
 *
 * <p><b>脚本能做什么 / 不能做什么</b>（写进工具说明，因为模型读的是这段）：
 * <table>
 *   <tr><th>能</th><th>不能</th></tr>
 *   <tr><td>{@code call('get_quote', {code:'600519'})} 调任何已注册工具</td>
 *       <td>读写文件、发网络请求、拿 Java 对象、起线程、加载其它语言</td></tr>
 *   <tr><td>条件、循环、字符串拼接、JSON、错误处理</td>
 *       <td>长时间运行（默认 5 秒硬超时）</td></tr>
 * </table>
 *
 * <p><b>为什么值得暴露给模型</b>：真实投研流程是"取数 → 算 → 按条件分叉 → 汇总 → 出报告"。
 * 让模型逐步调用工具也能做，但**每一步都要一次 LLM 往返**；写成一段脚本只需一次。
 * 这是成本差异，也是可靠性差异（脚本不会漏步、不会记错中间值）。
 */
public final class ScriptTool {

    private static final Logger LOG = LoggerFactory.getLogger(ScriptTool.class);

    /** 脚本超时上限（模型不该写长跑脚本）。 */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);

    private final ScriptHost hostFactorySource;

    @Inject
    public ScriptTool() {
        this.hostFactorySource = null;
    }

    public void registerInto(ToolRegistry reg, AccountContext account, Market market) {
        reg.register(runScript(reg, market));
    }

    /**
     * 注意：脚本工具**自己不注册进 registry**（避免 `run_script` 里再调 `run_script` 递归）。
     * 由调用方注册前面那些能力工具后，再把本工具加上。
     */
    Tool runScript(ToolRegistry captools, Market market) {
        // 脚本只能看见调用时刻已有的能力（不含自己）
        var snapshot = new ToolRegistry();
        for (var spec : captools.specs()) {
            if (!spec.name().equals("run_script")) snapshot.register(captools.get(spec.name()));
        }

        return new Tool() {
            @Override public String name() { return "run_script"; }
            @Override public String description() {
                return "在封闭沙箱里跑一段 JavaScript，把已有工具串成一条流程。"
                    + "适合「取多只行情 → 比较 → 按条件筛选 → 汇总」这类需要条件/循环/中间值的任务，"
                    + "能省掉多次往返（每步调工具要一次来回，脚本只要一次）。"
                    + "\n\n脚本里可用：" + namesOf(snapshot)
                    + "\n用法：call('工具名', {参数}) 返回 {ok, result|error}；"
                    + "另有 has(name) / list() / log(msg) / now()。"
                    + "\n\n沙箱限制：**不能**读写文件、发网络请求、访问 Java 类、起线程、加载其它语言；"
                    + "默认 5 秒硬超时（最多 10 秒）。最后一行表达式的值会作为结果返回。";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string",
                        "description", "JavaScript 源码；用 call('工具名', {...}) 调工具"),
                    "timeoutSec", Map.of("type", "integer",
                        "description", "超时秒数（可选，默认 5，上限 10）")));
            }
            @Override public String invoke(Map<String, Object> args) {
                String src = String.valueOf(args.getOrDefault("code", ""));
                if (src.isBlank()) return "脚本为空";
                int sec = args.get("timeoutSec") instanceof Number n ? n.intValue() : 5;
                var timeout = Duration.ofSeconds(Math.max(1, Math.min(sec, (int) MAX_TIMEOUT.toSeconds())));

                var host = new ScriptHost(snapshot);
                var r = host.run(src, timeout);

                var sb = new StringBuilder();
                if (!r.logs().isEmpty()) {
                    sb.append("日志：\n");
                    r.logs().forEach(l -> sb.append("  ").append(l).append('\n'));
                }
                if (!r.ok()) {
                    sb.append("脚本执行失败：").append(r.error())
                        .append("\n耗时 ").append(r.elapsedMs()).append("ms");
                    return sb.toString();
                }
                sb.append("脚本完成（").append(r.elapsedMs()).append("ms）\n结果：\n");
                sb.append(render(r.value()));
                return sb.toString();
            }
        };
    }

    /** 结果渲染：字符串直接给，结构化成 JSON（缩进便于模型读）。 */
    private static String render(Object value) {
        if (value == null) return "（无返回值 —— 记得让最后一行是表达式）";
        if (value instanceof String s) return s;
        try {
            return com.jujin.freeway.commons.json.JsonUtils.stringify(value);
        } catch (RuntimeException e) {
            return String.valueOf(value);
        }
    }

    private static String namesOf(ToolRegistry reg) {
        var names = reg.names();
        return names.isEmpty() ? "（暂无可用工具）" : "工具：" + String.join("、", names);
    }
}
