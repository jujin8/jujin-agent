package com.jujin.bff.auth;

import com.jujin.bff.json.BffJson;
import com.jujin.bff.security.BffJwt;
import com.jujin.bff.model.BffUser;
import com.jujin.bff.port.BffUserStorePort;
import com.jujin.bff.port.BffRefreshTokenStorePort;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 登录、refresh token 轮换与登出；访问 token 沿用外部用户 JWT 的签名配置。 */
public final class BffAuthService {

    public record Tokens(String accessToken, String tokenType, long expiresIn,
                  String refreshToken, String userId, String accountId) {
        public String toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("accessToken", accessToken);
            m.put("tokenType", tokenType);
            m.put("expiresIn", expiresIn);
            m.put("refreshToken", refreshToken);
            m.put("userId", userId);
            m.put("accountId", accountId);
            return BffJson.object(m);
        }
    }

    public record Profile(String userId, String accountId, String username) {
        public String toJson() {
            return BffJson.object(Map.of("userId", userId, "accountId", accountId,
                "username", username));
        }
    }

    public static final class AuthException extends RuntimeException {
        public final int status;
        public final String code;

        public AuthException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private final BffUserStorePort users;
    private final BffRefreshTokenStorePort refreshTokens;
    private final String secret;
    private final String issuer;
    private final String audience;
    private final long accessTtlSeconds;

    public BffAuthService(BffUserStorePort users, BffRefreshTokenStorePort refreshTokens,
                   String secret, String issuer, String audience, long accessTtlSeconds) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.secret = secret;
        this.issuer = issuer;
        this.audience = audience;
        this.accessTtlSeconds = Math.max(60, accessTtlSeconds);
    }

    public Tokens login(String username, String password) throws IOException {
        var user = users.authenticate(username, password);
        if (user == null) {
            throw new AuthException(401, "INVALID_CREDENTIALS", "用户名或密码错误");
        }
        return issue(user, refreshTokens.issue(user.userId(), user.accountId()));
    }

    public Tokens refresh(String rawRefreshToken) throws IOException {
        var rotated = refreshTokens.rotate(rawRefreshToken);
        if (rotated == null) {
            throw new AuthException(401, "INVALID_REFRESH_TOKEN", "refresh token 无效或已过期");
        }
        var user = new BffUser(rotated.session().userId(),
            rotated.session().accountId(), "", "");
        return issue(user, rotated.newToken());
    }

    public boolean logout(String rawRefreshToken) throws IOException {
        return refreshTokens.revoke(rawRefreshToken);
    }

    public Profile me(BffJwt.Claims claims) {
        var user = users.findByUserId(claims.userId());
        if (user == null || !user.accountId().equals(claims.accountId())) {
            throw new AuthException(401, "INVALID_TOKEN", "用户不存在或账户已变化");
        }
        return new Profile(user.userId(), user.accountId(), user.username());
    }

    public long accessTtlSeconds() { return accessTtlSeconds; }

    private Tokens issue(BffUser user, String refreshToken) {
        String access = BffJwt.mint(secret, issuer, audience, user.userId(),
            user.accountId(), "login", Instant.now(), accessTtlSeconds);
        return new Tokens(access, "Bearer", accessTtlSeconds, refreshToken,
            user.userId(), user.accountId());
    }
}
