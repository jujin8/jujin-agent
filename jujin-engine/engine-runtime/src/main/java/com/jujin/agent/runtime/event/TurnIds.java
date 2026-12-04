package com.jujin.agent.runtime.event;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 一轮对话的稳定标识。
 *
 * <p>为什么会话事件需要它：一次回答可能跨多轮模型调用、多个工具、多个异步线程；
 * 只靠事件顺序推断"这几条属于同一次用户提问"在多轮工具调用时会错接。turnId 从
 * 用户输入被受理那一刻起固定下来，后续 user/assistant 消息、模型增量、工具事件、
 * 状态与账单都挂同一个值。
 *
 * <p>字符集与 sessionId 保持同一档（{@code [A-Za-z0-9._-]{1,64}}），便于放进 SSE
 * payload、日志和前端 key；生成时使用 UUID，不依赖时间，避免同毫秒碰撞。
 */
public final class TurnIds {

    public static final String PREFIX = "t_";

    private static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private TurnIds() {}

    /** 生成一个新的 turnId。 */
    public static String newId() {
        return PREFIX + UUID.randomUUID();
    }

    /** 客户端/调用方显式传入的 id：格式不合法时抛 IllegalArgumentException。 */
    public static String require(String value) {
        if (value == null || value.isBlank() || !SHAPE.matcher(value).matches()) {
            throw new IllegalArgumentException("非法 turnId：" + value
                + "（只允许字母/数字/点/下划线/连字符，1–64 位）");
        }
        return value;
    }

    /** 空值生成新 id，非空则按原样校验。 */
    public static String orNew(String value) {
        return value == null || value.isBlank() ? newId() : require(value);
    }

    public static boolean valid(String value) {
        return value != null && SHAPE.matcher(value).matches();
    }
}
