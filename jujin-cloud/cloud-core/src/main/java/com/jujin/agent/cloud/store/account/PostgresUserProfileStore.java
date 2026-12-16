package com.jujin.agent.cloud.store.account;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.account.profile.InvestorProfile;
import com.jujin.agent.account.profile.UserProfilePort;
import com.jujin.agent.account.profile.UserProfileCodec;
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
        save(profile, -1);
    }

    @Override
    public long save(InvestorProfile profile, long expectedVersion) {
        if (profile == null || !profile.isValid()) return expectedVersion;
        String json = JsonUtils.toJson(profile);
        if (expectedVersion < 0) {
            var version = db.query("UPDATE cloud_user_profile SET payload = ?, updated_at = ?, "
                    + "version = version + 1 WHERE user_id = ? RETURNING version",
                json, System.currentTimeMillis(), profile.userId()).one(Long.class);
            if (version.isPresent()) return version.get();
            try {
                db.execute("INSERT INTO cloud_user_profile(user_id, payload, updated_at, version) "
                        + "VALUES (?, ?, ?, 1)",
                    profile.userId(), json, System.currentTimeMillis());
                return 1;
            } catch (RuntimeException conflict) {
                throw new ConflictException("画像首次写入冲突: " + profile.userId());
            }
        }
        int rows = db.execute("UPDATE cloud_user_profile SET payload = ?, updated_at = ?, "
                + "version = version + 1 WHERE user_id = ? AND version = ?",
            json, System.currentTimeMillis(), profile.userId(), expectedVersion).rows();
        if (rows > 0) return expectedVersion + 1;
        if (expectedVersion == 0) {
            try {
                db.execute("INSERT INTO cloud_user_profile(user_id, payload, updated_at, version) "
                        + "VALUES (?, ?, ?, 1)",
                    profile.userId(), json, System.currentTimeMillis());
                return 1;
            } catch (RuntimeException conflict) {
                throw new ConflictException("画像首次写入冲突: " + profile.userId());
            }
        }
        throw new ConflictException("画像版本冲突: " + profile.userId());
    }

    @Override
    public Optional<InvestorProfile> load(String userId) {
        return loadVersioned(userId).profile();
    }

    @Override
    public Versioned loadVersioned(String userId) {
        var row = db.query("SELECT payload, version FROM cloud_user_profile WHERE user_id = ?", userId)
            .one(Row.class).orElse(null);
        if (row == null) return new Versioned(Optional.empty(), 0);
        try {
            var profile = Optional.of(UserProfileCodec.parseProfile(JsonUtils.parse(row.asString("payload"))));
            return new Versioned(profile, row.asLong("version") == null ? 0 : row.asLong("version"));
        } catch (RuntimeException e) {
            return new Versioned(Optional.empty(), row.asLong("version") == null ? 0 : row.asLong("version"));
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
