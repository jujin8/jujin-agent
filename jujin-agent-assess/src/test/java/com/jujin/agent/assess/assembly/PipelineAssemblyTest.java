package com.jujin.agent.assess.assembly;

import com.jujin.agent.assess.core.TaskProvider;
import com.jujin.agent.assess.flow.GraphSource;
import com.jujin.agent.assess.flow.TaskGraphDriver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 装配器的**形状**约束 —— 不需要容器，也不需要真节点。
 *
 * <p>这里钉的是 S3b 的验收："图只认名字，名字由提供者给"。所以测试里用的是
 * 假提供者：能不能把名字凑齐、凑不齐时报错说不说得清、两个提供者撞名会不会被吞掉。
 */
class PipelineAssemblyTest {

    private static TaskGraphDriver driver() {
        return new TaskGraphDriver(Executors.newVirtualThreadPerTaskExecutor());
    }

    /** 只给一个任务 → 图里引用的其余名字全缺 → 报错必须逐个列出（排障第一需要）。 */
    @Test
    void missingTasksAreReportedByName() {
        var partial = (TaskProvider) () -> Map.of("core:pm", (c, n) -> { });
        var asm = new PipelineAssembly(driver(), new GraphSource(), List.of(partial), List.of(), null);
        var e = assertThrows(IllegalStateException.class, asm::ensureReady);
        assertTrue(e.getMessage().contains("没有实现的任务"), e.getMessage());
        // 至少要点出几个图里真实存在的名字，否则这条报错等于没说
        assertTrue(e.getMessage().contains("core:collect"), e.getMessage());
        assertTrue(e.getMessage().contains("analyst:technical"), e.getMessage());
        assertFalse(e.getMessage().contains("core:pm,"), "已供给的名字不该出现在缺失列表里");
    }

    /** 同名任务由两个提供者给出 → 装配期就炸，不做静默覆盖。 */
    @Test
    void duplicateTaskNamesAreRejected() {
        var a = (TaskProvider) () -> Map.of("core:pm", (c, n) -> { });
        var b = (TaskProvider) () -> Map.of("core:pm", (c, n) -> { });
        var asm = new PipelineAssembly(driver(), new GraphSource(), List.of(a, b), List.of(), null);
        var e = assertThrows(IllegalStateException.class, asm::ensureReady);
        assertTrue(e.getMessage().contains("重复提供"), e.getMessage());
        assertTrue(e.getMessage().contains("core:pm"), e.getMessage());
    }

    /** 提供者"一个任务都不给"是接线错误，不能当成"它想提供零个"。 */
    @Test
    void emptyProviderIsAWiringError() {
        var asm = new PipelineAssembly(driver(), new GraphSource(),
            List.of((TaskProvider) Map::of), List.of(), null);
        var e = assertThrows(IllegalStateException.class, asm::ensureReady);
        assertTrue(e.getMessage().contains("没有提供任何任务"), e.getMessage());
    }

    /** 图是数据：它引用的任务名数量稳定（换图时这条会先变，提醒同步装配与文档）。 */
    @Test
    void graphReferencesTheExpectedTaskNames() {
        var refs = new GraphSource().referencedTasks();
        assertEquals(30, refs.size(), "图里的 @name 数量变了：" + refs);
        assertTrue(refs.contains("core:collect"));
        assertTrue(refs.contains("core:stage_catalyst"));
        assertTrue(refs.contains("analyst:hot_money"));
        assertTrue(refs.contains("risk:neutral_1"));
    }
}
