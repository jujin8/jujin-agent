package com.jujin.agent.scheduler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **"无变化则静默"** 的判定语义。
 *
 * <p>为什么值得单独测：静默判定错了有两种坏法 ——
 * <ul>
 *   <li>太敏感（把"格式变了"当新结果）→ 每天都推送，用户很快关掉</li>
 *   <li>太迟钝（把"结论变了"当没变）→ 用户以为没事，其实早该动手</li>
 * </ul>
 * 所以指纹只忽略**空白差异**，任何内容变化都必须反映出来。
 */
class ScheduleSilenceTest {

    @Test
    void whitespaceIsNotAChange() {
        assertEquals(ScheduleRunner.hashOf("涨 3%\n结论：持有"),
            ScheduleRunner.hashOf("涨 3%  结论：持有"), "空白/换行差异不算变化");
    }

    @Test
    void contentChangeIsAChange() {
        assertNotEquals(ScheduleRunner.hashOf("涨 3%"), ScheduleRunner.hashOf("涨 2%"));
        assertNotEquals(ScheduleRunner.hashOf("结论：持有"), ScheduleRunner.hashOf("结论：减仓"));
    }

    @Test
    void nullAndEmptyBehave() {
        assertEquals("", ScheduleRunner.hashOf(null));
        assertNotEquals(ScheduleRunner.hashOf(""), ScheduleRunner.hashOf("x"));
    }
}
