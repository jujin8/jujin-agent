package com.jujin.agent.abilities.support.profile;

import java.util.Optional;

/** 画像存储端口 —— 本地 JSON / cloud Postgres 都实现同一读取语义。 */
public interface UserProfilePort {

    void save(InvestorProfile profile);

    Optional<InvestorProfile> load(String userId);

    boolean delete(String userId);

    boolean exists(String userId);
}
