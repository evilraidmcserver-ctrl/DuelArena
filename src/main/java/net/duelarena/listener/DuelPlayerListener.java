package net.duelarena.listener;

import net.duelarena.arena.Arena;
import net.duelarena.arena.ArenaManager;
import net.duelarena.duel.Duel;
import net.duelarena.duel.DuelManager;
import net.duelarena.duel.DuelState;
import net.duelarena.util.MessageManager;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerAttemptPickupItemEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.util.Vector;

import java.util.Locale;
import java.util.UUID;

public class DuelPlayerListener implements Listener {

    private final JavaPlugin plugin;
    private final ArenaManager arenaManager;
    private final DuelManager duelManager;
    private final MessageManager messages;

    public DuelPlayerListener(JavaPlugin plugin, ArenaManager arenaManager,
                              DuelManager duelManager, MessageManager messages) {
        this.plugin = plugin;
        this.arenaManager = arenaManager;
        this.duelManager = duelManager;
        this.messages = messages;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        duelManager.handleDeath(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        duelManager.handleQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        duelManager.handleJoin(event.getPlayer());
    }

    /** 決鬥輸家(或戰鬥中退出被判死亡的人)重生時,傳回決鬥前的位置並還原原遊戲模式。 */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRespawn(PlayerRespawnEvent event) {
        Location loc = duelManager.consumePendingReturn(event.getPlayer().getUniqueId());
        if (loc != null) {
            event.setRespawnLocation(loc);
            duelManager.restorePendingGameModeLater(event.getPlayer());
        }
    }

    /**
     * 傳送邊界限制(不只紫頌果):
     * 1. 紫頌果:決鬥中玩家一律取消;起點或終點在任何場地內也取消(原有規則)。
     * 2. 決鬥中(含贏家整理期間)玩家:終點不在自己場地範圍內的傳送一律取消,
     *    涵蓋終界珍珠、指令、其他插件、傳送門、旁觀傳送等所有 cause。
     *    本插件自己發起的進場/傳回傳送以 internal 標記放行。
     * 3. 非參賽者:不能傳送進正在進行決鬥的場地(珍珠/指令/旁觀都一樣)。
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        if (duelManager.isInternalTeleport(player.getUniqueId())) {
            return;
        }
        Location to = event.getTo();
        Duel duel = duelManager.getDuel(player.getUniqueId());

        if (event.getCause() == PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT) {
            if (duel != null
                    || arenaManager.findArenaAt(event.getFrom()) != null
                    || (to != null && arenaManager.findArenaAt(to) != null)) {
                event.setCancelled(true);
            }
            return;
        }

        if (duel != null) {
            if (to == null || !duel.getArena().contains(to)) {
                event.setCancelled(true);
                notifyBoundary(player, event.getCause());
            }
            return;
        }

        if (to != null) {
            Arena arena = arenaManager.findArenaAt(to);
            if (arena != null && duelManager.getDuelByArena(arena) != null) {
                event.setCancelled(true);
                notifyBoundary(player, event.getCause());
            }
        }
    }

    /** 珍珠/紫頌果取消不刷訊息,其他傳送被擋才提示。 */
    private void notifyBoundary(Player player, PlayerTeleportEvent.TeleportCause cause) {
        if (cause != PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                && cause != PlayerTeleportEvent.TeleportCause.CHORUS_FRUIT) {
            messages.send(player, "duel.boundary-blocked");
        }
    }

    /**
     * 移動邊界:決鬥中玩家從場地內跨到場地外(走路、鞘翅滑翔、擊退、激流等)
     * 一律拉回原地並清動量/滑翔。只擋「跨界」這一步,避免場地框選與出生點
     * 設定不一致時把人完全凍住;傳送出界另由 onTeleport 全面封鎖。
     * 坐在載具上時由 onVehicleMove 處理。
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null || from.getWorld() != to.getWorld()
                || (from.getBlockX() == to.getBlockX()
                && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ())) {
            return;
        }
        Player player = event.getPlayer();
        if (player.isInsideVehicle()) {
            return;
        }
        Duel duel = duelManager.getDuel(player.getUniqueId());
        if (duel == null) {
            // 非參賽者也不能用走路/鞘翅/擊退等方式跨進正在進行決鬥的場地
            Arena entered = arenaManager.findArenaAt(to);
            if (entered != null && !entered.contains(from)
                    && duelManager.getDuelByArena(entered) != null) {
                event.setTo(from.clone());
                if (player.isGliding()) {
                    player.setGliding(false);
                }
                player.setVelocity(new Vector(0, 0, 0));
            }
            return;
        }
        Arena arena = duel.getArena();
        if (arena.contains(from) && !arena.contains(to)) {
            event.setTo(from.clone());
            if (player.isGliding()) {
                player.setGliding(false);
            }
            player.setVelocity(new Vector(0, 0, 0));
        }
    }

    /** 載具邊界:載著決鬥中玩家的載具跨出場地時拉回;拉回失敗就讓參賽者下車並傳回界內。 */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onVehicleMove(VehicleMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getWorld() != to.getWorld()
                || (from.getBlockX() == to.getBlockX()
                && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ())) {
            return;
        }
        for (Entity passenger : event.getVehicle().getPassengers()) {
            if (!(passenger instanceof Player player)) {
                continue;
            }
            Duel duel = duelManager.getDuel(player.getUniqueId());
            Arena arena;
            boolean crossing;
            if (duel != null) {
                // 參賽者被載具載出場地
                arena = duel.getArena();
                crossing = arena.contains(from) && !arena.contains(to);
            } else {
                // 非參賽者搭載具跨進進行中的場地
                arena = arenaManager.findArenaAt(to);
                crossing = arena != null && !arena.contains(from)
                        && duelManager.getDuelByArena(arena) != null;
            }
            if (crossing) {
                event.getVehicle().setVelocity(new Vector(0, 0, 0));
                if (!event.getVehicle().teleport(from.clone())) {
                    player.leaveVehicle();
                    duelManager.teleportInternal(player, from.clone());
                }
                return;
            }
        }
    }

    /** 決鬥中鎖定 SURVIVAL:開始時強制後,中途也不能被指令/其他插件改回創造或旁觀。 */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        if (event.getNewGameMode() != GameMode.SURVIVAL
                && duelManager.isInDuel(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
            messages.send(event.getPlayer(), "duel.gamemode-blocked");
        }
    }

    /**
     * 第三方傷害限制:
     * - 參賽者(含整理中的贏家)只能被對手傷害;非參賽者玩家、其投射物/TNT/寵物
     *   造成的傷害一律取消。無法歸屬的傷害來源(水晶/TNT 礦車/怪物)若在場地外
     *   也取消,在場地內則視為參賽者佈置的機關放行,避免打壞爆炸場玩法。
     * - 參賽者也不能傷害場外非參賽者。
     * 自己造成的傷害(自己的珍珠/TNT)放行。
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamageByEntity(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        UUID attackerUuid = resolveAttackerUuid(event.getDamager());
        Duel victimDuel = duelManager.getDuel(victim.getUniqueId());

        if (victimDuel != null) {
            if (attackerUuid != null) {
                boolean self = attackerUuid.equals(victim.getUniqueId());
                boolean opponent = victimDuel.getState() == DuelState.ACTIVE
                        && victimDuel.isParticipant(attackerUuid);
                if (!self && !opponent) {
                    event.setCancelled(true);
                }
            } else {
                Entity origin = resolveOriginEntity(event.getDamager());
                if (origin == null || !victimDuel.getArena().contains(origin.getLocation())) {
                    event.setCancelled(true);
                }
            }
            return;
        }

        if (attackerUuid != null && !attackerUuid.equals(victim.getUniqueId())
                && duelManager.isInDuel(attackerUuid)) {
            event.setCancelled(true);
        }
    }

    /** 從傷害實體追溯攻擊者玩家:本人、投射物射手、TNT 點燃者、寵物主人。 */
    private UUID resolveAttackerUuid(Entity damager) {
        if (damager instanceof Player player) {
            return player.getUniqueId();
        }
        if (damager instanceof Projectile projectile) {
            ProjectileSource shooter = projectile.getShooter();
            return shooter instanceof Player player ? player.getUniqueId() : null;
        }
        if (damager instanceof TNTPrimed tnt) {
            return tnt.getSource() instanceof Player player ? player.getUniqueId() : null;
        }
        if (damager instanceof Tameable tameable && tameable.getOwner() != null) {
            return tameable.getOwner().getUniqueId();
        }
        if (damager instanceof AreaEffectCloud cloud) {
            return cloud.getSource() instanceof Player player ? player.getUniqueId() : null;
        }
        return null;
    }

    /** 無法歸屬到玩家時,傷害的來源實體(投射物的射手、TNT 的來源,否則傷害實體本身)。 */
    private Entity resolveOriginEntity(Entity damager) {
        if (damager instanceof Projectile projectile
                && projectile.getShooter() instanceof Entity shooter) {
            return shooter;
        }
        if (damager instanceof TNTPrimed tnt && tnt.getSource() != null) {
            return tnt.getSource();
        }
        if (damager instanceof AreaEffectCloud cloud
                && cloud.getSource() instanceof Entity source) {
            return source;
        }
        return damager;
    }

    /**
     * 撿拾限制:進行中場地內的掉落物只有該場參賽者(含整理中的贏家)能撿,
     * 非參賽者(與非玩家實體)一律取消;參賽者也不能隔著邊界撿場外物品。
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        Location itemLoc = event.getItem().getLocation();
        if (event.getEntity() instanceof Player player) {
            if (!canPickup(player, itemLoc)) {
                event.setCancelled(true);
            }
            return;
        }
        Arena arena = arenaManager.findArenaAt(itemLoc);
        if (arena != null && duelManager.getDuelByArena(arena) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAttemptPickup(PlayerAttemptPickupItemEvent event) {
        if (!canPickup(event.getPlayer(), event.getItem().getLocation())) {
            event.setCancelled(true);
        }
    }

    /** 非參賽者在進行中場地內丟物品(餵裝備/補給給參賽者)一律取消。 */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDropItem(PlayerDropItemEvent event) {
        Player player = event.getPlayer();
        if (duelManager.isInDuel(player.getUniqueId())) {
            return;
        }
        Arena arena = arenaManager.findArenaAt(player.getLocation());
        if (arena != null && duelManager.getDuelByArena(arena) != null) {
            event.setCancelled(true);
        }
    }

    private boolean canPickup(Player player, Location itemLoc) {
        Duel duel = duelManager.getDuel(player.getUniqueId());
        if (duel != null) {
            return duel.getArena().contains(itemLoc);
        }
        Arena arena = arenaManager.findArenaAt(itemLoc);
        return arena == null || duelManager.getDuelByArena(arena) == null;
    }

    /** 決鬥中(含贏家整理期間)禁止使用 config.yml 黑名單內的指令。 */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!duelManager.isInDuel(player.getUniqueId())) {
            return;
        }
        if (player.hasPermission("duelarena.admin.bypass")) {
            return;
        }
        String typed = normalizeCommand(event.getMessage());
        if (typed.isEmpty()) {
            return;
        }
        for (String entry : plugin.getConfig().getStringList("settings.blocked-commands")) {
            String blocked = normalizeCommand(entry);
            if (blocked.isEmpty()) {
                continue;
            }
            if (typed.equals(blocked) || typed.startsWith(blocked + " ")) {
                event.setCancelled(true);
                messages.send(player, "duel.command-blocked");
                return;
            }
        }
    }

    /** 去掉開頭的 /、轉小寫、合併空白,並移除第一個字的前綴(例如 minecraft:tp -> tp)。 */
    private String normalizeCommand(String raw) {
        String line = raw.trim();
        while (line.startsWith("/")) {
            line = line.substring(1);
        }
        line = line.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (line.isEmpty()) {
            return line;
        }
        int space = line.indexOf(' ');
        String label = space < 0 ? line : line.substring(0, space);
        String rest = space < 0 ? "" : line.substring(space);
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1);
        }
        return label + rest;
    }
}
