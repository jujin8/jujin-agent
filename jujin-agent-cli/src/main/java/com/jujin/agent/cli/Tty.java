package com.jujin.agent.cli;

/**
 * 终端能力判定。
 *
 * <p>用来决定能不能用 `\r` 原地刷新：管道/CI/日志里刷新只会留下垃圾行。
 * 判据取 `System.console()` —— 它非 null 才说明 stdin/stdout 都接了终端。
 */
public final class Tty {

    private Tty() {}

    public static boolean isInteractive() {
        return System.console() != null;
    }
}
