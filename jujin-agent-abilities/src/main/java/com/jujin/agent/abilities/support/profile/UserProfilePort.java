package com.jujin.agent.abilities.support.profile;

import java.util.Optional;

/** 画像存储端口 —— 本地 JSON / cloud Postgres 都实现同一读取语义。 */
public interface UserProfilePort {

    record Versioned(Optional<InvestorProfile> profile, long version) {
    }

    final class ConflictException extends RuntimeException {
        public ConflictException(String message) { super(message); }
    }

    void save(InvestorProfile profile);

    Optional<InvestorProfile> load(String userId);

    boolean delete(String userId);

    boolean exists(String userId);

    /** 带版本读取；local 文件实现版本恒为 0。 */
    default Versioned loadVersioned(String userId) {
        return new Versioned(load(userId), 0);
    }

    /** 乐观锁写入；local 默认忽略 expectedVersion。 */
    default long save(InvestorProfile profile, long expectedVersion) {
        save(profile);
        return expectedVersion + 1;
    }
}
