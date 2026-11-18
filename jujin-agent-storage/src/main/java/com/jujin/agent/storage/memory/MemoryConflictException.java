package com.jujin.agent.storage.memory;

/** 记忆快照版本冲突：调用方应重载后重放本次 mutation。 */
public final class MemoryConflictException extends RuntimeException {
    public MemoryConflictException(String message) {
        super(message);
    }
}
