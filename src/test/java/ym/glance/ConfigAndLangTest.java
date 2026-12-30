package ym.glance;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ym.glance.config.ConfigLoader;
import ym.glance.config.ConfigValidationException;
import ym.glance.config.MessageService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConfigAndLangTest {

    @Test
    void loadsDefaultConfigAndGeneratesSecrets(@TempDir Path tempDir) throws Exception {
        ConfigLoader loader = new ConfigLoader(tempDir);
        ConfigLoader.LoadResult res = loader.load();

        assertEquals(1, res.config().schemaVersion());
        assertEquals("127.0.0.1", res.config().web().bindHost());
        assertEquals(8810, res.config().web().port());
        assertFalse(res.config().web().authEnabled());
        assertFalse(res.passwordGenerated());
        assertFalse(res.ipSalt().isBlank());
        assertTrue(Files.exists(tempDir.resolve(".secrets/ip.salt")));

        // 再次加载应复用已持久化的盐
        ConfigLoader.LoadResult second = loader.load();
        assertEquals(res.ipSalt(), second.ipSalt());
    }

    @Test
    void rejectsInvalidConfigWithPathAndReason() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", 99);
        ConfigValidationException ex = assertThrows(ConfigValidationException.class,
                () -> ConfigLoader.parseAndValidate("config.yml", yaml));
        assertEquals("schema-version", ex.path());

        YamlConfiguration badPort = new YamlConfiguration();
        badPort.set("schema-version", 1);
        badPort.set("web.port", 80);
        ConfigValidationException portEx = assertThrows(ConfigValidationException.class,
                () -> ConfigLoader.parseAndValidate("config.yml", badPort));
        assertEquals("web.port", portEx.path());
    }

    @Test
    void rendersZhCnMessagesWithoutLegacyCodes(@TempDir Path tempDir) throws Exception {
        MessageService messages = new MessageService(tempDir);
        messages.reload();

        String rawLang = Files.readString(tempDir.resolve("lang/zh_CN.yml"));
        assertFalse(rawLang.contains("§"), "语言文件不应包含传统 § 颜色码");
        assertFalse(rawLang.matches("(?s).*&[0-9a-fk-or].*"), "语言文件不应包含传统 & 颜色码");

        Component reloadMsg = messages.render("reload-success", true, Map.of());
        String plain = PlainTextComponentSerializer.plainText().serialize(reloadMsg);
        assertTrue(plain.contains("Glance"));
        assertTrue(plain.contains("重载完成"));

        List<Component> helpLines = messages.renderLines("help.user", Map.of());
        assertEquals(3, helpLines.size());

        // 确保恶意玩家名不会被解析为 MiniMessage 标签
        Component safe = messages.render("player-not-found", true, Map.of("player", "<red>Evil</red>"));
        assertTrue(PlainTextComponentSerializer.plainText().serialize(safe).contains("<red>Evil</red>"));
    }
}
