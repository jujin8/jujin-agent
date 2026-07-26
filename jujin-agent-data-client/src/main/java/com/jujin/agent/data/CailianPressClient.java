package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Fetches global financial news from Cailian Press (财联社 cls.cn).
 * Uses v1 API with local sign generation — zero auth, no API key required.
 *
 * <p><b>2026-07:</b> Old {@code nodeapi/telegraphList} endpoint (2026-05) is dead.
 * Replaced with {@code v1/roll/get_roll_list} which requires a local sign parameter
 * computed as {@code md5(sha1(sorted query parameters))}.
 */
public final class CailianPressClient {

    private static final String BASE_URL = "https://www.cls.cn/v1/roll/get_roll_list";
    private static final String APP_NAME = "CailianpressWeb";
    private static final String OS = "web";
    private static final String SV = "7.7.5";

    private final HttpClient http;

    public CailianPressClient() {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    }

    public record CailianArticle(String title, String content, String time) {}

    /**
     * Fetch latest telegraph news.
     * @param limit max number of articles to return (default 50)
     */
    public List<CailianArticle> fetch(int limit) throws IOException, InterruptedException {
        // Build signed URL
        String url = buildSignedUrl(limit);
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://www.cls.cn/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return List.of();
        return parse(resp.body(), limit);
    }

    /**
     * Build the signed request URL.
     * Sign = md5(sha1(sorted query string))
     */
    static String buildSignedUrl(int limit) {
        var params = new java.util.TreeMap<String, String>();
        params.put("appName", APP_NAME);
        params.put("os", OS);
        params.put("sv", SV);
        params.put("last_time", "");
        params.put("refresh_type", "1");
        params.put("rn", String.valueOf(limit));

        // Build sorted query string
        String qs = params.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining("&"));

        // sign = md5(sha1(qs))
        String sign = md5(sha1(qs));
        return BASE_URL + "?" + qs + "&sign=" + sign;
    }

    private static String sha1(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return bytesToHex(digest);
        } catch (Exception e) {
            throw new RuntimeException("SHA-1 not available", e);
        }
    }

    private static String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return bytesToHex(digest);
        } catch (Exception e) {
            throw new RuntimeException("MD5 not available", e);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        var sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private List<CailianArticle> parse(String body, int limit) {
        List<CailianArticle> results = new ArrayList<>();
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return results;
            Integer code = root.getInt("errno");
            // errno should be 0 for success; also accept missing errno (some formats)
            if (code != null && code != 0) return results;
            JsonObject data = root.getObject("data");
            if (data == null) return results;
            JsonArray arr = data.getArray("roll_data");
            if (arr == null) return results;
            for (int i = 0; i < Math.min(arr.size(), limit); i++) {
                JsonObject item = arr.getObject(i);
                if (item == null) continue;
                String title = nvs(item, "title");
                String content = nvs(item, "content");
                String brief = nvs(item, "brief");
                if (title.isBlank() && content.isBlank() && brief.isBlank()) continue;
                // Use brief as fallback title
                if (title.isBlank()) title = brief;
                if (content.isBlank()) content = brief;
                long ctime = item.getLong("ctime") != null ? item.getLong("ctime") : 0L;
                String time = ctime > 0
                    ? Instant.ofEpochSecond(ctime).atZone(ZoneId.of("Asia/Shanghai"))
                        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    : "";
                results.add(new CailianArticle(title,
                    content.length() > 200 ? content.substring(0, 200) : content, time));
            }
        } catch (Exception ignored) {}
        return results;
    }

    private static String nvs(JsonObject obj, String key) {
        if (obj == null) return "";
        String v = obj.getString(key);
        return v != null ? v : "";
    }

    public static String format(List<CailianArticle> articles) {
        if (articles.isEmpty()) return "";
        var sb = new StringBuilder("财联社快讯 (最近" + articles.size() + "条):\n");
        for (var a : articles)
            sb.append("[").append(a.time()).append("] ").append(a.title())
              .append(a.content().isBlank() ? "" : " — " + a.content()).append("\n");
        return sb.toString();
    }
}
