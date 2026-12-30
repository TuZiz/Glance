package ym.glance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ym.glance.config.ConfigLoader;
import ym.glance.config.GlanceConfig;
import ym.glance.platform.PerformanceSampler;
import ym.glance.platform.PlaceholderBridge;
import ym.glance.platform.PlatformScheduler;
import ym.glance.service.AnalyticsService;
import ym.glance.service.AuthService;
import ym.glance.service.MetricsService;
import ym.glance.service.SessionTracker;
import ym.glance.storage.DatabaseManager;
import ym.glance.storage.MetricsRepository;
import ym.glance.storage.PlayerRepository;
import ym.glance.storage.RetentionRepository;
import ym.glance.web.ApiRouter;
import ym.glance.web.WebServerManager;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class AuthAndWebServerTest {

    @Test
    void webServerHandlesStaticAssetsAuthAndMagicLinks(@TempDir Path tempDir) throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        GlanceConfig base = new ConfigLoader(tempDir).load().config();
        GlanceConfig config = new GlanceConfig(
                base.schemaVersion(),
                base.server(),
                base.storage(),
                new GlanceConfig.WebSettings(true, "127.0.0.1", port, "http://127.0.0.1:" + port, true, true, false, "secret123", 24, 120),
                base.sampling(),
                base.retention(),
                base.customMetrics()
        );

        Logger log = Logger.getLogger("GlanceWebTest");
        DatabaseManager db = new DatabaseManager(tempDir, config.storage(), log);
        db.initialize();

        PlayerRepository playerRepo = new PlayerRepository(db);
        MetricsRepository metricsRepo = new MetricsRepository(db);
        RetentionRepository retentionRepo = new RetentionRepository(db);
        PlatformScheduler scheduler = new PlatformScheduler(null);
        PerformanceSampler sampler = new PerformanceSampler(scheduler, java.util.logging.Logger.getAnonymousLogger());
        SessionTracker sessionTracker = new SessionTracker(db, playerRepo, scheduler, new PlaceholderBridge(), config, "salt", log);
        MetricsService metricsService = new MetricsService(db, metricsRepo, playerRepo, sampler, sessionTracker, config, log);
        AnalyticsService analyticsService = new AnalyticsService(db, playerRepo, metricsRepo, retentionRepo, sessionTracker, metricsService, scheduler, config);
        AuthService authService = new AuthService(config.web(), "secret123");
        ApiRouter router = new ApiRouter("1.0.0-test", analyticsService, authService, scheduler, config);
        WebServerManager web = new WebServerManager(router, log);

        try {
            web.start(config.web());
            HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            String baseUrl = "http://127.0.0.1:" + port;

            // 1) 静态前端资源
            HttpResponse<String> idx = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, idx.statusCode());
            assertTrue(idx.body().contains("Glance"));

            // 2) 非公开模式下未登录访问 /api/overview 返回 401
            HttpResponse<String> unauth = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/overview")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());

            // 3) 一次性免密链接登录并签发 HttpOnly Cookie
            String magic = authService.createMagicToken();
            HttpResponse<String> magicRes = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/magic?token=" + magic)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(302, magicRes.statusCode());
            List<String> cookies = magicRes.headers().allValues("Set-Cookie");
            assertFalse(cookies.isEmpty());
            String cookiePair = cookies.getFirst().split(";")[0];
            assertTrue(cookies.getFirst().contains("HttpOnly"));

            // 同一免密令牌二次使用应失败
            HttpResponse<String> magicReplay = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/magic?token=" + magic)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, magicReplay.statusCode());

            // 4) 携带会话 Cookie 创建事件标注成功
            HttpResponse<String> createEv = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/events"))
                            .header("Cookie", cookiePair)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"开服庆典\",\"category\":\"活动\",\"note\":\"全服双倍\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(201, createEv.statusCode());
            assertTrue(createEv.body().contains("开服庆典"));
        } finally {
            web.stop();
            db.shutdownWithFinalFlush(null);
        }
    }
}
