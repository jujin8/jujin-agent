package com.jujin.agent.content.docs;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 字符集判定 —— A 股信息源的关键路径（GBK 到处都是）。
 *
 * <p>从 {@code WebFetcher} 抽到 {@link Charsets} 时**连测试一起搬**：
 * 判据是"字节怎么解码成文本"，属于文档侧，不属于网络侧。
 */
class CharsetsTest {

    @Test
    void charsetFromContentType_handlesCommonForms() {
        assertEquals("GBK", Charsets.charsetFromContentType("text/html; charset=GBK"));
        assertEquals("gb2312", Charsets.charsetFromContentType("text/html;charset=gb2312"));
        assertEquals("UTF-8", Charsets.charsetFromContentType("text/html; Charset=\"UTF-8\""));
        assertNull(Charsets.charsetFromContentType("text/html"));
        assertNull(Charsets.charsetFromContentType(null));
    }

    @Test
    void charsetFromMeta_detectsAndTolerates() {
        byte[] html = "<html><head><meta charset=\"gbk\"><title>t</title></head></html>"
            .getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("gbk", Charsets.charsetFromMeta(html));

        byte[] noMeta = "<html><body>x</body></html>".getBytes(StandardCharsets.ISO_8859_1);
        assertNull(Charsets.charsetFromMeta(noMeta));
    }
}
