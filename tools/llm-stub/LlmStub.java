import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * **可预期的模型端桩服务** —— 用来验证"模型出错时应用怎么表现"，而不是碰运气。
 *
 * <h2>为什么需要它</h2>
 * 单测能证明逻辑，证明不了"装配起来之后整条链路怎么反应"。而真实模型的行为不可控：
 * 拒答是瞬时的（同一段提示词换个时刻就能过，2026-11-11 实测），429/超时也不在你需要的时候出现。
 * 这个桩把模型端变成一个**可以按剧本出错的对手**。
 *
 * <h2>用法</h2>
 * <pre>
 * # 默认：凡是"政策分析师"的提示词一律拒答，其余返回一份合法 JSON
 * java tools/llm-stub/LlmStub.java
 *
 * # 然后把应用指过来（环境变量优先于 config.json）
 * LLM_BASE_URL=http://127.0.0.1:9099/v1 java -jar jujin-agent-app/target/jujin-agent.jar
 * curl 'http://127.0.0.1:8081/api/analysis/600519?mode=light'
 *
 * # 换端口 / 换失败范围 / 换拒绝话术 / 换日志
 * java tools/llm-stub/LlmStub.java --port 9098 --roles policy,news --refuse-text "内容不合规"
 *
 * # 429 限流（瞬时故障：只失败第一次，第二次正常 —— 验证"重试之后能恢复"）
 * java tools/llm-stub/LlmStub.java --roles policy --fail 429 --fail-count 1
 *
 * # 超时（请求挂住不回，等客户端自己的 deadline 触发）
 * java tools/llm-stub/LlmStub.java --roles policy --fail timeout --fail-count 1
 *
 * # 输出被截断（HTTP 200 + finish_reason=length + 半截 JSON）
 * java tools/llm-stub/LlmStub.java --roles policy --fail trunc
 *
 * # 服务端 5xx（默认 500；也可 --fail 502）
 * java tools/llm-stub/LlmStub.java --roles policy --fail 5xx --fail-count 1
 *
 * # 空响应：200 但正文 0 字节（协议层异常）／200 但 content 为空串（模型空壳）
 * java tools/llm-stub/LlmStub.java --roles policy --fail empty
 * java tools/llm-stub/LlmStub.java --roles policy --fail empty-content
 *
 * # 丢包：响应声称 N 字节、只写一半就断开（传输层中断）
 * java tools/llm-stub/LlmStub.java --roles policy --fail drop
 *
 * # 慢响应：拖 N 毫秒再回（默认 160000 = 超过客户端 150s deadline）
 * java tools/llm-stub/LlmStub.java --roles policy --fail slow
 * java tools/llm-stub/LlmStub.java --roles policy --fail slow --slow-ms 100000   # 慢但能成
 *
 * # 先要工具、再给结论（走经理的工具循环，不是失败）：失败 1 次后正常返回 JSON
 * java tools/llm-stub/LlmStub.java --roles manager --fail tool-calls --fail-count 1
 * java tools/llm-stub/LlmStub.java --roles manager --fail tool-calls --tool-name no_such_tool
 *
 * # 流式 SSE：按 text/event-stream 分帧吐字（压 chatTurnStream / LlmStreamParser）
 * java tools/llm-stub/LlmStub.java --roles manager --fail sse
 * java tools/llm-stub/LlmStub.java --roles manager --fail sse --sse-chunks 5
 * </pre>
 *
 * <h2>三种失败模式，覆盖三类"模型端不听话"</h2>
 * <ul>
 *   <li>{@code --fail none}（默认）：政策提示词返回一句**拒答文本** —— HTTP 200，正文不是 JSON；</li>
 *   <li>{@code --fail 429}：返回 **HTTP 429** + 限流错误体 —— 典型的瞬时故障，重试应当能过；</li>
 *   <li>{@code --fail timeout}：**不回响应**，让客户端等到自己的 deadline —— 最贵的一种，
 *       也是最容易被误判成"模型卡住"的一种；</li>
 *   <li>{@code --fail trunc}：**HTTP 200 但正文被截断**（{@code finish_reason=length} +
 *       半截 JSON）—— 真实模型在 reasoning 吃满预算时就是这么回来的，
 *       最容易被误当成"格式坏了"；</li>
 *   <li>{@code --fail 5xx} / {@code 500} / {@code 502}：**服务端错误**（网关抖动、上游过载）。
 *       与 429 同属"等一会儿再试可能就好"的一类，正好检验退避策略；</li>
 *   <li>{@code --fail empty}：**200 但 HTTP 正文 0 字节** —— 协议层异常（代理截断、网关 bug），
 *       连 OpenAI 外壳都没有；</li>
 *   <li>{@code --fail empty-content}：**200 且外壳正常，但 {@code content} 为空串** ——
 *       模型空壳（推理模型偶发 finish=stop 无正文），客户端有专门的抬预算/退避重试；</li>
 *   <li>{@code --fail drop}：**响应写到一半断开**（声称 Content-Length=N，只写 N/2 就 close）——
 *       传输层中断（链路抖动、LB 掐连接、代理超时）。与"空 body"的区别是：
 *       那边是**完整的 0 字节**，这边是**承诺了长度却没写完**；</li>
 *   <li>{@code --fail slow}：**拖 N 毫秒再回**（{@code --slow-ms}，默认 160000）。
 *       用来区分两种"慢"：慢到超过客户端 deadline（该失败）、以及慢但仍在预算内（该成功）；</li>
 *   <li>{@code --fail sse}：**不是失败，是流式协议** —— 按 {@code text/event-stream} 分帧吐字
 *       （{@code delta.content} 增量 + 可选 usage 帧 + {@code [DONE]}）。
 *       压的是 {@code chatTurnStream} 与 {@code LlmStreamParser} 的拼帧正确性；</li>
 *   <li>{@code --fail tool-calls}：**不是失败，是正常的协议响应** ——
 *       返回 {@code finish_reason=tool_calls} + 一个工具调用（默认 {@code search_news}），
 *       让经理的工具循环真的转起来。{@code --fail-count 1} = 先要一次工具、第二次给结论；
 *       0 = 一直要工具（看循环撞到 MAX_TURNS 之后怎么收场）。</li>
 * </ul>
 * {@code --fail-count N} 控制"每个角色失败几次"：默认 0 = 一直失败（验证降级路径），
 * 设 1 则只失败第一次（验证"重试恢复"）。
 *
 * <h2>用之前先换一个"当天没诊断过"的标的</h2>
 * 应用有分析师缓存（{@code store/diagnosis/analyst-cache/<市场>_<代码>_<日期>_<风格>_role_*.json}）：
 * 同一天对同一只股票再跑，命中缓存就**根本不发 LLM 请求**，桩看到 0 次调用 ——
 * 那不是桩的问题。验证时换一只没跑过的股票（或清掉当日缓存）。
 *
 * <h2>每次验证都起一个新的桩</h2>
 * {@code --fail-count} 是**按进程累计**的：验证"失败一次再恢复"时，如果桩已经处理过同一角色的请求，
 * 计数早就用掉了，应用看到的就是"一直正常"。实测踩到过一次，白跑一轮。
 * 每次 probe 前 {@code pkill -f LlmStub} 再起，并看启动横幅确认模式与 fail-count。
 *
 * <h2>它记什么</h2>
 * 每次请求追加一行到 {@code --log}（默认 {@code /tmp/llm-stub-calls.log}）：
 * {@code 判定<TAB>请求字节数<TAB>路径<TAB>返回内容头}。
 * 「政策节点到底打了几次」这类问题，看这个文件就是答案（拒答重试一次 = 两行 POLICY）。
 *
 * <h2>边界</h2>
 * 它**不是**模型模拟器：不推理、不遵守 tool_calls 协议细节，只按剧本返回 200 + 一段文本。
 * 专门用于"正常 JSON 之外的输入，应用能不能分辨并如实报告"这类验证。
 *
 * <p>为什么用 Java 而不是 Python：本机沙箱里 Python 起的监听端口**绑得通但连不上**，
 * Java 的可以（同样是一行命令启动）。这是实测结论，不是偏好。
 */
public class LlmStub {

    /** 各类节点期望的字段合集 —— 一个超集 JSON，让大多数节点都能解析通过。 */
    private static final String SUPERSET = """
        {"llm_sentiment":"neutral","llm_confidence":50,"llm_summary":"桩输出",
         "llm_catalyst_summary":"桩","llm_catalyst_identified":[],"llm_catalyst_near_term":"桩",
         "llm_assumption_summary":"桩","llm_critical_assumptions":[],"llm_assumption_key_risks":[],
         "llm_assumption_quality":"adequate","llm_thesis":"桩论点","llm_overall_sentiment":"neutral",
         "llm_conflicts":[],"llm_debate_argument":"桩","llm_debate_conviction":"medium",
         "llm_debate_confidence":"medium","llm_risk_argument":"桩","llm_risk_position":"20%",
         "llm_risk_confidence":"medium","llm_neutral_net_tilt":"neutral",
         "llm_neutral_stronger_side":"tie","llm_neutral_agreement":[],
         "llm_neutral_disagreement":"桩","llm_neutral_bull_strongest":"桩",
         "llm_neutral_bear_strongest":"桩","llm_neutral_blind_spots":[],
         "llm_neutral_confidence":"medium","llm_neutral_advice":"桩",
         "llm_observer_insight":"桩","llm_observer_flaws":"桩","llm_observer_inversion":"桩",
         "llm_observer_principles":"桩","llm_observer_quality":"高概率","llm_observer_advice":"桩",
         "llm_plan":"桩计划","llm_plan_entry_range":"10-11","llm_plan_stop_loss":"9",
         "llm_plan_target":"12","llm_plan_horizon":"短期","llm_plan_catalysts":[],
         "llm_plan_risk_reward":"中性","llm_plan_overall_bias":"neutral",
         "llm_trader_strategy":"桩策略","llm_trader_action":"持有",
         "llm_trader_entry_method":"一次性","llm_trader_entry_timing":"开盘竞价",
         "llm_trader_max_position":"100","llm_trader_stop_loss_action":"收盘确认止损",
         "llm_trader_constraints":[],"llm_trader_pre_market_notes":"桩",
         "llm_pm_decision":"HOLD","llm_pm_confidence":50,"llm_pm_position":0,
         "llm_pm_reasoning":"桩","llm_pm_risk":"桩","llm_pm_exit_plan":"桩",
         "llm_pm_stockholders_plan":"桩","llm_pm_invalidation":[]}
        """;

    /** 角色 → 系统提示词里的特征串（命中即按剧本拒答）。 */
    private static final List<String[]> ROLES = List.of(
        new String[]{"policy", "policy analyst|Five-layer policy framework"},
        new String[]{"market", "technical analyst"},
        new String[]{"fundamentals", "fundamental analyst|GARP analyst|value analyst"},
        new String[]{"news", "news analyst"},
        new String[]{"sentiment", "sentiment analyst"},
        new String[]{"lockup", "lockup/reduction analyst"},
        new String[]{"hot_money", "hot-money / capital flow analyst"},
        new String[]{"manager", "investment research manager"},
        new String[]{"plan", "investment strategist"},
        new String[]{"trader", "execution trader"},
        new String[]{"pm", "Portfolio Manager"},
        new String[]{"debate", "researcher for"},
        new String[]{"risk", "risk-taker|risk manager|risk analyst"});

    /** 半截 JSON：字符串不闭合、对象缺右括号 —— 模型被预算截断时的真实形状。 */
    private static final String TRUNCATED =
        "{\"llm_sentiment\":\"neutral\",\"llm_confidence\":50,"
            + "\"llm_summary\":\"桩输出被截断，后面的内容没写完";

    private static final String DEFAULT_REFUSAL =
        "The request was rejected because it was considered high risk";

    public static void main(String[] args) throws Exception {
        int port = 9099;
        String refuse = "policy";
        String failMode = "none";          // …|slow|tool-calls|sse
        int failCount = 0;                 // 0 = 一直失败；N = 每个角色只失败 N 次
        long slowMs = 160_000;             // --fail slow 的拖延时长（默认超过客户端 150s deadline）
        String toolName = "search_news";    // --fail tool-calls 要调用的工具
        String toolArgs = "{\"query\":\"600519 政策\"}";
        int sseChunks = 4;                 // --fail sse 把正文切成几帧
        String refusal = DEFAULT_REFUSAL;
        Path log = Path.of("/tmp/llm-stub-calls.log");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--roles", "--refuse" -> refuse = args[++i];
                case "--fail" -> failMode = args[++i];
                case "--fail-count" -> failCount = Integer.parseInt(args[++i]);
                case "--slow-ms" -> slowMs = Long.parseLong(args[++i]);
                case "--tool-name" -> toolName = args[++i];
                case "--tool-args" -> toolArgs = args[++i];
                case "--sse-chunks" -> sseChunks = Integer.parseInt(args[++i]);
                case "--refuse-text" -> refusal = args[++i];
                case "--log" -> log = Path.of(args[++i]);
                case "--help", "-h" -> {
                    System.out.println("""
                        java LlmStub.java [--port 9099] [--roles policy,...] \
                        [--fail none|429|5xx|timeout|trunc|empty|empty-content|drop|slow|tool-calls] \
                        [--fail-count N] [--slow-ms N] [--tool-name n] [--tool-args json] \
                        [--sse-chunks N] \
                        [--refuse-text "..."] [--log /tmp/llm-stub-calls.log]
                        可用角色: %s""".formatted(ROLES.stream().map(r -> r[0]).toList()));
                    return;
                }
                default -> { System.err.println("未知参数: " + args[i]); return; }
            }
        }

        // lambda 里只能用 effectively-final：参数会被 --refuse/--refuse-text 改写，先固化
        final List<String> refusedRoles = List.of(refuse.split(","));
        final String refusalText = refusal;
        final Path logPath = log;
        final String mode = failMode;
        final long slow = slowMs;
        final String tool = toolName;
        final String argsJson = toolArgs;
        final int chunks = Math.max(1, sseChunks);
        final int failTimes = failCount;
        var failedSoFar = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        // 必须并发：默认 executor 是单线程，"timeout 剧本"会把后续请求全部堵在队列里 ——
        // 实测踩到：政策第一次挂住后，重试那次也超时，连不相关的分析师一起掉，看起来像产品 bug。
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String role = detectRole(request);
            boolean targeted = role != null && refusedRoles.contains(role);
            int seen = targeted ? failedSoFar.merge(role, 1, Integer::sum) : 0;
            boolean failThis = targeted && (failTimes <= 0 || seen <= failTimes);

            if (failThis && "timeout".equals(mode)) {
                // 挂住不回：让客户端自己的 deadline 触发（最贵的一条路径，故意保留它的真实耗时）
                try { log(logPath, "TIMEOUT:" + role, request, "-"); } catch (Exception ignored) { }
                sleepQuietly(160_000);   // 略大于客户端 deadline（150s），够它先放弃
                closeQuietly(exchange);
                return;
            }
            if (failThis && "sse".equals(mode)) {
                // 流式协议：分帧吐字 + 结束帧 + [DONE]。不是故障剧本，是另一条**正常**通道。
                try { log(logPath, "SSE:" + role, request, "-"); } catch (Exception ignored) { }
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.getResponseHeaders().add("Cache-Control", "no-cache");
                exchange.sendResponseHeaders(200, 0);      // 0 = chunked
                try (OutputStream os = exchange.getResponseBody()) {
                    for (String part : splitInto(SUPERSET, chunks)) {
                        writeSse(os, "{\"choices\":[{\"index\":0,\"delta\":{\"content\":"
                            + quote(part) + "}}]}");
                    }
                    writeSse(os, "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}");
                    // usage 通常在最后一帧（客户端开了 stream_options.include_usage）
                    writeSse(os, "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,"
                        + "\"completion_tokens\":10,\"total_tokens\":20}}");
                    os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (Exception ignored) { }
                closeQuietly(exchange);
                return;
            }
            if (failThis && "tool-calls".equals(mode)) {
                // 这是一次**正常的协议响应**：模型说"我要调工具"，不是故障。
                // AgentLoop 会执行它、把结果回灌、再来一轮 —— 第二次（fail-count 用尽后）给结论。
                try { log(logPath, "TOOLCALL:" + role + "(" + tool + ")", request, "-"); } catch (Exception ignored) { }
                byte[] body = toolCallEnvelope(tool, argsJson).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (failThis && "slow".equals(mode)) {
                // 拖 N 毫秒再回：模拟"模型很慢"。超过客户端 deadline 的那次会被放弃，
                // 但桩仍会把响应写完 —— 这样才能看出客户端是不是真的不再等它。
                try { log(logPath, "SLOW:" + role + "(" + slow + "ms)", request, "-"); } catch (Exception ignored) { }
                sleepQuietly(slow);
            }
            if (failThis && "drop".equals(mode)) {
                // 声称完整长度、只写一半就断开：客户端会拿到"fixed content-length: N, bytes received: M"
                byte[] full = envelope(SUPERSET, "stop").getBytes(StandardCharsets.UTF_8);
                int half = full.length / 2;
                try { log(logPath, "DROP:" + role, request, "-"); } catch (Exception ignored) { }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, full.length);   // 承诺 N 字节
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(full, 0, half);                     // 只写一半
                    os.flush();
                } catch (Exception ignored) { }
                closeQuietly(exchange);                          // 然后断开
                return;
            }
            if (failThis && "empty".equals(mode)) {
                // 200 + 零字节正文：连 JSON 外壳都没有，模拟代理截断/网关 bug
                try { log(logPath, "EMPTY:" + role, request, "-"); } catch (Exception ignored) { }
                exchange.sendResponseHeaders(200, -1);   // -1 = no response body
                closeQuietly(exchange);
                return;
            }
            if (failThis && "empty-content".equals(mode)) {
                // 200 + 正常外壳 + content 空串：模型空壳（推理模型偶发）
                byte[] body = envelope("", "stop").getBytes(StandardCharsets.UTF_8);
                try { log(logPath, "EMPTY-CONTENT:" + role, request, "-"); } catch (Exception ignored) { }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (failThis && serverErrorStatus(mode) > 0) {
                int status = serverErrorStatus(mode);
                byte[] body = ("{\"error\":{\"message\":\"upstream overloaded (stub " + status + ")\","
                    + "\"type\":\"server_error\"}}").getBytes(StandardCharsets.UTF_8);
                try { log(logPath, status + ":" + role, request, "-"); } catch (Exception ignored) { }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }
            if (failThis && "429".equals(mode)) {
                byte[] body = ("{\"error\":{\"message\":\"rate limit exceeded (stub)\","
                    + "\"type\":\"rate_limit_error\"}}").getBytes(StandardCharsets.UTF_8);
                try { log(logPath, "429:" + role, request, "-"); } catch (Exception ignored) { }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(429, body.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
                return;
            }

            // 只有 --fail none 才是"拒答剧本"；429/timeout 是"故障剧本"，故障次数用尽后必须
            // 正常返回 —— 否则"从 429 恢复"这件事永远验证不了（第二次仍会被拒）。
            boolean refuseThis = targeted && !failThis && "none".equals(mode);
            boolean truncThis = failThis && "trunc".equals(mode);
            // 半截 JSON：字符串不闭合、对象缺右括号 —— 配合 finish_reason=length，
            // 就是"reasoning 吃满预算、正文被截在字符串中段"的真实形状。
            String content = truncThis ? TRUNCATED
                : (refuseThis ? refusalText : SUPERSET);

            try {
                log(logPath, refuseThis ? "REFUSED:" + role : "OK:" + (role == null ? "?" : role),
                    request, head(content));
            } catch (Exception ignored) {
                // 日志失败不该影响应答
            }

            byte[] body = envelope(content, truncThis ? "length" : "stop")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });
        server.start();
        System.out.printf("LLM 桩已启动：http://127.0.0.1:%d/v1  （拒答: %s；日志: %s）%n",
            port, refusedRoles, log);
        Thread.currentThread().join();
    }

    /** {@code --fail 5xx} → 500；{@code 500}/{@code 502} 可显式指定；其余返回 0。 */
    private static int serverErrorStatus(String mode) {
        return switch (mode) {
            case "5xx", "500" -> 500;
            case "502" -> 502;
            default -> 0;
        };
    }

    private static void log(Path logPath, String verdict, String request, String contentHead)
            throws java.io.IOException {
        Files.writeString(logPath,
            verdict + "\t" + request.length() + "\t" + contentHead + "\n",
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void closeQuietly(com.sun.net.httpserver.HttpExchange ex) {
        try { ex.close(); } catch (Exception ignored) { }
    }

    /** 从请求体里认出这是哪个角色的提示词（认不出返回 null → 按正常返回）。 */
    private static String detectRole(String request) {
        String lower = request.toLowerCase(java.util.Locale.ROOT);
        for (String[] role : ROLES) {
            for (String marker : role[1].split("\\|")) {
                if (lower.contains(marker.toLowerCase(java.util.Locale.ROOT))) return role[0];
            }
        }
        return null;
    }

    /** OpenAI 兼容响应外壳（content 一定是**合法 JSON 字符串**，否则测出来的是桩的 bug）。 */
    private static String envelope(String content, String finishReason) {
        return """
            {"id":"stub","object":"chat.completion","created":0,"model":"stub",
             "choices":[{"index":0,"finish_reason":"%s",
               "message":{"role":"assistant","content":%s}}],
             "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
            """.formatted(finishReason, quote(content));
    }

    /** tool_calls 外壳：content 为 null、finish_reason=tool_calls，arguments 是**字符串化的 JSON**。 */
    private static String toolCallEnvelope(String toolName, String argsJson) {
        return """
            {"id":"stub","object":"chat.completion","created":0,"model":"stub",
             "choices":[{"index":0,"finish_reason":"tool_calls",
               "message":{"role":"assistant","content":null,"tool_calls":[
                 {"id":"call_stub_1","type":"function",
                  "function":{"name":%s,"arguments":%s}}]}}],
             "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
            """.formatted(quote(toolName), quote(argsJson));
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> { }
                case '\t' -> b.append("\\t");
                default -> b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** 把正文切成 n 段（每段一个 delta 帧）。 */
    private static List<String> splitInto(String text, int n) {
        var out = new ArrayList<String>();
        int size = Math.max(1, text.length() / n);
        for (int i = 0; i < text.length(); i += size) {
            out.add(text.substring(i, Math.min(text.length(), i + size)));
        }
        return out;
    }

    private static void writeSse(OutputStream os, String json) throws java.io.IOException {
        os.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private static String head(String content) {
        String one = content.replace("\n", " ");
        return one.length() <= 60 ? one : one.substring(0, 60) + "…";
    }
}
