package com.jujin.agent.content.fetch;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "200 但没有正文" 的识别 —— 这是真跑出来的教训。
 *
 * <p>2026-11-10 用真实网络跑三个站点配方：百度返回 200，正文是「百度安全验证」
 * （21 字）；东方财富返回 200，全是导航壳。两者都不是文章，但状态码一切正常。
 * 若原样交给模型，它会把这些当资料用 —— 所以抓取要能说"这不像正文"。
 */
class ContentQualityTest {

    @Test
    void antiBotPage_isFlagged() {
        String reason = ContentQuality.boilerplateReason("网络不给力，请稍后重试 返回首页 问题反馈");
        assertNotNull(reason);
        assertTrue(reason.contains("反爬") || reason.contains("200"), reason);
    }

    @Test
    void captchaMarker_isFlagged() {
        assertNotNull(ContentQuality.boilerplateReason("Please complete the CAPTCHA to continue"));
        assertNotNull(ContentQuality.boilerplateReason("访问受限，请完成人机验证"));
    }

    @Test
    void jsShellWithShortText_isFlagged() {
        String reason = ContentQuality.boilerplateReason("东方财富 扫一扫下载APP 东方财富产品 证券交易");
        assertNotNull(reason, "短正文要提示");
        assertTrue(reason.contains("字符"), reason);
    }

    @Test
    void realArticle_passes() {
        String article = "央行决定下调金融机构存款准备金率0.5个百分点，".repeat(20);
        assertNull(ContentQuality.boilerplateReason(article));
    }
}
