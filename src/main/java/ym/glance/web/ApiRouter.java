package ym.glance.web;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import ym.glance.config.GlanceConfig;
import ym.glance.model.AnalyticsModels;
import ym.glance.model.PlayerModels;
import ym.glance.platform.PlatformScheduler;
import ym.glance.service.AnalyticsService;
import ym.glance.service.AuthService;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Glance Web JSON REST API 路由处理器（运行于独立虚拟线程，不触碰 Bukkit/Folia 线程）。
 */
public final class ApiRouter {
    private static final Gson GSON = new Gson();
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final long QUERY_TIMEOUT_SEC = 10L;

    private final String pluginVersion;
    private final AnalyticsService analytics;
    private final AuthService authService;
    private final PlatformScheduler scheduler;
    private volatile GlanceConfig config;

    public ApiRouter(String pluginVersion, AnalyticsService analytics, AuthService authService,
                     PlatformScheduler scheduler, GlanceConfig config) {
        this.pluginVersion = pluginVersion;
        this.analytics = analytics;
        this.authService = authService;
        this.scheduler = scheduler;
        this.config = config;
    }

    public void updateConfig(GlanceConfig config) {
        this.config = config;
    }

    public void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod().toUpperCase();
            String path = exchange.getRequestURI().getPath();
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            String sessionToken = readCookie(exchange, AuthService.SESSION_COOKIE_NAME);
            boolean authEnabled = config.web().authEnabled();
            boolean authenticated = !authEnabled || authService.isValidSession(sessionToken);

            if ("GET".equals(method) && "/api/meta".equals(path)) {
                sendJson(exchange, 200, Map.of(
                        "version", pluginVersion,
                        "serverName", config.server().name(),
                        "platform", scheduler.platformLabel(),
                        "folia", scheduler.isFolia(),
                        "authEnabled", authEnabled,
                        "publicRead", config.web().publicRead(),
                        "authenticated", authenticated,
                        "timezone", config.server().timezone().getId()
                ));
                return;
            }
            if ("POST".equals(method) && "/api/auth/login".equals(path)) {
                handleLogin(exchange);
                return;
            }
            if ("POST".equals(method) && "/api/auth/logout".equals(path)) {
                authService.revokeSession(sessionToken);
                exchange.getResponseHeaders().add("Set-Cookie", buildCookieHeader("", 0, exchange));
                sendJson(exchange, 200, Map.of("ok", true));
                return;
            }
            if ("GET".equals(method) && "/api/auth/magic".equals(path)) {
                handleMagicLogin(exchange, query.get("token"));
                return;
            }

            // 开启鉴权且非公开读模式下，其他 API 均需管理员登录
            if (authEnabled && !config.web().publicRead() && !authenticated) {
                sendJson(exchange, 401, Map.of("error", "unauthorized", "message", "请先登录后查看面板数据"));
                return;
            }

            if ("GET".equals(method) && "/api/overview".equals(path)) {
                String range = query.getOrDefault("range", "24h");
                AnalyticsModels.OverviewResponse data = analytics.getOverview(range).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                sendJson(exchange, 200, data);
                return;
            }
            if ("GET".equals(method) && "/api/players".equals(path)) {
                String q = query.getOrDefault("q", "");
                String filter = query.getOrDefault("filter", "all");
                int page = parseInt(query.get("page"), 1);
                int size = parseInt(query.get("size"), 20);
                String sort = query.getOrDefault("sort", "last_seen");
                String order = query.getOrDefault("order", "desc");
                PlayerModels.PlayerPage data = analytics.queryPlayers(q, filter, page, size, sort, order).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                sendJson(exchange, 200, data);
                return;
            }
            if ("GET".equals(method) && path.startsWith("/api/players/")) {
                String rawUuid = path.substring("/api/players/".length());
                UUID uuid;
                try {
                    uuid = UUID.fromString(rawUuid);
                } catch (IllegalArgumentException ex) {
                    sendJson(exchange, 400, Map.of("error", "invalid_uuid", "message", "玩家 UUID 格式无效"));
                    return;
                }
                PlayerModels.PlayerDetail detail = analytics.getPlayerDetailByUuid(uuid, authenticated).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                if (detail == null) {
                    sendJson(exchange, 404, Map.of("error", "not_found", "message", "未找到该玩家"));
                    return;
                }
                sendJson(exchange, 200, detail);
                return;
            }
            if ("GET".equals(method) && "/api/retention".equals(path)) {
                int days = parseInt(query.get("days"), 14);
                AnalyticsModels.RetentionReport report = analytics.getRetentionReport(days).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                sendJson(exchange, 200, report);
                return;
            }
            if ("GET".equals(method) && "/api/events".equals(path)) {
                int days = parseInt(query.get("days"), 30);
                List<AnalyticsModels.EventMarker> list = analytics.listEvents(days).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                sendJson(exchange, 200, Map.of("items", list));
                return;
            }
            if ("POST".equals(method) && "/api/events".equals(path)) {
                if (!authenticated) {
                    sendJson(exchange, 401, Map.of("error", "admin_required", "message", "添加事件标注需要管理员权限"));
                    return;
                }
                handleCreateEvent(exchange);
                return;
            }
            if ("DELETE".equals(method) && path.startsWith("/api/events/")) {
                if (!authenticated) {
                    sendJson(exchange, 401, Map.of("error", "admin_required", "message", "删除事件标注需要管理员权限"));
                    return;
                }
                long id = parseLong(path.substring("/api/events/".length()), -1L);
                if (id <= 0) {
                    sendJson(exchange, 400, Map.of("error", "invalid_id", "message", "无效事件 ID"));
                    return;
                }
                boolean deleted = analytics.deleteEventMarker(id).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                sendJson(exchange, deleted ? 200 : 404, Map.of("deleted", deleted));
                return;
            }
            if ("GET".equals(method) && "/api/alerts".equals(path)) {
                int limit = parseInt(query.get("limit"), 30);
                List<AnalyticsModels.AlertRecord> alerts = analytics.listAlerts(limit).get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
                sendJson(exchange, 200, Map.of("items", alerts));
                return;
            }

            sendJson(exchange, 404, Map.of("error", "not_found", "message", "接口不存在"));
        } catch (Exception ex) {
            sendJson(exchange, 500, Map.of("error", "internal_error", "message", "服务处理请求失败"));
        }
    }

    private void handleLogin(HttpExchange exchange) throws IOException {
        String body = readBodyUtf8(exchange);
        String password = "";
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            if (obj.has("password") && !obj.get("password").isJsonNull()) {
                password = obj.get("password").getAsString();
            }
        } catch (Exception ex) {
            sendJson(exchange, 400, Map.of("error", "bad_json", "message", "请求格式错误"));
            return;
        }
        if (!authService.verifyPassword(password)) {
            sendJson(exchange, 401, Map.of("error", "invalid_credentials", "message", "管理员密码不正确"));
            return;
        }
        String session = authService.createSession();
        exchange.getResponseHeaders().add("Set-Cookie", buildCookieHeader(session, authService.sessionMaxAgeSeconds(), exchange));
        sendJson(exchange, 200, Map.of("ok", true));
    }

    private void handleMagicLogin(HttpExchange exchange, String token) throws IOException {
        String session = authService.consumeMagicToken(token);
        if (session == null) {
            byte[] html = "<!doctype html><meta charset='utf-8'><title>链接已失效</title><body style='background:#0b1120;color:#e2e8f0;font-family:sans-serif;display:grid;place-items:center;height:100vh;margin:0'><div><h2>免密登录链接已失效或已被使用</h2><p>请在游戏内重新执行 <code>/glance web</code> 获取新链接。</p><p><a href='/' style='color:#38bdf8'>返回 Glance 面板</a></p></div></body>"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(401, html.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(html);
            }
            return;
        }
        exchange.getResponseHeaders().add("Set-Cookie", buildCookieHeader(session, authService.sessionMaxAgeSeconds(), exchange));
        exchange.getResponseHeaders().set("Location", "/");
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private void handleCreateEvent(HttpExchange exchange) throws Exception {
        String body = readBodyUtf8(exchange);
        JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
        String title = obj.has("title") ? obj.get("title").getAsString().trim() : "";
        String category = obj.has("category") ? obj.get("category").getAsString().trim() : "活动";
        String note = obj.has("note") ? obj.get("note").getAsString().trim() : "";
        if (title.isBlank() || title.length() > 64) {
            sendJson(exchange, 400, Map.of("error", "invalid_title", "message", "事件标题长度需在 1~64 字之间"));
            return;
        }
        AnalyticsModels.EventMarker marker = analytics.createEventMarker(title, category, note, "Web管理员")
                .get(QUERY_TIMEOUT_SEC, TimeUnit.SECONDS);
        sendJson(exchange, 201, marker);
    }

    private String buildCookieHeader(String token, int maxAgeSec, HttpExchange exchange) {
        StringBuilder sb = new StringBuilder();
        sb.append(AuthService.SESSION_COOKIE_NAME).append('=').append(token)
                .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=").append(maxAgeSec);
        if (config.web().trustProxyHeaders()) {
            String proto = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
            if ("https".equalsIgnoreCase(proto)) {
                sb.append("; Secure");
            }
        }
        return sb.toString();
    }

    private static void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String readBodyUtf8(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > MAX_BODY_BYTES) {
                    throw new IOException("Request body too large");
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static String readCookie(HttpExchange exchange, String name) {
        List<String> headers = exchange.getRequestHeaders().get("Cookie");
        if (headers == null) {
            return null;
        }
        for (String header : headers) {
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                int eq = trimmed.indexOf('=');
                if (eq > 0 && trimmed.substring(0, eq).trim().equals(name)) {
                    return trimmed.substring(eq + 1).trim();
                }
            }
        }
        return null;
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
