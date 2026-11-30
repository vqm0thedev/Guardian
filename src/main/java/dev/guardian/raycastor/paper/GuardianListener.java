package dev.guardian.raycastor.paper;

import dev.guardian.raycastor.paper.engine.BlockReader;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.PlayerView;
import dev.guardian.raycastor.paper.engine.Raycast;
import dev.guardian.raycastor.paper.net.PacketInterceptor;
import dev.guardian.raycastor.paper.staff.FreecamDetector;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.GameMode;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Connection lifecycle, dig tracking for prediction, and anti-freecam interaction checks. */
public final class GuardianListener implements Listener {

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent e) {
        GuardianManager.ensure(e.getPlayer());
        PacketInterceptor.inject(e.getPlayer());
        dev.guardian.raycastor.paper.staff.Spectate.onJoin(e.getPlayer());
    }

    /** Before the vanilla tab-list removal goes out: a culled player who really leaves must disappear from tab. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent e) {
        dev.guardian.raycastor.paper.staff.Spectate.onQuit(e.getPlayer());
        GuardianManager.remove(e.getPlayer().getUniqueId());
        dev.guardian.raycastor.paper.staff.Perms.forget(e.getPlayer().getUniqueId());
        FreecamDetector.forget(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ piston doors

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(org.bukkit.event.block.BlockPistonExtendEvent e) {
        Block b = e.getBlock();
        GuardianManager.pistonMoved(GuardianManager.level(b.getWorld()), b.getX(), b.getY(), b.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(org.bukkit.event.block.BlockPistonRetractEvent e) {
        Block b = e.getBlock();
        GuardianManager.pistonMoved(GuardianManager.level(b.getWorld()), b.getX(), b.getY(), b.getZ());
    }

    // ------------------------------------------------------------------ future generation (explosives)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExplosiveSpawn(org.bukkit.event.entity.EntitySpawnEvent e) {
        Entity en = e.getEntity();
        float power = en instanceof org.bukkit.entity.TNTPrimed ? 4f
                : en instanceof org.bukkit.entity.minecart.ExplosiveMinecart ? 5f
                : en instanceof org.bukkit.entity.EnderCrystal ? 6f : 0f;
        if (power > 0) {
            GuardianManager.predictExplosion(GuardianManager.level(en.getWorld()), en.getX(), en.getY(), en.getZ(), power);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBedOrAnchor(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        Block b = e.getClickedBlock();
        String dim = b.getWorld().getKey().toString();
        GuardianConfig cfg = GuardianConfig.get();
        boolean bedBoom = b.getBlockData() instanceof org.bukkit.block.data.type.Bed && !cfg.splitDimensions.contains(dim);
        boolean anchorBoom = b.getBlockData() instanceof org.bukkit.block.data.type.RespawnAnchor anchor
                && anchor.getCharges() > 0 && !cfg.fullHideDimensions.contains(dim);
        if (bedBoom || anchorBoom) {
            GuardianManager.predictExplosion(GuardianManager.level(b.getWorld()), b.getX() + 0.5, b.getY() + 0.5, b.getZ() + 0.5, 5f);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamageBlock(BlockDamageEvent e) {
        GuardianManager.onMining(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        GuardianManager.onMining(e.getPlayer());
    }

    // ------------------------------------------------------------------ anti-freecam

    private static boolean shouldCheck(Player p) {
        GuardianConfig cfg = GuardianConfig.get();
        if (!cfg.antiFreecamInteract && !cfg.freecamDetection) return false;
        if (p.getGameMode() == GameMode.SPECTATOR || p.getGameMode() == GameMode.CREATIVE) return false;
        PlayerView v = GuardianManager.get(p);
        return v != null && v.active();
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.LEFT_CLICK_BLOCK && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block b = e.getClickedBlock();
        if (b == null || !shouldCheck(e.getPlayer())) return;
        var pos = new BlockPos(b.getX(), b.getY(), b.getZ());
        checkCover(e.getPlayer(), new AABB(pos), pos.asLong(), e);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getCause() == org.bukkit.event.entity.EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && e.getDamager() instanceof Player p && shouldCheck(p)) entityAction(p, e.getEntity(), e);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onUseEntity(PlayerInteractEntityEvent e) {
        if (shouldCheck(e.getPlayer())) entityAction(e.getPlayer(), e.getRightClicked(), e);
    }

    private static void entityAction(Player p, Entity target, org.bukkit.event.Cancellable event) {
        checkCover(p, ((CraftEntity) target).getHandle().getBoundingBox(), Long.MIN_VALUE, event);
    }

    private static void checkCover(Player p, AABB target, long ignoreBlock, org.bukkit.event.Cancellable event) {
        ServerLevel level = GuardianManager.level(p.getWorld());
        Vec3 eye = ((CraftPlayer) p).getHandle().getEyePosition();
        if (!Raycast.hasConfirmedCover(BlockReader.live(level), eye, target, ignoreBlock)) return;
        FreecamDetector.onBlockedAction(p);
        if (GuardianConfig.get().antiFreecamInteract) event.setCancelled(true);
    }
}
