package com.jujin.agent.web.dto;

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
}
