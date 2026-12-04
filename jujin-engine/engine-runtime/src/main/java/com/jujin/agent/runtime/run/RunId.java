package com.jujin.agent.runtime.run;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * 一次 run 的标识 —— 一个小值类型，不是一个裸 {@code String}。
 *
 * <p>理由很实际：runId 会出现在工具输出、日志、SSE 事件、文件名（{@code runtime/runs/<id>.json}）里。
 * 裸 String 一旦与 accountId / code 混参，编译器不会拦；包一层就没有这个可能。
 *
 * <p>字符集刻意收窄到 {@code [A-Za-z0-9_-]}：它要当文件名用，越界字符等于给自己留一个路径穿越的口子。
 */
public record RunId(String value) {

    private static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final SecureRandom RANDOM = new SecureRandom();

    public RunId {
        if (value == null || !SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("非法 runId：" + value
                + "（只允许字母/数字/下划线/连字符，1–64 位）");
        }
    }

    public static RunId of(String value) {
        return new RunId(value);
    }

    /**
     * 生成新 id：{@code r-<epochSeconds 的 36 进制>-<6 位随机>}。
     *
     * <p>带时间前缀是为了**排序即时间序**（排查时按文件名排就是按时间排）；随机后缀避免同秒碰撞。
     */
    public static RunId generate(Clock clock) {
        long sec = Instant.now(clock).getEpochSecond();
        byte[] tail = new byte[3];
        RANDOM.nextBytes(tail);
        return new RunId("r-" + Long.toString(sec, 36) + "-" + HexFormat.of().formatHex(tail));
    }

    @Override public String toString() {
        return value;
    }
}
