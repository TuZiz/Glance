package ym.glance.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ym.glance.config.GlanceConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 零外部依赖的内置 HTTP 服务器（基于 JDK HttpServer + Java 虚拟线程），
 * 托管静态前端资源并将 /api/* 转发至 ApiRouter。
 */
public final class WebServerManager {
    private static final Map<String, String> STATIC_ASSETS = Map.of(
            "/", "web/index.html",
            "/index.html", "web/index.html",
            "/style.css", "web/style.css",
            "/charts.js", "web/charts.js",
            "/app.js", "web/app.js"
    );

    private final ApiRouter apiRouter;
    private final Logger logger;
    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean running;

    public WebServerManager(ApiRouter apiRouter, Logger logger) {
        this.apiRouter = apiRouter;
        this.logger = logger;
    }

    public synchronized void start(GlanceConfig.WebSettings settings) throws IOException {
        stop();
        if (!settings.enabled()) {
            return;
        }
        HttpServer http = HttpServer.create(new InetSocketAddress(settings.bindHost(), settings.port()), 64);
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        http.setExecutor(exec);
        http.createContext("/api/", apiRouter::handle);
        http.createContext("/", this::handleStatic);
        http.start();

        this.server = http;
        this.executor = exec;
        this.running = true;
        logger.info("Glance Web 面板已启动：http://" + settings.bindHost() + ":" + settings.port()
                + "（外部地址：" + settings.resolvedPublicUrl() + "）");
    }

    public synchronized void stop() {
        running = false;
        if (server != null) {
            try {
                server.stop(1);
            } catch (Throwable ex) {
                logger.log(Level.WARNING, "停止 Glance Web 服务时出现异常", ex);
            }
            server = null;
        }
        if (executor != null) {
            executor.shutdown();
            executor = null;
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void handleStatic(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod()) && !"HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String resourcePath = STATIC_ASSETS.get(path);
        if (resourcePath == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        byte[] content;
        try (InputStream in = WebServerManager.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            content = in.readAllBytes();
        }
        exchange.getResponseHeaders().set("Content-Type", contentTypeFor(resourcePath));
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");

        if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, content.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(content);
        }
    }

    private static String contentTypeFor(String path) {
        if (path.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (path.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        if (path.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        return "application/octet-stream";
    }
}
