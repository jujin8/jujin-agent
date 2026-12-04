package com.jujin.agent.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Shift+Enter 的**字节识别**。
 *
 * <p>为什么值得单测：终端里 Shift+Enter 没有标准编码，各家发的序列不同；
 * 而识别错的代价很具体 —— 认宽了会把方向键当成插话（按一下就把半句话发出去），
 * 认窄了只是让用户改用 /steer。
 *
 * <p>顺带钉住旧实现的缺陷：ESC 序列的后续字节（{@code "[A"} 这类）
 * 曾被当成正文塞进输入缓冲，按一下方向键输入里就多出几个字符。
 */
class TuiSteerKeyTest {

    @Test
    void recognisesKittyAndXtermShiftEnter() {
        assertTrue(TuiMain.shiftEnterSequence("[13;2u"));
        assertTrue(TuiMain.shiftEnterSequence("[27;2;13~"));
    }

    /** 方向键 / 普通回车 / 半截序列都不能被当成插话。 */
    @Test
    void rejectsOtherSequences() {
        for (String s : new String[] {"[A", "[B", "[C", "[D", "[3~", "[13u", "[13;5u", "", "u", "~"}) {
            assertFalse(TuiMain.shiftEnterSequence(s), "不该把 " + s + " 当成 Shift+Enter");
        }
    }
}
