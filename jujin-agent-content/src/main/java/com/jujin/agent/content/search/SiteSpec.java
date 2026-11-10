package com.jujin.agent.content.search;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一个站点的抓取配方：**站点 + 参数 → URL**。
 *
 * <p>为什么要有它：`web_fetch` 只认完整 URL，模型得自己拼查询串 —— 拼错一个分隔符
 * 就是 404，而且不同站点的参数名完全不可猜（`wd` / `q` / `keyword` / `searchWord`）。
 * 把站点写成数据（模板 + 参数名 + 编码），模型只需要"给我搜这个站、关键词是 X"。
 *
 * <p>安全：模板里只允许 {@code {param}} 占位与固定字符；参数值一律 URL 编码，
 * 并在拼接后仍走 {@code SsrfGuard} —— **站点可配不等于可以打内网**。
 *
 * @param id       站点标识（{@code eastmoney-search}）
 * @param title    人话名字（出现在工具输出里，让模型知道"这是哪个站的结果"）
 * @param urlTemplate 形如 {@code https://so.eastmoney.com/web/s?keyword={q}&page={page}}
 * @param params   声明的参数名 —— 未声明的参数一律拒绝（防止拼进意外内容）
 */
public record SiteSpec(String id, String title, String urlTemplate, java.util.Set<String> params) {

    public SiteSpec {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("站点 id 不得为空");
        if (urlTemplate == null || !urlTemplate.startsWith("http")) {
            throw new IllegalArgumentException("站点模板必须是 http(s) URL");
        }
        params = params == null ? java.util.Set.of() : java.util.Set.copyOf(params);
        // **声明与模板必须一致**：模板里有 {page} 却没声明 page，调用方永远不会传它，
        // 拼出来的 URL 会带着字面量 {page} 去请求 —— 站点可能返回 200 的空结果页。
        var declared = java.util.regex.Pattern.compile("\\{(\\w+)\\}");
        var m = declared.matcher(urlTemplate);
        var inTemplate = new java.util.LinkedHashSet<String>();
        while (m.find()) inTemplate.add(m.group(1));
        if (!inTemplate.equals(params)) {
            throw new IllegalArgumentException("站点 " + id + " 的参数声明与模板不一致：模板占位 "
                + inTemplate + "，声明 " + params);
        }
    }

    /** 填参 → 最终 URL；未声明的参数直接报错（静默忽略会拼出一个"看起来对"的错 URL）。 */
    public String resolve(Map<String, String> values) {
        var unknown = new LinkedHashMap<>(values);
        unknown.keySet().removeAll(params);
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("站点 " + id + " 不支持参数: " + unknown.keySet()
                + "（可用: " + params + "）");
        }
        String out = urlTemplate;
        for (var e : values.entrySet()) {
            out = out.replace("{" + e.getKey() + "}",
                URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8));
        }
        // **模板占位必须全部填满**：少传一个参数时，留下的 {page} 会让服务端返回 200
        // 但内容错误的页面 —— 比 404 更坏，模型会以为"这站没有这条信息"。
        var left = java.util.regex.Pattern.compile("\\{(\\w+)\\}").matcher(out);
        if (left.find()) {
            var missing = new java.util.LinkedHashSet<String>();
            do { missing.add(left.group(1)); } while (left.find());
            throw new IllegalArgumentException("站点 " + id + " 缺少参数: " + missing
                + "（可用: " + params + "）");
        }
        return out;
    }
}
