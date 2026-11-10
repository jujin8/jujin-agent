package com.jujin.agent.content.fetch;

import java.util.Locale;

/**
 * 抓回来的东西**像不像正文** —— 反爬页、JS 空壳与真文章的分界。
 *
 * <p>为什么单列一个类：判定要同时服务两条路径 —— 运行期的 `web_fetch`
 * 与配置界面的「试抓一次」。两套判据必然漂移，而这个项目已经在
 * 指标计算、Schema 两处吃过"两套实现各说各话"的亏。
 *
 * <p>实测背景（2026-11-10 真网络）：同一个查询词，百度返回 200 + 21 字「百度安全验证」，
 * 东方财富返回 200 + 491 字导航壳。**状态码完全正常，内容毫无用处**——
 * 这类失败比 404 坏得多，因为模型会把它们当资料。
 */
public final class ContentQuality {

    /** 低于这个长度几乎不可能是文章正文（被拦 / JS 空壳 / 跳转页）。 */
    public static final int MIN_ARTICLE_CHARS = 200;

    private ContentQuality() {}

    /**
     * 这段文本能不能当正文用？
     *
     * @return {@code null} 表示像正文；否则返回**人话原因**，可直接贴进工具输出或接口响应
     */
    public static String boilerplateReason(String text) {
        if (text == null || text.isBlank()) return "正文为空（可能是脚本渲染页面或二进制内容）";
        String t = text.trim();
        String head = t.substring(0, Math.min(400, t.length()));
        String lower = head.toLowerCase(Locale.ROOT);
        for (String marker : new String[]{"安全验证", "人机验证", "验证码", "访问受限", "请稍后重试",
                "captcha", "enable javascript", "需要启用 javascript", "javascript is required"}) {
            if (lower.contains(marker)) {
                return "命中反爬/验证页特征「" + marker + "」—— 换来源，或改用 web_search 拿别的链接";
            }
        }
        if (t.length() < MIN_ARTICLE_CHARS) {
            return "正文只有 " + t.length() + " 字符，多半不是文章正文；前 80 字："
                + head.replace('\n', ' ').substring(0, Math.min(80, head.length()));
        }
        return null;
    }
}
