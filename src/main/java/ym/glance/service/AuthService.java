package ym.glance.service;

import ym.glance.config.GlanceConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 极简现代认证服务：支持管理员密码登录、HttpOnly 会话 Cookie 与一次性免密登录链接。
 */
public final class AuthService {
    public static final String SESSION_COOKIE_NAME = "glance_session";
    private static final SecureRandom RANDOM = new SecureRandom();

    private volatile String adminPassword;
    private volatile int sessionHours;
    private volatile int magicLinkTtlSeconds;

    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> magicTokens = new ConcurrentHashMap<>();

    public AuthService(GlanceConfig.WebSettings web, String effectiveAdminPassword) {
        update(web, effectiveAdminPassword);
    }

    public void update(GlanceConfig.WebSettings web, String effectiveAdminPassword) {
        this.adminPassword = effectiveAdminPassword == null ? "" : effectiveAdminPassword;
        this.sessionHours = web.sessionHours();
        this.magicLinkTtlSeconds = web.magicLinkTtlSeconds();
    }

    public boolean verifyPassword(String candidate) {
        if (candidate == null || adminPassword.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                candidate.getBytes(StandardCharsets.UTF_8),
                adminPassword.getBytes(StandardCharsets.UTF_8)
        );
    }

    public String createSession() {
        pruneExpired();
        String token = randomToken(32);
        long expiresAt = System.currentTimeMillis() + sessionHours * 3_600_000L;
        sessions.put(token, expiresAt);
        return token;
    }

    public boolean isValidSession(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        Long expiresAt = sessions.get(token);
        if (expiresAt == null) {
            return false;
        }
        if (System.currentTimeMillis() > expiresAt) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    public void revokeSession(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    public String createMagicToken() {
        pruneExpired();
        String token = randomToken(24);
        long expiresAt = System.currentTimeMillis() + magicLinkTtlSeconds * 1000L;
        magicTokens.put(token, expiresAt);
        return token;
    }

    /**
     * 消费一次性免密令牌，成功时直接签发新的管理员会话 Cookie 令牌。
     */
    public String consumeMagicToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Long expiresAt = magicTokens.remove(token);
        if (expiresAt == null || System.currentTimeMillis() > expiresAt) {
            return null;
        }
        return createSession();
    }

    public int sessionMaxAgeSeconds() {
        return sessionHours * 3600;
    }

    private void pruneExpired() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> now > e.getValue());
        magicTokens.entrySet().removeIf(e -> now > e.getValue());
    }

    private static String randomToken(int byteLen) {
        byte[] bytes = new byte[byteLen];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
