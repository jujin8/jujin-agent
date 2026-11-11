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
 * # 换端口 / 换拒绝范围 / 换拒绝话术 / 换日志
 * java tools/llm-stub/LlmStub.java --port 9098 --refuse policy,news --refuse-text "内容不合规"
 * </pre>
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

    private static final String DEFAULT_REFUSAL =
        "The request was rejected because it was considered high risk";

    public static void main(String[] args) throws Exception {
        int port = 9099;
        String refuse = "policy";
        String refusal = DEFAULT_REFUSAL;
        Path log = Path.of("/tmp/llm-stub-calls.log");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--refuse" -> refuse = args[++i];
                case "--refuse-text" -> refusal = args[++i];
                case "--log" -> log = Path.of(args[++i]);
                case "--help", "-h" -> {
                    System.out.println("""
                        java LlmStub.java [--port 9099] [--refuse policy,...] \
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
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String role = detectRole(request);
            boolean refuseThis = role != null && refusedRoles.contains(role);
            String content = refuseThis ? refusalText : SUPERSET;

            try {
                Files.writeString(logPath,
                    (refuseThis ? "REFUSED:" + role : "OK:" + (role == null ? "?" : role))
                        + "\t" + request.length() + "\t" + exchange.getRequestURI()
                        + "\t" + head(content) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception ignored) {
                // 日志失败不该影响应答
            }

            byte[] body = envelope(content).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });
        server.start();
        System.out.printf("LLM 桩已启动：http://127.0.0.1:%d/v1  （拒答: %s；日志: %s）%n",
            port, refusedRoles, log);
        Thread.currentThread().join();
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
    private static String envelope(String content) {
        return """
            {"id":"stub","object":"chat.completion","created":0,"model":"stub",
             "choices":[{"index":0,"finish_reason":"stop",
               "message":{"role":"assistant","content":%s}}],
             "usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
            """.formatted(quote(content));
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

    private static String head(String content) {
        String one = content.replace("\n", " ");
        return one.length() <= 60 ? one : one.substring(0, 60) + "…";
    }
}
