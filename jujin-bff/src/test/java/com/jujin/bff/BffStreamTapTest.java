package com.jujin.bff;

import com.jujin.bff.billing.BffStreamTap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffStreamTapTest {

    @Test
    void findsTurnEndAcrossChunks() {
        var tap = new BffStreamTap();
        tap.accept("event: text\ndata: {\"type\":\"model_delta\"}\n\n");
        assertNull(tap.turnEnd());
        tap.accept("event: turn_end\ndata: {\"type\":\"turn_end\",\"sessionId\":\"s1\",");
        tap.accept("\"turnId\":\"t1\"}\n\n");
        assertNotNull(tap.turnEnd());
        assertEquals("s1", tap.turnEnd().sessionId());
        assertEquals("t1", tap.turnEnd().turnId());
    }

    @Test
    void multibyteCharactersSplitAcrossByteChunksAreDecodedCorrectly() {
        var tap = new BffStreamTap();
        byte[] all = ("data: {\"type\":\"model_delta\",\"text\":\"茅台😀\"}\n\n"
            + "event: turn_end\ndata: {\"type\":\"turn_end\","
            + "\"sessionId\":\"s中文\",\"turnId\":\"t1\"}\n\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        // 在 emoji 的 4 字节中间切开，确保跨 chunk 解码不产生替换字符。
        int emoji = new String(all, java.nio.charset.StandardCharsets.UTF_8).indexOf("😀");
        int cut = new String(all, java.nio.charset.StandardCharsets.UTF_8)
            .substring(0, emoji).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
        tap.acceptBytes(all, cut);
        assertNull(tap.turnEnd());
        tap.acceptBytes(java.util.Arrays.copyOfRange(all, cut, all.length),
            all.length - cut);
        assertNotNull(tap.turnEnd(), "跨 chunk 的中文/emoji 不应破坏 turn_end 解析");
        assertEquals("s中文", tap.turnEnd().sessionId());
        assertEquals("t1", tap.turnEnd().turnId());
    }

    @Test
    void invalidUtf8BytesAreReplacedWithoutBlockingLaterTurnEnd() {
        var tap = new BffStreamTap();
        // 非法 UTF-8 起始字节 + 非法续字节：tap 按替换字符处理，但不能卡住后续解析。
        byte[] bad = new byte[]{(byte) 0xE4, (byte) 0x28};
        tap.acceptBytes(bad, bad.length);
        byte[] tail = "data: {\"type\":\"turn_end\",\"sessionId\":\"s1\","
            .concat("\"turnId\":\"t1\"}\n\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        tap.acceptBytes(tail, tail.length);
        assertNotNull(tap.turnEnd(), "非法 UTF-8 不得阻断后续 turn_end 解析");
        assertEquals("s1", tap.turnEnd().sessionId());
        assertEquals("t1", tap.turnEnd().turnId());
    }

    @Test
    void ignoresStreamsWithoutTurnEnd() {
        var tap = new BffStreamTap();
        tap.accept("data: {\"type\":\"turn_start\",\"turnId\":\"t1\",\"sessionId\":\"s1\"}\n\n");
        assertNull(tap.turnEnd());
    }
}
