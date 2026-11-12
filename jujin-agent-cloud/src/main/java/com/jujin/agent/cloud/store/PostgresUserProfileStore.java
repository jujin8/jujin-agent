package com.jujin.agent.cloud.store;

import com.jujin.agent.abilities.support.profile.InvestorProfile;
import com.jujin.agent.abilities.support.profile.UserProfilePort;
import com.jujin.agent.abilities.support.profile.UserProfileStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;

import java.util.Optional;

/** 用户画像的 Postgres 实现；解析规则复用 UserProfileStore，避免两份字段映射。 */
public final class PostgresUserProfileStore implements UserProfilePort {

    private final Database db;

    public PostgresUserProfileStore(CloudDatabase database) {
        this.db = database.db();
    }

    @Override
    public void save(InvestorProfile profile) {
        if (profile == null || !profile.isValid()) return;
        String json = JsonUtils.stringify(profile);
        db.transaction(() -> {
            int rows = db.execute("UPDATE cloud_user_profile SET payload = ?, updated_at = ? "
                    + "WHERE user_id = ?", json, System.currentTimeMillis(), profile.userId()).rows();
            if (rows == 0) {
                db.execute("INSERT INTO cloud_user_profile(user_id, payload, updated_at) VALUES (?, ?, ?)",
                    profile.userId(), json, System.currentTimeMillis());
            }
        });
    }

    @Override
    public Optional<InvestorProfile> load(String userId) {
        var json = db.query("SELECT payload FROM cloud_user_profile WHERE user_id = ?", userId)
            .one(Row.class).map(r -> r.string("payload")).orElse(null);
        if (json == null) return Optional.empty();
        try {
            return Optional.of(UserProfileStore.parseProfile(JsonUtils.parse(json)));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    @Override
    public boolean delete(String userId) {
        return db.execute("DELETE FROM cloud_user_profile WHERE user_id = ?", userId).rows() > 0;
    }

    @Override
    public boolean exists(String userId) {
        return db.query("SELECT 1 AS n FROM cloud_user_profile WHERE user_id = ?", userId)
            .one(Row.class).isPresent();
    }
}
