package com.jujin.agent.http.dto;

import java.util.List;

/**
 * 诊断记忆列表的响应 DTO。
 *
 * <p>此前 `entries` 是一个自由对象数组（契约里只写了"记忆条目"），前端只能靠猜字段。
 * 这里把条目定成分量：回顾一只票的"当时判断 → 实际结果 → 复盘"就是这几列。
 *
 * <p>空串口径：尚未回填收益/复盘时对应字段是 **空串**（不是 null）—— 旧实现如此，
 * 前端按字符串处理，换成 null 会让 `!== undefined` 之类的判断失效。
 */
public final class MemoryViews {

    private MemoryViews() {}

    public record ListResult(int count, List<Entry> entries) {}

    /** 一条历史诊断记忆。 */
    public record Entry(String ticker, String investStyle, String market, String date,
                        String decision, int confidence,
                        /** true = 结果还没回填（到期后由复盘任务补） */
                        boolean pending,
                        String rawReturn, String alphaReturn, String holdingDays,
                        String reflection) {}

    /**
     * 单条记忆（`GET /api/memory/{code}`）。
     *
     * <p>比列表条目多两列 **当时的判断原文**：`position`（建议仓位）与 `reasoning`（推理）。
     * 复盘价值就在这里 —— 回看收益时得知道"当时凭什么这么判"。
     */
    public record Detail(String ticker, String investStyle, String market, String date,
                         String decision, int confidence, int position, String reasoning,
                         boolean pending, String rawReturn, String alphaReturn,
                         String holdingDays, String reflection) {}

    /**
     * 触发一次复盘（`POST /api/memory/{code}/reflect`）。
     *
     * <p>两种结局共用同一外壳：已复盘过的条目不再跑模型（`reflected=false`，message 说明），
     * 两种都回传**复盘后的当前条目** —— 旧实现把"结论"和"条目"分成两种形状，
     * 前端拿到哪一种都得再拼一次。
     */
    public record ReflectResult(String message, boolean reflected, Detail entry) {}

    /** 删除确认（`DELETE /api/memory/{code}`）。 */
    public record Message(String message) {}
}
