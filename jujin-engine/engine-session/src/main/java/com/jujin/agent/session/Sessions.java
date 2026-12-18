package com.jujin.agent.session;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 会话 id 规则 —— **一处生成，多处使用**。
 *
 * <p>为什么不散在各处拼字符串：会话 id 同时出现在事件流文件路径、SSE 路径参数、
 * 前端路由、日志里。任何一处拼法不同（大小写、分隔符、是否带日期），
 * 就会变成"点进去是另一个会话"这种难查的问题。
 *
 * <p><b>当前规则：每个账户一个主会话</b>（`main`）。多会话（按任务分叉）是后续项 ——
 * 那时在这里加 `task(...)`，而不是在调用点临时拼。
 */
public final class Sessions {

    /** 业务日期时区：A 股/国内默认 Asia/Shanghai，不随服务器默认时区漂移。 */
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** 主会话 id（账户内唯一）。 */
    public static final String MAIN = "main";

    private Sessions() {}

    /** 主会话 id。 */
    public static String main() {
        return MAIN;
    }

    /**
     * 归档主会话后的新会话 id。
     *
     * <p>`main` 是固定 id，归档后不能再往里写，否则用户看到的是“清空了但下一条
     * 消息又消失”。归档返回这个新 id，客户端把它作为下一次发送的 sessionId；
     * 新会话在第一次写入时才真正出现在存储里。
     */
    public static String next() {
        return "s-" + java.time.LocalDate.now(BUSINESS_ZONE)
            + "-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    /** 按日期分叉的会话 id（预留给"每日复盘"这类场景，尚未启用）。 */
    public static String daily(LocalDate date) {
        return "daily-" + (date == null ? LocalDate.now(BUSINESS_ZONE) : date);
    }
}
