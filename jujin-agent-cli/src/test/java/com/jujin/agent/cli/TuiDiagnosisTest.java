package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 诊断进度：折叠树 + 结论。
 *
 * <p>第一版逐节点打行，实测出现 `40% 解禁分析` 排在 `22% 情绪分析` 之前
 * （并行分支谁先返回谁先打印）→ 30 行乱序列表，结论被淹。
 */
class TuiDiagnosisTest {

    private static TuiDiagnosis feed(String... nodes) {
        var d = new TuiDiagnosis();
        long t = 1_000;
        for (String spec : nodes) {
            String[] p = spec.split(":");
            d.onEvent(p[0], "start", p[1], Integer.parseInt(p[2]), t);
            t += Long.parseLong(p[3]);
            d.onEvent(p[0], "done", p[1], Integer.parseInt(p[2]), t);
        }
        return d;
    }

    /** 树按 progress 升序 —— 不按完成先后。 */
    @Test
    void treeIsSortedByProgressNotArrival() {
        var d = feed("b:情绪分析:22:500", "a:解禁分析:40:900");
        var tree = d.tree();
        int i22 = indexOf(tree, "情绪分析");
        int i40 = indexOf(tree, "解禁分析");
        assertTrue(i22 >= 0 && i40 >= 0, tree.toString());
        assertTrue(i22 < i40, "22% 必须排在 40% 之前: " + tree);
    }

    /** 同 10% 档合并成一行 —— 40 行压到几行，结论才看得见。 */
    @Test
    void sameBucketIsFoldedIntoOneLine() {
        var d = feed("x:多方辩论 R1:62:100", "y:空方辩论 R1:63:100", "z:观察员:69:100");
        var tree = d.tree();
        long bucketLines = tree.stream().filter(l -> l.contains("60%")).count();
        assertEquals(1, bucketLines, "同档只该一行: " + tree);
        assertTrue(tree.stream().anyMatch(l -> l.contains("多方辩论 R1") && l.contains("观察员")), tree.toString());
    }

    /** 最慢节点要报出来（这是调优真正要看的数）。 */
    @Test
    void slowestNodeIsReported() {
        var d = feed("a:数据采集:5:100", "b:研报综合:54:107900");
        var tree = d.tree();
        assertTrue(tree.stream().anyMatch(l -> l.contains("最慢") && l.contains("研报综合")), tree.toString());
    }

    /** 缓存回放时耗时全 0：不许显示"最慢 0.0s"（等于没信息）。 */
    @Test
    void cacheReplayDoesNotClaimSlowestZero() {
        var d = feed("a:数据采集:5:0", "b:最终决策:95:0");
        var tree = d.tree();
        assertTrue(tree.stream().noneMatch(l -> l.contains("最慢 0.0s")), tree.toString());
        assertTrue(tree.stream().anyMatch(l -> l.contains("缓存回放")), tree.toString());
    }

    /** 结论来自 result 事件的 extra（实测顶层没有 decision）。 */
    @Test
    void resultLineShowsDecisionConfidenceAndPosition() {
        var d = new TuiDiagnosis();
        d.onEvent("pm", "done", "最终决策", 95, 1_000);
        d.onResult("HOLD", 70, 0);
        var tree = d.tree();
        var last = tree.get(tree.size() - 1);
        assertTrue(last.contains("结论：HOLD"), last);
        assertTrue(last.contains("70%"), last);
        assertTrue(last.contains("仓位 0%"), last);
    }

    /** 校准时显示校准值、原始值和样本数；不能只显示其中一个数。 */
    @Test
    void resultLineShowsCalibratedAndRawConfidence() {
        var d = new TuiDiagnosis();
        d.onEvent("pm", "done", "最终决策", 95, 1_000);
        d.onResult("BUY", 70, 64, true, 24, 5);
        var last = d.tree().get(d.tree().size() - 1);
        assertTrue(last.contains("64% 校准"), last);
        assertTrue(last.contains("原始 70%"), last);
        assertTrue(last.contains("样本 24"), last);
        assertTrue(last.contains("建议仓位 5%"), last);
    }

    /** 未校准（HOLD/样本不足）时保留原始值，并明确标注未校准。 */
    @Test
    void resultLineShowsUncalibratedConfidence() {
        var d = new TuiDiagnosis();
        d.onEvent("pm", "done", "最终决策", 95, 1_000);
        d.onResult("HOLD", 70, 70, false, 7, 0);
        var last = d.tree().get(d.tree().size() - 1);
        assertTrue(last.contains("70%"), last);
        assertTrue(last.contains("未校准"), last);
        assertTrue(last.contains("样本 7"), last);
    }

    /** 没有节点时也要能收口（缓存/异常路径）。 */
    @Test
    void emptyDiagnosisIsHonest() {
        var tree = new TuiDiagnosis().tree();
        assertEquals(1, tree.size());
        assertTrue(tree.get(0).contains("未收到节点事件"), tree.get(0));
    }

    /** 实时行含进度条与最近节点（TTY 才用，但内容要可测）。 */
    @Test
    void liveLineShowsBarAndLatest() {
        var d = feed("a:技术面分析:10:100");
        String live = d.liveLine();
        assertNotNull(live);
        assertTrue(live.contains("10%"), live);
        assertTrue(live.contains("技术面分析"), live);
    }

    private static int indexOf(List<String> lines, String needle) {
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(needle)) return i;
        return -1;
    }
}
