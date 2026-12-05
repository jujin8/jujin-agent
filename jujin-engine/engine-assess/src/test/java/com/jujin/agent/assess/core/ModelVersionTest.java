package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型版本快照：**供应商给的自我标识**进缓存键。
 *
 * <p>边界必须记住（写进断言里）：指纹只有调用之后才知道，所以这里测的是"观测之后 token 怎么变"，
 * 不是"还没调用就能发现变化"。前者能测，后者只是想象。
 */
class ModelVersionTest {

    @Test
    void unknownUntilObserved() {
        ModelVersion.resetForTest();
        // 唯一模型名：快照文件在测试 home 里会跨用例留存，固定的名字会读到上一次的记录
        assertEquals("unknown",
            ModelVersion.tokenFor("m-unseen-" + System.nanoTime(), "https://gw.example/v1"));
    }

    @Test
    void fingerprintWinsOverEchoedModel() {
        String p = "https://gw.example/v1";
        ModelVersion.resetForTest();
        ModelVersion.observe("m-x", p, "m-x-2026-11", "fp_abc123");
        assertEquals("fp:fp_abc123", ModelVersion.tokenFor("m-x", p));
    }

    /** 供应商不给指纹时退回回显模型；再没有就 unknown。 */
    @Test
    void fallsBackToEchoedModelThenUnknown() {
        String p = "https://gw2.example/v1";
        ModelVersion.resetForTest();
        ModelVersion.observe("m-y", p, "m-y-echo", null);
        assertEquals("m:m-y-echo", ModelVersion.tokenFor("m-y", p));

        ModelVersion.resetForTest();
        ModelVersion.observe("m-z", p, null, null);
        assertEquals("unknown", ModelVersion.tokenFor("m-z", p));
    }

    /** 指纹变了，token 就变 —— 缓存键随之改变，旧条目自然失联。 */
    @Test
    void changedFingerprintChangesTheToken() {
        String p = "https://gw3.example/v1";
        ModelVersion.resetForTest();
        ModelVersion.observe("m-w", p, null, "fp_old");
        String before = ModelVersion.tokenFor("m-w", p);
        ModelVersion.observe("m-w", p, null, "fp_new");
        assertNotEquals(before, ModelVersion.tokenFor("m-w", p));
    }
}
