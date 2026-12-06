package com.jujin.agent.storage;

import com.jujin.agent.config.EnvCascade;


import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 级联顺序 + **它自报的来源**。
 *
 * <p>来源那一半是为了日志：配置优先级的坑只有一种形态，"我改的这一层没生效"。
 * 报了来源才查得出来；而报了错的来源比不报更糟 —— 所以层名必须由 {@code resolve}
 * 同一个方法给出，不能另写一套顺序。
 */
class EnvCascadeTest {

    private static final String KEY = "JX_TEST_TOKEN";

    @AfterEach
    void cleanup() {
        System.clearProperty(KEY);
    }

    @Test
    void syspropOutranksEnv() {
        System.setProperty(KEY, "from-sysprop");
        var hit = EnvCascade.hit(KEY);
        assertNotNull(hit);
        assertEquals("from-sysprop", hit.value());
        assertEquals(EnvCascade.Layer.SYSPROP, hit.layer(), "-D 是最高优先级的运营开关");
        assertEquals("-D 系统属性", hit.layer().label());
    }

    /** 没有 sysprop 时看裸环境变量（测试进程里只能验证"取不到就是 null"这一半）。 */
    @Test
    void missingKeyIsNull() {
        assertNull(EnvCascade.hit(KEY));
        assertNull(EnvCascade.resolve(KEY));
        assertEquals("def", EnvCascade.resolve(KEY, "def"));
    }

    /** 空串不算命中 —— 否则设了个空变量会把整条链挡住。 */
    @Test
    void blankValueIsNotAHit() {
        System.setProperty(KEY, "   ");
        assertNull(EnvCascade.hit(KEY));
    }

    /** resolve 与 hit 必须给出同一个答案（层名来自同一份顺序）。 */
    @Test
    void resolveAgreesWithHit() {
        System.setProperty(KEY, "v");
        assertEquals(EnvCascade.hit(KEY).value(), EnvCascade.resolve(KEY));
    }
}
