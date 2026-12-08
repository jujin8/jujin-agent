package com.jujin.agent.http.dto;

import java.util.List;

/**
 * 心法库端点的响应 DTO —— 「反省 → 心法」这条链的对外形状。
 *
 * <p>为什么条目要定成分量：心法不是"一段话"，它是带**证据量**的假设 ——
 * 多少样本、命中多少、平均收益多少，以及时间外检验的后段样本。这些数字决定
 * 前端要不要展示"证据不足"的灰标，也决定人要不要按下 activate。
 *
 * <p>可空口径：`avgRet`/`holdoutSamples`/`holdoutHitRate` 为 null 表示**没有这个数**
 * （样本均值算不出来 / 还没做时间外检验），不是 0。旧实现把"没做检验"写成
 * 0 与 -1 两个哨兵值，前端必须知道 -1 的含义才能正确显示 —— 那是个契约外的约定。
 */
public final class PlaybookViews {

    private PlaybookViews() {}

    public record ListResult(String account, List<Entry> entries, List<String> notes) {}

    /** 一条心法（candidate → verified → active → retired）。 */
    public record Entry(String id, String role, String slice, String stance, String status,
                        int version, String finding, String rule,
                        int samples, int hits, Double avgRet,
                        Integer holdoutSamples, Double holdoutHitRate, String verifyNote) {}

    /** 从判责生成候选：扫了多少、建了几条、跳过几条（已有同假设不重复建）。 */
    public record Generated(String account, int scanned, int created, int skipped) {}

    /**
     * 时间外检验结论。
     *
     * <p>`pass=false` 时 `holdoutSamples`/`holdoutHitRate` 为 null —— 样本都不够，
     * 没有命中率可言；`note` 说明卡在哪一步。
     */
    public record Verified(String id, boolean pass, String note,
                           Integer holdoutSamples, Double holdoutHitRate) {}

    /** 生效：只有 verified 能生效，否则 `activated=false` + note 说明。 */
    public record Activated(String id, boolean activated, String note) {}

    /** 撤回：已撤回或状态不允许时 `retired=false`。 */
    public record Retired(String id, boolean retired) {}
}
