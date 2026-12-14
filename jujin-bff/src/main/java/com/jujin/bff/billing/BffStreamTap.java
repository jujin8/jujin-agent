package com.jujin.bff.billing;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 从 SSE 字节流中找 turn_end 的 sessionId/turnId；只保留有限尾部，避免流式响应占满内存。 */
public final class BffStreamTap {

    public record TurnRef(String sessionId, String turnId) {}

    private static final Pattern TURN_ID = Pattern.compile("\"turnId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SESSION_ID = Pattern.compile("\"sessionId\"\\s*:\\s*\"([^\"]+)\"");
    private static final int MAX_BUFFER = 256 * 1024;

    private final StringBuilder tail = new StringBuilder();
    /** 跨 chunk 的 UTF-8 残片（解码必须等完整字符，否则中文/emoji 会被切成乱码）。 */
    private final ByteArrayOutputStream carry = new ByteArrayOutputStream();
    private TurnRef turnEnd;

    /** 字节流入口：增量解码 UTF-8，跨 chunk 的多字节字符不会被截断。 */
    public synchronized void acceptBytes(byte[] data, int length) {
        if (turnEnd != null || data == null || length <= 0) return;
        carry.write(data, 0, length);
        byte[] all = carry.toByteArray();
        int complete = completeUtf8Prefix(all);
        if (complete > 0) accept(new String(all, 0, complete, StandardCharsets.UTF_8));
        carry.reset();
        if (complete < all.length) carry.write(all, complete, all.length - complete);
    }

    /** 返回字节数组中最后一个完整 UTF-8 字符的结束位置（不完整的尾字节留给下一次）。 */
    private static int completeUtf8Prefix(byte[] bytes) {
        int i = 0;
        while (i < bytes.length) {
            int b0 = bytes[i] & 0xFF;
            int need;
            if (b0 < 0x80) {
                i++;
                continue;
            } else if ((b0 & 0xE0) == 0xC0) {
                need = 1;
            } else if ((b0 & 0xF0) == 0xE0) {
                need = 2;
            } else if ((b0 & 0xF8) == 0xF0) {
                need = 3;
            } else {
                i++;   // 非法起始字节：按单字节处理（后续 new String 会替换）
                continue;
            }
            if (i + need >= bytes.length) return i;   // 尾部不完整
            boolean ok = true;
            for (int k = 1; k <= need; k++) {
                if ((bytes[i + k] & 0xC0) != 0x80) {
                    ok = false;
                    break;
                }
            }
            i += ok ? need + 1 : 1;
        }
        return bytes.length;
    }

    public void accept(String chunk) {
        if (chunk == null || chunk.isEmpty() || turnEnd != null) return;
        tail.append(chunk);
        if (tail.length() > MAX_BUFFER) tail.delete(0, tail.length() - MAX_BUFFER);
        if (tail.indexOf("\"turn_end\"") < 0) return;
        Matcher turn = TURN_ID.matcher(tail);
        Matcher session = SESSION_ID.matcher(tail);
        if (turn.find() && session.find()) {
            turnEnd = new TurnRef(session.group(1), turn.group(1));
        }
    }

    public TurnRef turnEnd() { return turnEnd; }
}
