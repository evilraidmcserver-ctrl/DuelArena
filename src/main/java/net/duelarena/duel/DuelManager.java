package net.duelarena.duel;

import net.duelarena.arena.Arena;
import net.duelarena.util.LocationUtil;
import net.duelarena.util.MessageManager;
import net.duelarena.util.RaidPvPHook;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class DuelManager {

    private final JavaPlugin plugin;
    private final MessageManager messages;

    /** target uuid -> 邀請 */
    private final Map<UUID, DuelInvite> invites = new HashMap<>();
    /** 場地名稱(小寫) -> 進行中的決鬥 */
    private final Map<String, Duel> activeByArena = new HashMap<>();
    /** 玩家 uuid -> 決鬥(雙方在 ACTIVE 階段都有,CLEANUP 階段只有贏家有) */
    private final Map<UUID, Duel> byPlayer = new HashMap<>();

    private final RaidPvPHook raidPvP;

    /** 離線/死亡後等待傳回原位置的玩家(uuid -> 序列化座標),會存檔,重開伺服器也不會遺失。 */
    private final Map<UUID, String> pendingReturns = new HashMap<>();
    /** 待傳回玩家要還原的原遊戲模式(決鬥中被強制 SURVIVAL),與 pendingReturns 一起存檔。 */
    private final Map<UUID, GameMode> pendingGameModes = new HashMap<>();
    private final File pendingFile;

    /**
     * 本插件自己發起的傳送(進場/傳回/拉回邊界內)中的玩家。
     * DuelPlayerListener 的邊界檢查看到此標記就放行,其他來源(珍珠/指令/其他插件)
     * 的傳送一律受邊界限制。傳送是同步事件,標記只在 teleport() 呼叫期間存在。
     */
    private final Set<UUID> internalTeleports = new HashSet<>();

    /** 開始傳送失敗回滾用:resetForFight 前的狀態快照。 */
    private record FightSnapshot(double health, double absorption, int foodLevel,
                                 float saturation, float exhaustion, boolean allowFlight,
                                 Collection<PotionEffect> effects) {
        static FightSnapshot of(Player p) {
            return new FightSnapshot(p.getHealth(), p.getAbsorptionAmount(), p.getFoodLevel(),
                    p.getSaturation(), p.getExhaustion(), p.getAllowFlight(),
                    new ArrayList<>(p.getActivePotionEffects()));
        }

        void restore(Player p, GameMode originalMode) {
            if (originalMode != null) {
                p.setGameMode(originalMode);
            }
            p.setAllowFlight(allowFlight
                    || originalMode == GameMode.CREATIVE || originalMode == GameMode.SPECTATOR);
            for (PotionEffect effect : p.getActivePotionEffects()) {
                p.removePotionEffect(effect.getType());
            }
            for (PotionEffect effect : effects) {
                p.addPotionEffect(effect);
            }
            double max = maxHealth(p);
            p.setHealth(Math.max(0.0, Math.min(health, max)));
            p.setAbsorptionAmount(absorption);
            p.setFoodLevel(foodLevel);
            p.setSaturation(saturation);
            p.setExhaustion(exhaustion);
        }
    }

    private static double maxHealth(Player p) {
        AttributeInstance attr = p.getAttribute(Attribute.MAX_HEALTH);
        double max = attr != null ? attr.getValue() : 20.0;
        return max > 0 ? max : 20.0;
    }

    public DuelManager(JavaPlugin plugin, MessageManager messages) {
        this.plugin = plugin;
        this.messages = messages;
        this.raidPvP = new RaidPvPHook(plugin);
        this.pendingFile = new File(plugin.getDataFolder(), "pending-returns.yml");
        loadPending();
    }

    // ---------------- 待傳回位置 ----------------

    private void loadPending() {
        if (!pendingFile.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(pendingFile);
        ConfigurationSection sec = yaml.getConfigurationSection("pending");
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                try {
                    String raw = sec.getString(key);
                    if (raw != null) {
                        pendingReturns.put(UUID.fromString(key), raw);
                    }
                } catch (IllegalArgumentException ignored) {
                    // 壞掉的紀錄直接略過
                }
            }
        }
        ConfigurationSection modes = yaml.getConfigurationSection("gamemodes");
        if (modes != null) {
            for (String key : modes.getKeys(false)) {
                try {
                    String raw = modes.getString(key);
                    if (raw != null) {
                        pendingGameModes.put(UUID.fromString(key), GameMode.valueOf(raw));
                    }
                } catch (IllegalArgumentException ignored) {
                    // 壞掉的紀錄直接略過
                }
            }
        }
    }

    private void savePending() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<UUID, String> e : pendingReturns.entrySet()) {
            yaml.set("pending." + e.getKey(), e.getValue());
        }
        for (Map.Entry<UUID, GameMode> e : pendingGameModes.entrySet()) {
            yaml.set("gamemodes." + e.getKey(), e.getValue().name());
        }
        try {
            plugin.getDataFolder().mkdirs();
            yaml.save(pendingFile);
        } catch (IOException ex) {
            plugin.getLogger().severe("儲存 pending-returns.yml 失敗: " + ex.getMessage());
        }
    }

    private void addPendingReturn(UUID uuid, Location loc) {
        addPendingReturn(uuid, loc, null);
    }

    private void addPendingReturn(UUID uuid, Location loc, GameMode originalMode) {
        if (loc == null || loc.getWorld() == null) {
            return;
        }
        pendingReturns.put(uuid, LocationUtil.serialize(loc));
        if (originalMode != null) {
            pendingGameModes.put(uuid, originalMode);
        }
        savePending();
    }

    /** 取出並移除待還原的原遊戲模式(沒有紀錄回傳 null)。 */
    public GameMode consumePendingGameMode(UUID uuid) {
        GameMode mode = pendingGameModes.remove(uuid);
        if (mode != null) {
            savePending();
        }
        return mode;
    }

    /** 重生後還原原遊戲模式(延後 1 tick,避免被重生流程覆寫)。 */
    public void restorePendingGameModeLater(Player p) {
        GameMode mode = consumePendingGameMode(p.getUniqueId());
        if (mode == null) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (p.isOnline() && !isInDuel(p.getUniqueId())) {
                p.setGameMode(mode);
            }
        }, 1L);
    }

    /** 是否為本插件自己發起的傳送(邊界檢查放行用)。 */
    public boolean isInternalTeleport(UUID uuid) {
        return internalTeleports.contains(uuid);
    }

    /**
     * 本插件發起的傳送,繞過自己的邊界檢查。回傳 teleport() 的結果,
     * 呼叫端必須檢查 false 的情況(中止/回滾/保留 pending return)。
     */
    public boolean teleportInternal(Player p, Location loc) {
        if (p == null || loc == null || loc.getWorld() == null) {
            return false;
        }
        internalTeleports.add(p.getUniqueId());
        try {
            return p.teleport(loc);
        } finally {
            internalTeleports.remove(p.getUniqueId());
        }
    }

    /**
     * 把玩家傳回決鬥前位置並還原原遊戲模式。傳送失敗時保留 pending return
     * (含原遊戲模式),下次上線/重生再傳,人不留在場地裡假裝已離開。
     */
    private boolean returnPlayer(Player p, Location back, GameMode originalMode) {
        if (back == null) {
            if (originalMode != null) {
                p.setGameMode(originalMode);
            }
            return false;
        }
        if (teleportInternal(p, back)) {
            if (originalMode != null) {
                p.setGameMode(originalMode);
            }
            resyncSpeed(p);
            return true;
        }
        plugin.getLogger().warning("傳回玩家 " + p.getName() + " 失敗,已保留 pending return。");
        addPendingReturn(p.getUniqueId(), back, originalMode);
        messages.send(p, "duel.return-failed-pending");
        return false;
    }

    /** 取出並移除待傳回位置;若該世界目前沒載入則保留紀錄並回傳 null。 */
    public Location consumePendingReturn(UUID uuid) {
        String raw = pendingReturns.get(uuid);
        if (raw == null) {
            return null;
        }
        Location loc = LocationUtil.deserialize(raw);
        if (loc == null) {
            return null;
        }
        pendingReturns.remove(uuid);
        savePending();
        return loc;
    }

    /** 玩家上線時:若有待傳回位置且人還活著,就傳回去;死亡狀態則等重生事件處理。 */
    public void handleJoin(Player p) {
        if (!pendingReturns.containsKey(p.getUniqueId())) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline() || p.isDead()) {
                return;
            }
            Location loc = consumePendingReturn(p.getUniqueId());
            if (loc != null) {
                if (teleportInternal(p, loc)) {
                    GameMode mode = consumePendingGameMode(p.getUniqueId());
                    if (mode != null && !isInDuel(p.getUniqueId())) {
                        p.setGameMode(mode);
                    }
                    resyncSpeed(p);
                    messages.send(p, "duel.returned-after-relog");
                } else {
                    // 傳送失敗:把紀錄放回去(含原遊戲模式),下次上線/重生再試
                    plugin.getLogger().warning("上線傳回玩家 " + p.getName() + " 失敗,保留 pending return。");
                    addPendingReturn(p.getUniqueId(), loc, pendingGameModes.get(p.getUniqueId()));
                    messages.send(p, "duel.return-failed-pending");
                }
            }
        }, 5L);
    }

    private int cleanupSeconds() {
        return plugin.getConfig().getInt("settings.cleanup-seconds", 60);
    }

    private int inviteTimeoutSeconds() {
        return plugin.getConfig().getInt("settings.invite-timeout-seconds", 30);
    }

    private String typeName(net.duelarena.arena.ArenaType type) {
        return type == net.duelarena.arena.ArenaType.EXPLOSIVE
                ? messages.get("type.explosive")
                : messages.get("type.blade");
    }

    // ---------------- 邀請流程 ----------------

    public boolean isArenaBusy(Arena arena) {
        return activeByArena.containsKey(arena.getName().toLowerCase());
    }

    public boolean isInDuel(UUID uuid) {
        return byPlayer.containsKey(uuid);
    }

    public DuelInvite getInvite(UUID target) {
        return invites.get(target);
    }

    public String sendInvite(Player from, Player target, Arena arena) {
        if (from.getUniqueId().equals(target.getUniqueId())) {
            return messages.get("duel.cannot-invite-self");
        }
        if (!arena.isFullyConfigured()) {
            return messages.get("duel.arena-not-configured", "arena", arena.getName());
        }
        if (isArenaBusy(arena)) {
            return messages.get("duel.arena-busy", "arena", arena.getName());
        }
        if (isInDuel(from.getUniqueId())) {
            return messages.get("duel.self-in-duel");
        }
        if (isInDuel(target.getUniqueId())) {
            return messages.get("duel.target-in-duel", "target", target.getName());
        }
        if (raidPvP.isNewbie(from)) {
            return messages.get("duel.self-newbie");
        }
        if (raidPvP.isNewbie(target)) {
            return messages.get("duel.target-newbie", "target", target.getName());
        }
        // 戰鬥中不能邀請/被邀請,避免用決鬥傳送逃離戰鬥(RaidPvP 不在時 fail-open)
        if (raidPvP.isInCombat(from)) {
            return messages.get("duel.self-in-combat");
        }
        if (raidPvP.isInCombat(target)) {
            return messages.get("duel.target-in-combat", "target", target.getName());
        }
        if (from.isDead()) {
            return messages.get("duel.self-dead");
        }
        if (target.isDead()) {
            return messages.get("duel.target-dead", "target", target.getName());
        }
        if (invites.containsKey(target.getUniqueId())) {
            return messages.get("duel.target-has-pending-invite", "target", target.getName());
        }

        DuelInvite invite = new DuelInvite(from.getUniqueId(), target.getUniqueId(), arena);
        invites.put(target.getUniqueId(), invite);

        int timeout = inviteTimeoutSeconds();
        invite.setTimeoutTask(Bukkit.getScheduler().runTaskLater(plugin, () -> {
            DuelInvite cur = invites.get(target.getUniqueId());
            if (cur == invite) {
                invites.remove(target.getUniqueId());
                Player f = Bukkit.getPlayer(from.getUniqueId());
                Player t = Bukkit.getPlayer(target.getUniqueId());
                if (f != null) messages.send(f, "duel.invite-timeout-sender", "target", target.getName());
                if (t != null) messages.send(t, "duel.invite-timeout-target", "sender", from.getName());
            }
        }, timeout * 20L));

        messages.send(target, "duel.invite-received",
                "sender", from.getName(), "arena", arena.getName(), "type", typeName(arena.getType()));
        messages.send(from, "duel.invite-sent", "target", target.getName());
        return null;
    }

    public String cancelInvite(Player from) {
        for (Map.Entry<UUID, DuelInvite> e : invites.entrySet()) {
            if (e.getValue().getFrom().equals(from.getUniqueId())) {
                invites.remove(e.getKey());
                e.getValue().getTimeoutTask().cancel();
                Player target = Bukkit.getPlayer(e.getKey());
                if (target != null) {
                    messages.send(target, "duel.invite-cancelled-target", "sender", from.getName());
                }
                return null;
            }
        }
        return messages.get("duel.no-pending-invite-sent");
    }

    public String denyInvite(Player target) {
        DuelInvite invite = invites.remove(target.getUniqueId());
        if (invite == null) {
            return messages.get("duel.no-pending-invite-received");
        }
        invite.getTimeoutTask().cancel();
        Player from = Bukkit.getPlayer(invite.getFrom());
        if (from != null) {
            messages.send(from, "duel.invite-denied-sender", "target", target.getName());
        }
        messages.send(target, "duel.invite-denied-self");
        return null;
    }

    public String acceptInvite(Player target) {
        DuelInvite invite = invites.remove(target.getUniqueId());
        if (invite == null) {
            return messages.get("duel.no-pending-invite-received");
        }
        invite.getTimeoutTask().cancel();

        Player from = Bukkit.getPlayer(invite.getFrom());
        if (from == null || !from.isOnline()) {
            return messages.get("duel.inviter-offline");
        }
        Arena arena = invite.getArena();
        if (isArenaBusy(arena)) {
            return messages.get("duel.arena-taken");
        }
        if (!arena.isFullyConfigured()) {
            return messages.get("duel.arena-not-configured", "arena", arena.getName());
        }
        if (raidPvP.isNewbie(target)) {
            return messages.get("duel.self-newbie");
        }
        if (raidPvP.isNewbie(from)) {
            return messages.get("duel.inviter-newbie", "target", from.getName());
        }
        // 接受當下再查一次戰鬥狀態:邀請送出後才進入戰鬥也不能靠接受傳送逃跑
        if (raidPvP.isInCombat(target)) {
            return messages.get("duel.self-in-combat");
        }
        if (raidPvP.isInCombat(from)) {
            return messages.get("duel.inviter-in-combat", "target", from.getName());
        }
        if (target.isDead()) {
            return messages.get("duel.self-dead");
        }
        if (from.isDead()) {
            return messages.get("duel.target-dead", "target", from.getName());
        }
        if (isInDuel(from.getUniqueId()) || isInDuel(target.getUniqueId())) {
            return messages.get("duel.already-in-duel");
        }

        // startDuel 失敗(傳送失敗中止)時已通知雙方,不再回傳錯誤避免重複訊息
        startDuel(from, target, arena);
        return null;
    }

    // ---------------- 決鬥流程 ----------------

    private boolean startDuel(Player p1, Player p2, Arena arena) {
        Location spawn1 = arena.getSpawn1();
        Location spawn2 = arena.getSpawn2();
        if (spawn1 == null || spawn2 == null) {
            messages.send(p1, "duel.start-failed");
            messages.send(p2, "duel.start-failed");
            return false;
        }

        Duel duel = new Duel(arena, p1, p2, p1.getLocation().clone(), p2.getLocation().clone());
        FightSnapshot snap1 = FightSnapshot.of(p1);
        FightSnapshot snap2 = FightSnapshot.of(p2);
        activeByArena.put(arena.getName().toLowerCase(), duel);
        byPlayer.put(p1.getUniqueId(), duel);
        byPlayer.put(p2.getUniqueId(), duel);

        raidPvP.setKillOnly(p1, true);
        raidPvP.setKillOnly(p2, true);
        resetForFight(p1);
        resetForFight(p2);
        clearEnderPearls(p1);
        clearEnderPearls(p2);

        boolean moved1 = teleportInternal(p1, spawn1);
        boolean moved2 = moved1 && teleportInternal(p2, spawn2);
        if (!moved1 || !moved2) {
            // 任一方傳送失敗就中止整場:先解除決鬥登記(邊界/模式鎖定隨之解除),
            // 再把已進場的人傳回原位置,並回滾模式/血量/飢餓/藥水等 reset 內容。
            plugin.getLogger().warning("決鬥開始傳送失敗(" + p1.getName() + "=" + moved1
                    + ", " + p2.getName() + "=" + moved2 + "),中止決鬥並回滾。");
            activeByArena.remove(arena.getName().toLowerCase(), duel);
            byPlayer.remove(p1.getUniqueId(), duel);
            byPlayer.remove(p2.getUniqueId(), duel);
            raidPvP.setKillOnly(p1, false);
            raidPvP.setKillOnly(p2, false);
            if (moved1 && !teleportInternal(p1, duel.getReturnLoc(p1.getUniqueId()))) {
                // 連傳回都失敗:保留 pending return,下次上線/重生再傳回
                addPendingReturn(p1.getUniqueId(), duel.getReturnLoc(p1.getUniqueId()),
                        duel.getOriginalGameMode(p1.getUniqueId()));
                messages.send(p1, "duel.return-failed-pending");
            }
            snap1.restore(p1, duel.getOriginalGameMode(p1.getUniqueId()));
            snap2.restore(p2, duel.getOriginalGameMode(p2.getUniqueId()));
            messages.send(p1, "duel.start-failed");
            messages.send(p2, "duel.start-failed");
            return false;
        }
        resyncSpeed(p1);
        resyncSpeed(p2);

        String typeName = typeName(arena.getType());
        messages.send(p1, "duel.start", "opponent", p2.getName(), "type", typeName);
        messages.send(p2, "duel.start", "opponent", p1.getName(), "type", typeName);
        return true;
    }

    /** Geyser 換世界後 Bedrock 速度同步 bug 的 workaround:傳送後重設 walk speed 強制重新同步。 */
    private void resyncSpeed(Player p) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (p.isOnline()) {
                float speed = p.getWalkSpeed();
                p.setWalkSpeed(speed);
            }
        }, 2L);
    }

    /**
     * 決鬥開始前統一狀態,避免創造/旁觀無敵、殘血/滿飢餓差、飛行或載具帶進場:
     * 強制 SURVIVAL(原模式記在 Duel,結束傳回時還原)、下車/清乘客、關滑翔與飛行、
     * 血量補滿、吸收清零、飢餓/飽和統一、清藥水/火焰/摔落距離/動量。
     */
    private void resetForFight(Player p) {
        if (p.isInsideVehicle()) {
            p.leaveVehicle();
        }
        p.eject();
        p.setGliding(false);
        p.setFlying(false);
        p.setGameMode(GameMode.SURVIVAL);
        p.setAllowFlight(false);
        for (PotionEffect effect : p.getActivePotionEffects()) {
            p.removePotionEffect(effect.getType());
        }
        p.setAbsorptionAmount(0.0);
        p.setHealth(maxHealth(p));
        p.setFoodLevel(20);
        p.setSaturation(20.0f);
        p.setExhaustion(0.0f);
        p.setFireTicks(0);
        p.setFallDistance(0.0f);
        p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
    }

    /** 清除該玩家所有還在飛行中(尚未觸發傳送)的終界珍珠,不退還。 */
    private void clearEnderPearls(Player p) {
        UUID uuid = p.getUniqueId();
        for (org.bukkit.World world : Bukkit.getWorlds()) {
            for (EnderPearl pearl : world.getEntitiesByClass(EnderPearl.class)) {
                if (pearl.getShooter() instanceof Player shooter && shooter.getUniqueId().equals(uuid)) {
                    pearl.remove();
                }
            }
        }
    }

    /** 追蹤某個場地座標(long key)是決鬥中玩家放置的方塊。 */
    public void trackPlacedBlock(Duel duel, long key) {
        duel.getPlacedBlocks().add(key);
    }

    public void untrackPlacedBlock(Duel duel, long key) {
        duel.getPlacedBlocks().remove(key);
    }

    public Duel getDuel(UUID uuid) {
        return byPlayer.get(uuid);
    }

    public Duel getDuelByArena(Arena arena) {
        return activeByArena.get(arena.getName().toLowerCase());
    }

    /** 有玩家死亡,判定對手獲勝,進入整理階段。 */
    public void handleDeath(Player victim) {
        Duel duel = byPlayer.get(victim.getUniqueId());
        if (duel == null || duel.getState() != DuelState.ACTIVE) {
            return;
        }
        UUID winnerUuid = duel.getOpponent(victim.getUniqueId());
        endFight(duel, winnerUuid, victim.getUniqueId(), false);
    }

    /** 玩家離線視同棄權。 */
    public void handleQuit(Player p) {
        UUID uuid = p.getUniqueId();

        // 若有送出中的邀請,取消
        invites.entrySet().removeIf(e -> {
            if (e.getValue().getFrom().equals(uuid)) {
                e.getValue().getTimeoutTask().cancel();
                return true;
            }
            return false;
        });
        DuelInvite receivedInvite = invites.remove(uuid);
        if (receivedInvite != null) {
            receivedInvite.getTimeoutTask().cancel();
        }

        Duel duel = byPlayer.get(uuid);
        if (duel == null) {
            return;
        }
        if (duel.getState() == DuelState.ACTIVE) {
            UUID winnerUuid = duel.getOpponent(uuid);
            // 先記下要傳回的位置與原遊戲模式,下次上線(或重生)時傳回去並還原
            addPendingReturn(uuid, duel.getReturnLoc(uuid), duel.getOriginalGameMode(uuid));
            // 先結算(狀態變 CLEANUP),之後的死亡事件就不會重複判定
            endFight(duel, winnerUuid, uuid, true);
            // 決鬥中退出直接死亡,不留 NPC(既有規則)
            p.setHealth(0.0);
        } else if (uuid.equals(duel.getWinner())) {
            // 贏家在整理階段離線,直接結束整理,下次上線傳回原位置並還原原遊戲模式
            addPendingReturn(uuid, duel.getReturnLoc(uuid), duel.getOriginalGameMode(uuid));
            finishCleanup(duel, true);
        }
    }

    private void endFight(Duel duel, UUID winnerUuid, UUID loserUuid, boolean loserOffline) {
        duel.setState(DuelState.CLEANUP);
        duel.setWinner(winnerUuid);
        duel.setLoser(loserUuid);

        byPlayer.remove(loserUuid);
        raidPvP.setKillOnly(loserUuid, false);

        Player winner = Bukkit.getPlayer(winnerUuid);
        Player loser = Bukkit.getPlayer(loserUuid);

        // 清掉雙方還在飛的珍珠,避免決鬥結束後被珍珠拉回場地/場外
        if (winner != null) clearEnderPearls(winner);
        if (loser != null) clearEnderPearls(loser);

        if (!loserOffline && loser != null) {
            Location back = duel.getReturnLoc(loserUuid);
            if (back != null && loser.isDead()) {
                // 已死亡:改成重生時傳回原位置並還原原遊戲模式
                addPendingReturn(loserUuid, back, duel.getOriginalGameMode(loserUuid));
            } else {
                // 傳送失敗會保留 pending return,不假裝已離場
                returnPlayer(loser, back, duel.getOriginalGameMode(loserUuid));
            }
            messages.send(loser, "duel.lost");
        } else if (!loserOffline && loser == null) {
            // 輸家不在線上(非離線棄權路徑):保留 pending,下次上線傳回
            addPendingReturn(loserUuid, duel.getReturnLoc(loserUuid),
                    duel.getOriginalGameMode(loserUuid));
        }

        int seconds = cleanupSeconds();
        if (winner != null) {
            messages.send(winner, "duel.won", "seconds", seconds);
        }

        duel.setCleanupTask(Bukkit.getScheduler().runTaskLater(plugin,
                () -> finishCleanup(duel, false), seconds * 20L));
    }

    /** 贏家主動要求提早結束整理時間。 */
    public String requestLeave(Player winner) {
        Duel duel = byPlayer.get(winner.getUniqueId());
        if (duel == null || duel.getState() != DuelState.CLEANUP || !winner.getUniqueId().equals(duel.getWinner())) {
            return messages.get("duel.no-cleanup-pending");
        }
        finishCleanup(duel, false);
        return null;
    }

    private void finishCleanup(Duel duel, boolean winnerAlreadyOffline) {
        if (duel.getCleanupTask() != null) {
            duel.getCleanupTask().cancel();
        }

        Arena arena = duel.getArena();

        // 清掉場上沒被回收的方塊(直接消失,不掉落物品)
        if (arena.getWorld() != null) {
            org.bukkit.World world = Bukkit.getWorld(arena.getWorld());
            if (world != null) {
                Integer[] p1 = arena.getPos1();
                Integer[] p2 = arena.getPos2();
                if (p1[0] != null && p2[0] != null) {
                    int minX = Math.min(p1[0], p2[0]), maxX = Math.max(p1[0], p2[0]);
                    int minY = Math.min(p1[1], p2[1]), maxY = Math.max(p1[1], p2[1]);
                    int minZ = Math.min(p1[2], p2[2]), maxZ = Math.max(p1[2], p2[2]);

                    for (long key : duel.getPlacedBlocks()) {
                        int[] xyz = unpack(key);
                        if (xyz[0] >= minX && xyz[0] <= maxX
                                && xyz[1] >= minY && xyz[1] <= maxY
                                && xyz[2] >= minZ && xyz[2] <= maxZ) {
                            world.getBlockAt(xyz[0], xyz[1], xyz[2]).setType(org.bukkit.Material.AIR);
                        }
                    }

                    // 清掉場上殘留的掉落物
                    for (Item item : world.getEntitiesByClass(Item.class)) {
                        if (arena.contains(item.getLocation())) {
                            item.remove();
                        }
                    }
                }
            }
        }
        duel.getPlacedBlocks().clear();

        activeByArena.remove(arena.getName().toLowerCase());
        byPlayer.remove(duel.getWinner());
        raidPvP.setKillOnly(duel.getWinner(), false);

        if (!winnerAlreadyOffline) {
            Player winner = Bukkit.getPlayer(duel.getWinner());
            if (winner != null) {
                clearEnderPearls(winner);
                // 傳送失敗會保留 pending return(含原遊戲模式),不假裝已離場
                returnPlayer(winner, duel.getReturnLoc(duel.getWinner()),
                        duel.getOriginalGameMode(duel.getWinner()));
                messages.send(winner, "duel.cleanup-finished");
            } else if (duel.getWinner() != null) {
                // 贏家不在線上:保留 pending,下次上線傳回並還原原遊戲模式
                addPendingReturn(duel.getWinner(), duel.getReturnLoc(duel.getWinner()),
                        duel.getOriginalGameMode(duel.getWinner()));
            }
        }
    }

    private int[] unpack(long key) {
        int z = (int) (key & 0x3FFFFFFL);
        int y = (int) ((key >> 27) & 0x7FFL) - 512;
        int x = (int) ((key >> 38) & 0x3FFFFFFL);
        // 處理負數(封裝時只取低位,這裡還原符號)
        if (x >= (1 << 25)) x -= (1 << 26);
        if (z >= (1 << 25)) z -= (1 << 26);
        return new int[]{x, y, z};
    }
}
