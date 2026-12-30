package ym.glance.platform;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import ym.glance.config.GlanceConfig;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可选 PlaceholderAPI 桥接（反射调用，无硬编译依赖；仅在玩家所属线程调用）。
 */
public final class PlaceholderBridge {
    private volatile Method setPlaceholdersMethod;
    private volatile boolean checked;

    public boolean isAvailable() {
        if (!checked) {
            resolve();
        }
        return setPlaceholdersMethod != null && Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI");
    }

    public void reset() {
        checked = false;
        setPlaceholdersMethod = null;
    }

    public Map<String, String> evaluateForPlayer(Player player, List<GlanceConfig.CustomMetricField> fields) {
        Map<String, String> result = new LinkedHashMap<>();
        if (player == null || !player.isOnline() || fields == null || fields.isEmpty() || !isAvailable()) {
            return result;
        }
        Method method = setPlaceholdersMethod;
        if (method == null) {
            return result;
        }
        for (GlanceConfig.CustomMetricField field : fields) {
            try {
                Object parsed = method.invoke(null, player, field.placeholder());
                if (parsed instanceof String value && !value.isBlank() && !value.equals(field.placeholder())) {
                    result.put(field.id(), value.trim());
                }
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    private void resolve() {
        checked = true;
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            return;
        }
        try {
            Class<?> papiClass = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
            setPlaceholdersMethod = papiClass.getMethod("setPlaceholders", OfflinePlayer.class, String.class);
        } catch (Throwable ignored) {
            setPlaceholdersMethod = null;
        }
    }
}
