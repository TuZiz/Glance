package ym.glance.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * 负责 config.yml 加载、严格校验、schema-version 检查以及安全盐值持久化。
 */
public final class ConfigLoader {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path dataFolder;
    private final JavaPlugin plugin;

    public ConfigLoader(JavaPlugin plugin) {
        this.plugin = plugin;
        this.dataFolder = plugin.getDataFolder().toPath();
    }

    public ConfigLoader(Path dataFolder) {
        this.plugin = null;
        this.dataFolder = dataFolder;
    }

    public record LoadResult(GlanceConfig config, String effectiveAdminPassword, boolean passwordGenerated, String ipSalt) {
    }

    public LoadResult load() throws ConfigValidationException {
        try {
            Files.createDirectories(dataFolder);
            Path configPath = dataFolder.resolve("config.yml");
            if (!Files.exists(configPath)) {
                saveDefaultConfig(configPath);
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(configPath.toFile());
            GlanceConfig config = parseAndValidate(configPath.getFileName().toString(), yaml);
            String salt = loadOrCreateSecret("ip.salt", 24);

            String effectivePassword = config.web().adminPassword();
            boolean generated = false;
            if (config.web().enabled() && config.web().authEnabled() && effectivePassword.isBlank()) {
                effectivePassword = loadOrCreateSecret("admin.token", 18);
                generated = true;
            }
            return new LoadResult(config, effectivePassword, generated, salt);
        } catch (ConfigValidationException ex) {
            throw ex;
        } catch (IOException | InvalidConfigurationException ex) {
            throw new ConfigValidationException("config.yml", "<root>", ex.getMessage(), ex);
        }
    }

    private void saveDefaultConfig(Path target) throws IOException {
        if (plugin != null) {
            plugin.saveResource("config.yml", false);
            return;
        }
        try (InputStream in = ConfigLoader.class.getResourceAsStream("/config.yml")) {
            if (in == null) {
                throw new IOException("Classpath resource config.yml not found");
            }
            Files.copy(in, target);
        }
    }

    private String loadOrCreateSecret(String fileName, int byteLength) throws IOException {
        Path secretDir = dataFolder.resolve(".secrets");
        Files.createDirectories(secretDir);
        Path file = secretDir.resolve(fileName);
        if (Files.exists(file)) {
            String existing = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (!existing.isBlank()) {
                return existing;
            }
        }
        byte[] bytes = new byte[byteLength];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Files.writeString(file, token, StandardCharsets.UTF_8);
        return token;
    }

    public static GlanceConfig parseAndValidate(String fileName, YamlConfiguration yaml) throws ConfigValidationException {
        int schemaVersion = yaml.getInt("schema-version", -1);
        if (schemaVersion <= 0 || schemaVersion > CURRENT_SCHEMA_VERSION) {
            throw new ConfigValidationException(fileName, "schema-version",
                    String.valueOf(schemaVersion) + "（当前支持版本：1.." + CURRENT_SCHEMA_VERSION + "）");
        }

        String serverName = requireNonBlank(fileName, "server.name", yaml.getString("server.name", "我的生存服"));
        String tzRaw = yaml.getString("server.timezone", "Asia/Shanghai");
        ZoneId zoneId;
        try {
            zoneId = ZoneId.of(tzRaw == null ? "Asia/Shanghai" : tzRaw.trim());
        } catch (Exception ex) {
            throw new ConfigValidationException(fileName, "server.timezone", String.valueOf(tzRaw), ex);
        }

        String storageTypeRaw = yaml.getString("storage.type", "sqlite");
        GlanceConfig.StorageType storageType = parseStorageType(fileName, storageTypeRaw);
        String sqliteFile = requireNonBlank(fileName, "storage.sqlite-file", yaml.getString("storage.sqlite-file", "glance.db"));
        String host = yaml.getString("storage.mysql.host", "127.0.0.1");
        int mysqlPort = requireRange(fileName, "storage.mysql.port", yaml.getInt("storage.mysql.port", 3306), 1, 65535);
        String database = yaml.getString("storage.mysql.database", "glance");
        String username = yaml.getString("storage.mysql.username", "root");
        String password = yaml.getString("storage.mysql.password", "");
        boolean useSsl = yaml.getBoolean("storage.mysql.use-ssl", false);
        int maxPool = requireRange(fileName, "storage.mysql.max-pool-size", yaml.getInt("storage.mysql.max-pool-size", 6), 1, 32);
        String tablePrefix = yaml.getString("storage.mysql.table-prefix", "glance_");
        if (tablePrefix == null || !tablePrefix.matches("[a-zA-Z0-9_]{0,24}")) {
            throw new ConfigValidationException(fileName, "storage.mysql.table-prefix", String.valueOf(tablePrefix));
        }

        boolean webEnabled = yaml.getBoolean("web.enabled", true);
        String bindHost = requireNonBlank(fileName, "web.bind-host", yaml.getString("web.bind-host", "127.0.0.1"));
        int webPort = requireRange(fileName, "web.port", yaml.getInt("web.port", 8810), 1024, 65535);
        String publicUrl = yaml.getString("web.public-url", "").trim();
        boolean trustProxy = yaml.getBoolean("web.trust-proxy-headers", true);
        boolean authEnabled = yaml.getBoolean("web.auth-enabled", false);
        boolean publicRead = yaml.getBoolean("web.public-read", true);
        String adminPassword = yaml.getString("web.admin-password", "").trim();
        int sessionHours = requireRange(fileName, "web.session-hours", yaml.getInt("web.session-hours", 168), 1, 720);
        int magicTtl = requireRange(fileName, "web.magic-link-ttl-seconds", yaml.getInt("web.magic-link-ttl-seconds", 300), 30, 1800);

        int sampleInterval = requireRange(fileName, "sampling.sample-interval-seconds", yaml.getInt("sampling.sample-interval-seconds", 30), 5, 300);
        int sessionFlush = requireRange(fileName, "sampling.session-flush-seconds", yaml.getInt("sampling.session-flush-seconds", 60), 30, 600);
        int afkThreshold = requireRange(fileName, "sampling.afk-threshold-seconds", yaml.getInt("sampling.afk-threshold-seconds", 300), 60, 3600);
        double spikeMspt = requireDoubleRange(fileName, "sampling.spike-mspt-threshold", yaml.getDouble("sampling.spike-mspt-threshold", 55.0), 20.0, 500.0);
        int waveMin = requireRange(fileName, "sampling.disconnect-wave-min-players", yaml.getInt("sampling.disconnect-wave-min-players", 5), 2, 500);
        double waveRatio = requireDoubleRange(fileName, "sampling.disconnect-wave-ratio", yaml.getDouble("sampling.disconnect-wave-ratio", 0.45), 0.1, 1.0);

        int rawSamplesDays = requireRange(fileName, "retention.raw-samples-days", yaml.getInt("retention.raw-samples-days", 30), 3, 180);
        int rawSessionsDays = requireRange(fileName, "retention.raw-sessions-days", yaml.getInt("retention.raw-sessions-days", 90), 7, 365);
        int alertsDays = requireRange(fileName, "retention.alerts-days", yaml.getInt("retention.alerts-days", 30), 7, 365);
        boolean trackIpHash = yaml.getBoolean("retention.track-ip-hash", true);

        boolean metricsEnabled = yaml.getBoolean("custom-metrics.enabled", true);
        int metricsRefresh = requireRange(fileName, "custom-metrics.refresh-seconds", yaml.getInt("custom-metrics.refresh-seconds", 120), 30, 600);
        List<GlanceConfig.CustomMetricField> fields = new ArrayList<>();
        ConfigurationSection fieldsSec = yaml.getConfigurationSection("custom-metrics.fields");
        if (fieldsSec != null) {
            for (String key : fieldsSec.getKeys(false)) {
                ConfigurationSection item = fieldsSec.getConfigurationSection(key);
                if (item == null) {
                    continue;
                }
                String label = requireNonBlank(fileName, "custom-metrics.fields." + key + ".label", item.getString("label", key));
                String placeholder = requireNonBlank(fileName, "custom-metrics.fields." + key + ".placeholder", item.getString("placeholder", ""));
                fields.add(new GlanceConfig.CustomMetricField(key, label, placeholder));
            }
        }

        return new GlanceConfig(
                schemaVersion,
                new GlanceConfig.ServerSettings(serverName, zoneId),
                new GlanceConfig.StorageSettings(storageType, sqliteFile, host, mysqlPort, database, username, password, useSsl, maxPool, tablePrefix),
                new GlanceConfig.WebSettings(webEnabled, bindHost, webPort, publicUrl, trustProxy, authEnabled, publicRead, adminPassword, sessionHours, magicTtl),
                new GlanceConfig.SamplingSettings(sampleInterval, sessionFlush, afkThreshold, spikeMspt, waveMin, waveRatio),
                new GlanceConfig.RetentionSettings(rawSamplesDays, rawSessionsDays, alertsDays, trackIpHash),
                new GlanceConfig.CustomMetricsSettings(metricsEnabled, metricsRefresh, List.copyOf(fields))
        );
    }

    private static GlanceConfig.StorageType parseStorageType(String fileName, String raw) throws ConfigValidationException {
        if (raw == null) {
            throw new ConfigValidationException(fileName, "storage.type", "null");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sqlite" -> GlanceConfig.StorageType.SQLITE;
            case "mysql" -> GlanceConfig.StorageType.MYSQL;
            case "mariadb" -> GlanceConfig.StorageType.MARIADB;
            default -> throw new ConfigValidationException(fileName, "storage.type", raw + "（可选：sqlite/mysql/mariadb）");
        };
    }

    private static String requireNonBlank(String fileName, String path, String value) throws ConfigValidationException {
        if (value == null || value.isBlank()) {
            throw new ConfigValidationException(fileName, path, "不能为空");
        }
        return value.trim();
    }

    private static int requireRange(String fileName, String path, int value, int min, int max) throws ConfigValidationException {
        if (value < min || value > max) {
            throw new ConfigValidationException(fileName, path, value + "（允许范围：" + min + ".." + max + "）");
        }
        return value;
    }

    private static double requireDoubleRange(String fileName, String path, double value, double min, double max) throws ConfigValidationException {
        if (Double.isNaN(value) || value < min || value > max) {
            throw new ConfigValidationException(fileName, path, value + "（允许范围：" + min + ".." + max + "）");
        }
        return value;
    }

    public static YamlConfiguration loadBundledYaml(String classpathPath) throws IOException, InvalidConfigurationException {
        try (InputStream in = ConfigLoader.class.getResourceAsStream(classpathPath)) {
            if (in == null) {
                throw new IOException("Missing bundled resource: " + classpathPath);
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            return yaml;
        }
    }
}
