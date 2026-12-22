package net.duelarena.util;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * 以反射方式對接 RaidPvP 的公開 API(me.tsukieru.raidpvp.api.RaidPvPAPI),
 * 用來判斷玩家是否還在新手保護/戰鬥狀態中,不需要編譯期依賴。
 * RaidPvP 未安裝、未啟用或 API 失敗時一律 fail-open(視為不是新手/不在戰鬥),
 * 不會影響決鬥功能。
 */
public class RaidPvPHook {

    private static final String API_CLASS = "me.tsukieru.raidpvp.api.RaidPvPAPI";

    private final JavaPlugin plugin;
    private boolean resolved;
    private Method getApiMethod;
    private Method isNewbieProtectedMethod;
    private Method isInCombatMethod;
    private Method setKillOnlyMethod;
    private boolean warned;

    public RaidPvPHook(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    /** 決鬥中退出直接死亡,不產生 RaidPvP 戰鬥 NPC。 */
    public void setKillOnly(Player player, boolean killOnly) {
        if (!Bukkit.getPluginManager().isPluginEnabled("RaidPvP")) return;
        try {
            resolve();
            if (getApiMethod == null || setKillOnlyMethod == null) return;
            Object api = getApiMethod.invoke(null);
            if (api != null) setKillOnlyMethod.invoke(api, player.getUniqueId(), killOnly);
        } catch (Throwable t) {
            warnOnce("設定 RaidPvP 決鬥退出死亡失敗: " + t);
        }
    }

    public void setKillOnly(UUID uuid, boolean killOnly) {
        if (!Bukkit.getPluginManager().isPluginEnabled("RaidPvP")) return;
        try {
            resolve();
            if (getApiMethod == null || setKillOnlyMethod == null) return;
            Object api = getApiMethod.invoke(null);
            if (api != null) setKillOnlyMethod.invoke(api, uuid, killOnly);
        } catch (Throwable t) {
            warnOnce("設定 RaidPvP 決鬥退出死亡失敗: " + t);
        }
    }

    public boolean isNewbie(Player player) {
        if (!plugin.getConfig().getBoolean("settings.block-newbie-protected", true)) {
            return false;
        }
        if (!Bukkit.getPluginManager().isPluginEnabled("RaidPvP")) {
            return false;
        }
        try {
            resolve();
            if (getApiMethod == null || isNewbieProtectedMethod == null) {
                return false;
            }
            Object api = getApiMethod.invoke(null);
            if (api == null) {
                return false;
            }
            Object result = isNewbieProtectedMethod.invoke(api, player.getUniqueId());
            return result instanceof Boolean b && b;
        } catch (Throwable t) {
            warnOnce("讀取 RaidPvP 新手保護狀態失敗: " + t);
            return false;
        }
    }

    /**
     * 玩家是否在 RaidPvP 戰鬥狀態中。戰鬥中不能邀請/接受決鬥,
     * 避免用決鬥傳送逃離戰鬥。API 不在/失敗時 fail-open 回傳 false。
     */
    public boolean isInCombat(Player player) {
        if (!plugin.getConfig().getBoolean("settings.block-in-combat", true)) {
            return false;
        }
        if (!Bukkit.getPluginManager().isPluginEnabled("RaidPvP")) {
            return false;
        }
        try {
            resolve();
            if (getApiMethod == null || isInCombatMethod == null) {
                return false;
            }
            Object api = getApiMethod.invoke(null);
            if (api == null) {
                return false;
            }
            Object result = isInCombatMethod.invoke(api, player.getUniqueId());
            return result instanceof Boolean b && b;
        } catch (Throwable t) {
            warnOnce("讀取 RaidPvP 戰鬥狀態失敗: " + t);
            return false;
        }
    }

    private void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        try {
            Class<?> apiClass = Class.forName(API_CLASS);
            getApiMethod = apiClass.getMethod("get");
            // 各方法分開解析:舊版缺某個 API 只停用該項檢查,不拖垮其他項。
            try {
                isNewbieProtectedMethod = apiClass.getMethod("isNewbieProtected", UUID.class);
            } catch (Throwable ignored) {
                // 舊版 RaidPvP 沒有此 API,新手保護檢查停用(fail-open)
            }
            try {
                isInCombatMethod = apiClass.getMethod("isInCombat", UUID.class);
            } catch (Throwable ignored) {
                // 舊版 RaidPvP 沒有此 API,戰鬥狀態檢查停用(fail-open)
            }
            try {
                setKillOnlyMethod = apiClass.getMethod("setCombatLogoutKillOnly", UUID.class, boolean.class);
            } catch (Throwable ignored) {
                // 舊版 RaidPvP 沒有此 API,決鬥退出會走原本的 combat-log 模式
            }
        } catch (Throwable t) {
            warnOnce("偵測到 RaidPvP,但找不到可用的 API,新手保護/戰鬥狀態檢查已停用。");
        }
    }

    private void warnOnce(String msg) {
        if (!warned) {
            warned = true;
            plugin.getLogger().warning(msg);
        }
    }
}
