package com.jujin.agent.data.session;

import java.time.LocalDate;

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

    /** 主会话 id（账户内唯一）。 */
    public static final String MAIN = "main";

    private Sessions() {}

    /** 主会话 id。 */
    public static String main() {
        return MAIN;
    }

    /** 按日期分叉的会话 id（预留给"每日复盘"这类场景，尚未启用）。 */
    public static String daily(LocalDate date) {
        return "daily-" + (date == null ? LocalDate.now() : date);
    }
}
