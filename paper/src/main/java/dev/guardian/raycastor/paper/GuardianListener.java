package dev.guardian.raycastor.paper;

import dev.guardian.raycastor.paper.engine.BlockReader;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.PlayerView;
import dev.guardian.raycastor.paper.engine.Raycast;
import dev.guardian.raycastor.paper.engine.Visibility;
import dev.guardian.raycastor.paper.net.PacketInterceptor;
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
        dev.guardian.raycastor.paper.staff.FreecamDetector.forget(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ passive freecam detection

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(org.bukkit.event.player.PlayerMoveEvent e) {
        org.bukkit.Location f = e.getFrom(), t = e.getTo();
        if (f.getX() != t.getX() || f.getY() != t.getY() || f.getZ() != t.getZ()
                || f.getYaw() != t.getYaw() || f.getPitch() != t.getPitch()) {
            dev.guardian.raycastor.paper.staff.FreecamDetector.onBodyMoved(e.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoinFreecamClock(PlayerJoinEvent e) {
        dev.guardian.raycastor.paper.staff.FreecamDetector.onBodyMoved(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHotbar(org.bukkit.event.player.PlayerItemHeldEvent e) {
        dev.guardian.raycastor.paper.staff.FreecamDetector.onPassiveActivity(e.getPlayer(), "switched hotbar slot");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwapHands(org.bukkit.event.player.PlayerSwapHandItemsEvent e) {
        dev.guardian.raycastor.paper.staff.FreecamDetector.onPassiveActivity(e.getPlayer(), "swapped hands");
    }

    /** Arm swing at nothing (mining or hitting a real target in front of the body doesn't count). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwing(org.bukkit.event.player.PlayerAnimationEvent e) {
        if (e.getAnimationType() != org.bukkit.event.player.PlayerAnimationType.ARM_SWING) return;
        Player p = e.getPlayer();
        if (p.getTargetBlockExact(5) != null || p.getTargetEntity(4) != null) return;
        dev.guardian.raycastor.paper.staff.FreecamDetector.onPassiveActivity(p, "swung at the air");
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
        PlayerView v = GuardianManager.get(e.getPlayer());
        boolean unseen = v != null && Visibility.isHiddenCell(v, BlockReader.live(GuardianManager.level(b.getWorld())), b.getX(), b.getY(), b.getZ());
        boolean reachable = !unseen && canReachBlock(e.getPlayer(), b);
        dev.guardian.raycastor.paper.staff.FreecamDetector.onAction(e.getPlayer(), b.getLocation().toVector().add(new org.bukkit.util.Vector(0.5, 0.5, 0.5)),
                !reachable && !unseen, unseen);
        if (!reachable && GuardianConfig.get().antiFreecamInteract) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p && shouldCheck(p)) entityAction(p, e.getEntity(), e);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onUseEntity(PlayerInteractEntityEvent e) {
        if (shouldCheck(e.getPlayer())) entityAction(e.getPlayer(), e.getRightClicked(), e);
    }

    private static void entityAction(Player p, Entity target, org.bukkit.event.Cancellable event) {
        boolean visible = canSee(p, target);
        dev.guardian.raycastor.paper.staff.FreecamDetector.onAction(p, target.getBoundingBox().getCenter(), !visible, false);
        if (!visible && GuardianConfig.get().antiFreecamInteract) event.setCancelled(true);
    }

    private static boolean canReachBlock(Player p, Block b) {
        ServerLevel level = GuardianManager.level(p.getWorld());
        BlockReader r = BlockReader.live(level);
        Vec3 eye = ((CraftPlayer) p).getHandle().getEyePosition();
        int x = b.getX(), y = b.getY(), z = b.getZ();
        double cx = x + 0.5, cy = y + 0.5, cz = z + 0.5;
        if (eye.distanceToSqr(cx, cy, cz) < 2.25) return true;
        PlayerView v = GuardianManager.get(p);
        if (v != null && Visibility.isHiddenCell(v, r, x, y, z)) return false;
        long self = net.minecraft.core.BlockPos.asLong(x, y, z);
        double in = 0.15;
        for (int i = 0; i < 8; i++) {
            double px = x + ((i & 1) == 0 ? in : 1 - in), py = y + ((i & 2) == 0 ? in : 1 - in), pz = z + ((i & 4) == 0 ? in : 1 - in);
            if (Raycast.isClear(r, eye.x, eye.y, eye.z, px, py, pz, self)) return true;
        }
        double[][] faces = {{0.5, 0, 0}, {-0.5, 0, 0}, {0, 0.5, 0}, {0, -0.5, 0}, {0, 0, 0.5}, {0, 0, -0.5}};
        for (double[] f : faces) {
            if (Raycast.isClear(r, eye.x, eye.y, eye.z, cx + f[0], cy + f[1], cz + f[2], self)) return true;
        }
        return Raycast.isClear(r, eye.x, eye.y, eye.z, cx, cy, cz, self);
    }

    private static boolean canSee(Player p, Entity target) {
        ServerLevel level = GuardianManager.level(p.getWorld());
        BlockReader r = BlockReader.live(level);
        Vec3 eye = ((CraftPlayer) p).getHandle().getEyePosition();
        AABB bb = ((CraftEntity) target).getHandle().getBoundingBox();
        Vec3 c = bb.getCenter();
        if (eye.distanceToSqr(c) < 4) return true;
        Vec3[] pts = {c, new Vec3(c.x, bb.maxY - 0.1, c.z), new Vec3(bb.minX, bb.minY, bb.minZ), new Vec3(bb.maxX, bb.maxY, bb.maxZ),
                new Vec3(bb.minX, bb.maxY, bb.maxZ), new Vec3(bb.maxX, bb.minY, bb.minZ)};
        for (Vec3 t : pts) if (Raycast.isClear(r, eye, t)) return true;
        return false;
    }
}
