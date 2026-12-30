package ym.glance.config;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 加载 lang/zh_CN.yml 并通过 MiniMessage 渲染玩家文案（动态参数按纯文本安全注入）。
 */
public final class MessageService {
    private static final String LANG_RESOURCE = "lang/zh_CN.yml";
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final JavaPlugin plugin;
    private final Path dataFolder;
    private volatile YamlConfiguration messages;
    private volatile YamlConfiguration defaults;

    public MessageService(JavaPlugin plugin) {
        this.plugin = plugin;
        this.dataFolder = plugin.getDataFolder().toPath();
    }

    public MessageService(Path dataFolder) {
        this.plugin = null;
        this.dataFolder = dataFolder;
    }

    public void reload() throws ConfigValidationException {
        try {
            Path langPath = dataFolder.resolve(LANG_RESOURCE);
            Files.createDirectories(langPath.getParent());
            if (!Files.exists(langPath)) {
                if (plugin != null) {
                    plugin.saveResource(LANG_RESOURCE, false);
                } else {
                    try (var in = MessageService.class.getResourceAsStream("/" + LANG_RESOURCE)) {
                        if (in == null) {
                            throw new IOException("Missing bundled " + LANG_RESOURCE);
                        }
                        Files.copy(in, langPath);
                    }
                }
            }
            YamlConfiguration loaded = new YamlConfiguration();
            loaded.load(langPath.toFile());
            YamlConfiguration bundled = ConfigLoader.loadBundledYaml("/" + LANG_RESOURCE);
            this.defaults = bundled;
            this.messages = loaded;
        } catch (Exception ex) {
            throw new ConfigValidationException(LANG_RESOURCE, "<root>", ex.getMessage(), ex);
        }
    }

    public Component render(String key, boolean withPrefix, Map<String, String> placeholders) {
        String raw = getString(key);
        String prefix = withPrefix ? getString("prefix") : "";
        return miniMessage.deserialize(prefix + raw, buildResolver(placeholders));
    }

    public List<Component> renderLines(String key, Map<String, String> placeholders) {
        TagResolver resolver = buildResolver(placeholders);
        List<String> lines = getLines(key);
        return lines.stream().map(line -> miniMessage.deserialize(line, resolver)).toList();
    }

    public void send(Audience audience, String key, boolean withPrefix, Map<String, String> placeholders) {
        audience.sendMessage(render(key, withPrefix, placeholders));
    }

    public void send(Audience audience, String key) {
        send(audience, key, true, Map.of());
    }

    public void sendLines(Audience audience, String key, Map<String, String> placeholders) {
        for (Component line : renderLines(key, placeholders)) {
            audience.sendMessage(line);
        }
    }

    public void sendLines(Audience audience, String key, Map<String, String> placeholders, TagResolver extraResolver) {
        TagResolver resolver = TagResolver.resolver(buildResolver(placeholders), extraResolver);
        for (String line : getLines(key)) {
            audience.sendMessage(miniMessage.deserialize(line, resolver));
        }
    }

    private String getString(String key) {
        YamlConfiguration cur = messages;
        if (cur != null && cur.isString(key)) {
            return cur.getString(key, "");
        }
        YamlConfiguration def = defaults;
        if (def != null && def.isString(key)) {
            return def.getString(key, "");
        }
        return key;
    }

    private List<String> getLines(String key) {
        YamlConfiguration cur = messages;
        if (cur != null) {
            if (cur.isList(key)) {
                return cur.getStringList(key);
            }
            if (cur.isString(key)) {
                return List.of(cur.getString(key, ""));
            }
        }
        YamlConfiguration def = defaults;
        if (def != null) {
            if (def.isList(key)) {
                return def.getStringList(key);
            }
            if (def.isString(key)) {
                return List.of(def.getString(key, ""));
            }
        }
        return List.of(key);
    }

    private static TagResolver buildResolver(Map<String, String> placeholders) {
        if (placeholders == null || placeholders.isEmpty()) {
            return TagResolver.empty();
        }
        TagResolver.Builder builder = TagResolver.builder();
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            builder.resolver(Placeholder.unparsed(entry.getKey(), entry.getValue() == null ? "" : entry.getValue()));
        }
        return builder.build();
    }
}
