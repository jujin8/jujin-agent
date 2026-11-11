package com.jujin.agent.assess.core;

import java.util.function.Consumer;

/**
 * **半截 JSON 的字段预览** —— 从还在生成的 JSON 里，只抠出某个字符串字段的值。
 *
 * <h2>为什么需要它</h2>
 * 诊断里所有 LLM 节点的输出都是 JSON。把原始增量直接推给前端，用户看到的是
 * {@code {"llm_thesis":"…} 这样的字符流 —— 那是"活着"的证据，不是可读的正文。
 * 见过的做法有两种：等最后一次性给出（那就没有"逐字"了），或者在流里抠字段（本类）。
 *
 * <h2>它必须容忍什么</h2>
 * 输入是**任意位置切开**的片段：键名可能被切成两半、冒号后面可能还没出现引号、
 * 值里的转义序列可能只剩半个（{@code \} 结尾）、六字符的 unicode 转义（反斜杠 + u + 四位十六进制） 可能只到了两位。
 * 所以这里是一个**可暂停的状态机**：拿不准就停在原地，等下一段喂进来再继续，
 * 而不是猜或丢弃。
 *
 * <h2>不做什么</h2>
 * 只处理**一个**字段的第一个出现位置；不解析嵌套对象、不做类型转换、不校验整个 JSON 是否合法。
 * 它服务于"让用户看到正在写的那句话"，不是解析器 —— 真正的解析仍走 {@code JsonUtils}。
 */
public final class StreamFieldPreview {

    private enum State { SEEK_KEY, SEEK_COLON, SEEK_QUOTE, IN_VALUE, DONE }

    private final String field;
    private final StringBuilder raw = new StringBuilder();
    private final StringBuilder value = new StringBuilder();
    private int cursor;
    private State state = State.SEEK_KEY;

    public StreamFieldPreview(String field) {
        this.field = field;
    }

    /** 当前已解析出的完整值（未闭合也返回已有部分）。 */
    public String text() {
        return value.toString();
    }

    /** 是否已经找到字段并开始取值。 */
    public boolean started() {
        return state != State.SEEK_KEY;
    }

    /** 是否已经读到该字段的闭合引号。 */
    public boolean finished() {
        return state == State.DONE;
    }

    /**
     * 喂一段增量。
     *
     * @param chunk    新到的片段（可为 null/空）
     * @param onDelta 只收"本次新增的可读字符"（不是累积快照）；为 null 时只累积
     */
    public void feed(String chunk, Consumer<String> onDelta) {
        if (chunk != null && !chunk.isEmpty()) raw.append(chunk);
        int before = value.length();
        advance();
        if (onDelta != null && value.length() > before) {
            onDelta.accept(value.substring(before));
        }
    }

    private void advance() {
        while (cursor < raw.length()) {
            switch (state) {
                case SEEK_KEY -> {
                    // 键名可能被切成两半：用 indexOf 从当前游标找，找不到就等下一段
                    int i = raw.indexOf("\"" + field + "\"", cursor);
                    if (i < 0) return;                       // 还没到齐（或根本没有这个字段）
                    cursor = i + field.length() + 2;
                    state = State.SEEK_COLON;
                }
                case SEEK_COLON -> {
                    char c = raw.charAt(cursor);
                    if (Character.isWhitespace(c)) { cursor++; continue; }
                    if (c != ':') {                          // 不是我们要的那个键（例如键名出现子串），重找
                        state = State.SEEK_KEY;
                        cursor++;
                        continue;
                    }
                    cursor++;
                    state = State.SEEK_QUOTE;
                }
                case SEEK_QUOTE -> {
                    char c = raw.charAt(cursor);
                    if (Character.isWhitespace(c)) { cursor++; continue; }
                    if (c != '"') {                          // 值不是字符串（null/数字/对象）：放弃这个字段
                        state = State.DONE;
                        return;
                    }
                    cursor++;
                    state = State.IN_VALUE;
                }
                case IN_VALUE -> {
                    if (!consumeValueChar()) return;          // 需要更多输入（或已结束）
                }
                case DONE -> {
                    return;
                }
            }
        }
    }

    /** @return false = 等更多输入或已结束 */
    private boolean consumeValueChar() {
        char c = raw.charAt(cursor);
        if (c == '"') {                       // 未转义的引号 = 值结束
            cursor++;
            state = State.DONE;
            return false;
        }
        if (c != '\\') {                      // 普通字符
            value.append(c);
            cursor++;
            return true;
        }
        // 转义序列：可能只到了一半，等下一段
        if (cursor + 1 >= raw.length()) return false;
        char esc = raw.charAt(cursor + 1);
        switch (esc) {
            case '"' -> { value.append('"'); cursor += 2; return true; }
            case '\\' -> { value.append('\\'); cursor += 2; return true; }
            case '/' -> { value.append('/'); cursor += 2; return true; }
            case 'b' -> { value.append('\b'); cursor += 2; return true; }
            case 'f' -> { value.append('\f'); cursor += 2; return true; }
            case 'n' -> { value.append('\n'); cursor += 2; return true; }
            case 'r' -> { value.append('\r'); cursor += 2; return true; }
            case 't' -> { value.append('\t'); cursor += 2; return true; }
            case 'u' -> {
                if (cursor + 6 > raw.length()) return false;   // 六字符的 unicode 转义还没到齐
                String hex = raw.substring(cursor + 2, cursor + 6);
                try {
                    value.append((char) Integer.parseInt(hex, 16));
                } catch (NumberFormatException e) {
                    value.append('?');                          // 坏转义不拖垮整段预览
                }
                cursor += 6;
                return true;
            }
            default -> { value.append(esc); cursor += 2; return true; }
        }
    }
}
