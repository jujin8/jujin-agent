package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import com.jujin.agent.storage.Market;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 新浪复权因子 — {@code /realstock/company/{mkt}{code}/qfq.js}。
 *
 * <p>返回<b>前复权因子变化点序列</b>（date → f），是 {@code AdjFactorStore}
 * （东财分红推导）之外唯一的免费交叉校验源。我们的复权方案 A 把"真实价 +
 * 因子点"作为一切回测的前复权口径，因子错了赔的是全部历史收益数字——
 * 所以需要第二源定期对账，而不是只信一家。
 *
 * <h3>口径关系（与 AdjFactorStore 对齐的关键）</h3>
 * 新浪 f 以自身最新变化点为 1.0、越早越大；我们的累计因子 C 以最早事件
 * 起算、越晚越大。两者的换算：
 * <pre>ourScale(t) = C(t)/C(latest) = 1 / f_sina(t)</pre>
 * 即本类输出的 f 取倒数后应等于 {@code AdjFactorStore} 的前复权缩放系数。
 */
public final class SinaAdjFactorClient {

    private static final Logger LOG = LoggerFactory.getLogger(SinaAdjFactorClient.class);

    private static final String URL = "https://finance.sina.com.cn/realstock/company/";

    private final HttpGateway http;

    public SinaAdjFactorClient(HttpGateway http) { this.http = http; }

    /**
     * 复权因子变化点（date → f，日期升序）。空列表 = 该股确实没有复权事件。
     *
     * <p><b>响应异常一律抛 IOException</b>（拦截页/限流/接口变更）—— 早期实现在解析
     * 失败时返回空列表，调用方（全市场重推）把"幅度源不可用"当成"该股无事件"，
     * 合并推导静默退化为纯东财口径，与磁盘内容相同时既不写盘也不计异常，
     * 导致整批重推"0 异常 0 变化"却毫无效果（2026-10-16 核验）。
     */
    public List<Point> fetch(String code, Market market) throws IOException, InterruptedException {
        // 仅 A 股：6/9 开头沪市，其余深市（新浪同域名）
        String prefix = code.startsWith("6") || code.startsWith("9") ? "sh" : "sz";
        String url = URL + prefix + code + "/qfq.js";
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(12))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://finance.sina.com.cn/")
            .GET().build();
        var resp = http.send(req);
        if (resp.statusCode() != 200) {
            throw new IOException("sina adj factor API error " + resp.statusCode());
        }
        return parse(resp.body());
    }

    /** A 股便捷入口（自动推导 sh/sz 前缀）。 */
    public List<Point> fetchCn(String code) throws IOException, InterruptedException {
        return fetch(code, Market.CN);
    }

    /**
     * 解析 qfq.js 响应；<b>不是 qfq.js 载荷时抛 IOException</b>，不做静默空返回。
     *
     * <p>合法但无事件的响应形如 {@code var sh600000qfq={"total":0,"data":[]};}
     * —— 含 {@code "data":} 且解析出 0 条，属于"确实无数据"，返回空列表。
     */
    private List<Point> parse(String body) throws IOException {
        int i = body.indexOf("\"data\":");
        if (i < 0) {
            String snippet = body.length() > 120 ? body.substring(0, 120) + "..." : body;
            throw new IOException("sina qfq.js 非预期响应（" + body.length() + " 字符）: " + snippet.replace('\n', ' '));
        }
        var out = new ArrayList<Point>();
        try {
            int start = body.indexOf('[', i);
            int end = body.indexOf(']', start);
            if (start < 0 || end < 0) throw new IOException("sina qfq.js data 数组不完整");
            JsonArray arr = JsonUtils.parseArray(body.substring(start, end + 1));
            for (int k = arr.size() - 1; k >= 0; k--) {   // 接口倒序 → 翻转为升序
                JsonObject o = arr.getObject(k);
                if (o == null) continue;
                String d = o.getString("d");
                Double f = o.getDouble("f");
                if (d == null || f == null || f <= 0) continue;
                out.add(new Point(LocalDate.parse(d), f));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            LOG.warn("sina adj factor parse failed: {} ({} chars)", e.getMessage(), body.length());
            throw new IOException("sina qfq.js 解析失败: " + e.getMessage(), e);
        }
        return out;
    }

    /** 一个复权因子变化点 — {@code date} 起 {@code factor} 生效（新浪口径）。 */
    public record Point(LocalDate date, double factor) {}
}
