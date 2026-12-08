package com.jujin.agent.http.dto;

import java.util.List;

/**
 * 配置端点的响应 DTO —— 站点配方（`web_fetch` 的 siteId）与画像写入。
 *
 * <p>站点配方是**用户配置**：来源分 builtin / user 两类，内置不可删；
 * 「试抓」与运行期 `web_fetch` 走同一条路径，所以 `ok` 的判据（正文不像反爬页
 * 且 HTTP 200）与真实抓取一致。
 */
public final class ConfigViews {

    private ConfigViews() {}

    // ── 站点配方 ────────────────────────────────────────────

    /** `GET /api/sites`：内置 + 用户站点。 */
    public record SiteList(List<Site> sites) {}

    /** 一个站点配方；`url` 是带 `{name}` 占位的模板。 */
    public record Site(String id, String title, String url, List<String> params, String source) {}

    /** `PUT /api/sites/{id}`：保存回执。 */
    public record SiteSaved(String id, boolean saved) {}

    /** `DELETE /api/sites/{id}`：删除回执。 */
    public record SiteDeleted(String id, boolean deleted) {}

    /**
     * `POST /api/sites/verify`：试抓结果。
     *
     * <p>`suspect` 非空 = 内容像反爬页/JS 空壳（人读原因）；`ok` 才表示真的能抓。
     */
    public record SiteVerified(String url, int status, String title, int chars,
                               String suspect, boolean ok, String snippet) {}

    // ── 画像 ────────────────────────────────────────────────

    /** `PUT /api/profile`：写入回执。 */
    public record Success(boolean success) {}
}
