package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import dev.guardian.raycastor.paper.net.PacketInterceptor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ChunkMap;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Anti-ESP on Paper: entities without line of sight are hidden with Player#hideEntity (plugin-scoped, so it never
 * fights vanish plugins). Raycasts run one task per player in parallel against a ChunkGrid snapshot.
 */
public final class EntityCuller {
    private EntityCuller() {}

    private static final int HIDDEN = 0, LINGER = 1, SEEN = 2;

    private record Target(Entity entity, int id, AABB box, Vec3 velocity, long key) {}

    private static final class Job {
        final PlayerView view;
        final Vec3[] eyes;
        final List<Target> targets = new ArrayList<>();
        final List<Entity> exempt = new ArrayList<>();
        IntOpenHashSet alive;
        ChunkGrid grid;
        int[] results;

        Job(PlayerView view, Vec3[] eyes) {
            this.view = view;
            this.eyes = eyes;
        }

        void run(GuardianConfig cfg, long now) {
            int[] out = new int[targets.size()];
            for (int i = 0; i < targets.size(); i++) out[i] = computeVisible(view, eyes, grid, targets.get(i), cfg, now);
            results = out;
        }
    }

    public static void tick() {
        GuardianConfig cfg = GuardianConfig.get();
        long now = GuardianManager.currentTick();
        if (!cfg.entityCulling) {
            if (now % 20 == 0) showAll();
            return;
        }
        if (now % LoadGovernor.entityInterval() != 0) return;
        boolean cleanup = now % 200 == 0;
        int viewDist = Bukkit.getViewDistance() * 16 + 16;
        double maxD2 = (double) viewDist * viewDist;

        for (org.bukkit.World w : Bukkit.getWorlds()) {
            List<Player> players = w.getPlayers();
            if (players.isEmpty()) continue;
            ServerLevel level = GuardianManager.level(w);
            List<Entity> all = new ArrayList<>();
            for (Entity e : level.getAllEntities()) all.add(e);

            List<Runnable> tasks = new ArrayList<>();
            List<Job> jobs = new ArrayList<>();
            for (Player p : players) {
                PlayerView v = GuardianManager.get(p);
                if (v == null) continue;
                if (!v.active()) {
                    if (!v.culledIds.isEmpty()) showAllFor(v);
                    continue;
                }
                PlayerView eff = v.effective();
                if (eff != v) {
                    // spectate POV: see exactly the entities the target's client has
                    ServerPlayer me = v.handle();
                    ServerPlayer target = eff.player != null ? eff.handle() : null;
                    for (Entity e : all) {
                        if (e == me) continue;
                        boolean visible = e == target || isSpectateTag(e) || eff.entityState.get(e.getId()) != 0;
                        apply(v, e, visible);
                    }
                    continue;
                }
                ServerPlayer sp = v.handle();
                Job job = new Job(v, eyes(v, sp, cfg));
                if (cleanup) job.alive = new IntOpenHashSet();
                for (Entity e : all) {
                    if (e == sp) continue;
                    if (job.alive != null) job.alive.add(e.getId());
                    if (e.distanceToSqr(sp) > maxD2) continue;
                    if (isExempt(sp, e, cfg)) {
                        job.exempt.add(e);
                        continue;
                    }
                    long key = geometryKey(job.eyes[0], e.getBoundingBox(), v.blockEpoch);
                    if (v.entityCheckKey.get(e.getId()) == key && v.entityState.get(e.getId()) >= 0) {
                        if (v.entityState.get(e.getId()) == 1) v.entityLastSeen.put(e.getId(), now);
                        continue;
                    }
                    job.targets.add(new Target(e, e.getId(), e.getBoundingBox(), velocity(e), key));
                }
                job.grid = ChunkGrid.capture(level, sp.getBlockX(), sp.getBlockZ(), Math.min(viewDist, 160));
                jobs.add(job);
                tasks.add(() -> job.run(cfg, now));
            }

            Parallel.runAll(tasks);

            for (Job job : jobs) {
                for (Entity e : job.exempt) apply(job.view, e, true);
                if (job.results != null) {
                    for (int i = 0; i < job.targets.size(); i++) {
                        Target t = job.targets.get(i);
                        int res = job.results[i];
                        if (res == LINGER) job.view.entityCheckKey.remove(t.id);
                        else job.view.entityCheckKey.put(t.id, t.key);
                        apply(job.view, t.entity, res != HIDDEN);
                    }
                }
                if (job.alive != null) {
                    IntOpenHashSet alive = job.alive;
                    job.view.entityState.keySet().removeIf(id -> !alive.contains(id));
                    job.view.entityLastSeen.keySet().removeIf(id -> !alive.contains(id));
                    job.view.entityCheckKey.keySet().removeIf(id -> !alive.contains(id));
                }
            }
        }
    }

    /**
     * Packet-level culling (not Paper's hideEntity, which also stops your arrows hitting hidden mobs and lets blocks
     * be placed inside them). Hide: the client is told the entity is gone and the Netty handler drops every later
     * packet about it. Show: the tracker's own spawn data is re-sent. Tab list, AI, farms, projectiles: untouched.
     */
    private static void apply(PlayerView v, Entity e, boolean visible) {
        long next = visible ? 1 : 0;
        if (v.entityState.get(e.getId()) == next) return;
        v.entityState.put(e.getId(), next);
        int id = e.getId();
        if (visible) {
            if (v.culledIds.remove(id)) respawn(v, e);
        } else if (v.culledIds.add(id)) {
            if (isTrackedBy(v, e)) PacketInterceptor.sendTrusted(v, new ClientboundRemoveEntitiesPacket(id));
        }
    }

    private static ChunkMap.TrackedEntity tracked(Entity e) {
        if (!(e.level() instanceof ServerLevel level)) return null;
        return level.getChunkSource().chunkMap.entityMap.get(e.getId());
    }

    private static boolean isTrackedBy(PlayerView v, Entity e) {
        ChunkMap.TrackedEntity te = tracked(e);
        return te != null && te.seenBy.contains(v.handle().connection);
    }

    private static void respawn(PlayerView v, Entity e) {
        ChunkMap.TrackedEntity te = tracked(e);
        if (te == null || !te.seenBy.contains(v.handle().connection)) return; // out of range: vanilla spawns it later
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
        te.serverEntity.sendPairingData(v.handle(), packets::add);
        if (!packets.isEmpty()) PacketInterceptor.sendTrusted(v, new ClientboundBundlePacket(packets));
    }

    private static void showAllFor(PlayerView v) {
        for (Integer id : new ArrayList<>(v.culledIds)) {
            v.culledIds.remove(id);
            Entity e = GuardianManager.level(v.player.getWorld()).getEntity(id);
            if (e != null) respawn(v, e);
        }
        v.entityState.clear();
        v.entityCheckKey.clear();
    }

    /** Plugin disable / feature off: give every culled entity back. */
    public static void showAll() {
        for (PlayerView v : GuardianManager.views()) {
            if (!v.culledIds.isEmpty()) showAllFor(v);
        }
    }

    /**
     * Where the player can see from: the eyes (index 0), the F5 front/back cameras (4 blocks along the look
     * direction, stopping at the first wall like the vanilla camera) and the movement-predicted eyes.
     */
    private static Vec3[] eyes(PlayerView v, ServerPlayer sp, GuardianConfig cfg) {
        Entity cam = sp.getCamera() != null ? sp.getCamera() : sp;
        Vec3 eye = cam.getEyePosition();
        List<Vec3> out = new ArrayList<>(4);
        out.add(eye);
        BlockReader r = BlockReader.live((ServerLevel) cam.level());
        Vec3 look = cam.getLookAngle();
        for (int dir = -1; dir <= 1; dir += 2) {
            Vec3 f5 = f5Camera(r, eye, look.scale(dir));
            if (f5.distanceToSqr(eye) > 0.25) out.add(f5);
        }
        int pt = cfg.entityPredictTicks;
        if (pt > 0 && v.velX * v.velX + v.velY * v.velY + v.velZ * v.velZ > 1.0e-4) {
            out.add(eye.add(v.velX * pt, v.velY * pt, v.velZ * pt));
        }
        return out.toArray(new Vec3[0]);
    }

    private static Vec3 f5Camera(BlockReader r, Vec3 eye, Vec3 dir) {
        Vec3 last = eye;
        for (double d = 0.25; d <= 4.0; d += 0.25) {
            Vec3 p = eye.add(dir.scale(d));
            net.minecraft.world.level.block.state.BlockState s = r.get((int) Math.floor(p.x), (int) Math.floor(p.y), (int) Math.floor(p.z));
            if (s == null || BlockRules.isEspOccluder(s)) break;
            last = p;
        }
        return last;
    }

    private static boolean isSpectateTag(Entity e) {
        return e.getTags().contains("guardian_spectate_tag");
    }

    private static boolean isExempt(ServerPlayer sp, Entity e, GuardianConfig cfg) {
        if (isSpectateTag(e)) return true;
        if (!cfg.cullAllEntities && !(e instanceof ServerPlayer)) return true;
        if (e instanceof EnderDragon || e instanceof EnderDragonPart) return true;
        if (sp.getCamera() == e) return true;
        if (e.getRootVehicle() == sp.getRootVehicle()) return true;
        if (e instanceof Projectile proj && proj.getOwner() == sp) return true;
        return e.isCurrentlyGlowing();
    }

    private static Vec3 velocity(Entity e) {
        if (e instanceof ServerPlayer sp) {
            PlayerView tv = GuardianManager.get(sp.getUUID());
            if (tv != null) return new Vec3(tv.velX, tv.velY, tv.velZ);
        }
        return e.getDeltaMovement();
    }

    private static int computeVisible(PlayerView v, Vec3[] eyes, BlockReader reader, Target t, GuardianConfig cfg, long now) {
        AABB box = t.box;
        Vec3 center = box.getCenter();
        double alwaysD = cfg.entityAlwaysVisibleDistance;
        if (eyes[0].distanceToSqr(center) <= alwaysD * alwaysD) return mark(v, t.id, now, true, cfg);
        if (inHiddenCells(v, reader, box)) return mark(v, t.id, now, false, cfg);
        if (v.aboveGround && isUnderground(reader, box, cfg)
                && eyes[0].distanceToSqr(center) > cfg.undergroundCloseDistance * cfg.undergroundCloseDistance) {
            return mark(v, t.id, now, false, cfg);
        }
        int pt = cfg.entityPredictTicks;
        AABB[] boxes;
        if (pt <= 0 || t.velocity.lengthSqr() <= 1.0e-4) {
            boxes = new AABB[]{box};
        } else if (t.velocity.lengthSqr() * pt * pt > 1.0) {
            // fast movers (mobs falling down a farm shaft): also check halfway, so they never pop in mid-air
            boxes = new AABB[]{box, box.move(t.velocity.scale(pt * 0.5)), box.move(t.velocity.scale(pt))};
        } else {
            boxes = new AABB[]{box, box.move(t.velocity.scale(pt))};
        }
        for (AABB b : boxes) {
            AABB bb = b.inflate(0.05);
            Vec3 c = bb.getCenter();
            Vec3[] pts = {
                    c, new Vec3(c.x, bb.maxY - 0.05, c.z),
                    new Vec3(bb.minX, bb.minY, bb.minZ), new Vec3(bb.maxX, bb.minY, bb.minZ),
                    new Vec3(bb.minX, bb.minY, bb.maxZ), new Vec3(bb.maxX, bb.minY, bb.maxZ),
                    new Vec3(bb.minX, bb.maxY, bb.minZ), new Vec3(bb.maxX, bb.maxY, bb.minZ),
                    new Vec3(bb.minX, bb.maxY, bb.maxZ), new Vec3(bb.maxX, bb.maxY, bb.maxZ)
            };
            for (Vec3 from : eyes) {
                for (Vec3 to : pts) {
                    if (Raycast.isClear(reader, from, to)) return mark(v, t.id, now, true, cfg);
                }
            }
        }
        return mark(v, t.id, now, false, cfg);
    }

    private static boolean isUnderground(BlockReader r, AABB b, GuardianConfig cfg) {
        int top = r.surfaceTop((int) Math.floor(b.getCenter().x), (int) Math.floor(b.getCenter().z));
        return top != BlockReader.UNKNOWN && b.maxY < top - cfg.undergroundDepth;
    }

    private static boolean inHiddenCells(PlayerView v, BlockReader r, AABB b) {
        int x0 = (int) Math.floor(b.minX), x1 = (int) Math.floor(b.maxX);
        int y0 = (int) Math.floor(b.minY), y1 = (int) Math.floor(b.maxY);
        int z0 = (int) Math.floor(b.minZ), z1 = (int) Math.floor(b.maxZ);
        if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) > 64) return false;
        for (int x = x0; x <= x1; x++)
            for (int y = y0; y <= y1; y++)
                for (int z = z0; z <= z1; z++)
                    if (!Visibility.isHiddenCell(v, r, x, y, z)) return false;
        return true;
    }

    private static int mark(PlayerView v, int id, long now, boolean seenNow, GuardianConfig cfg) {
        if (seenNow) {
            v.entityLastSeen.put(id, now);
            return SEEN;
        }
        long last = v.entityLastSeen.get(id);
        return last != Long.MIN_VALUE && now - last <= cfg.entityLingerTicks ? LINGER : HIDDEN;
    }

    private static long geometryKey(Vec3 eye, AABB b, long epoch) {
        long h = 1469598103934665603L;
        h = (h ^ Math.round(eye.x * 4)) * 1099511628211L;
        h = (h ^ Math.round(eye.y * 4)) * 1099511628211L;
        h = (h ^ Math.round(eye.z * 4)) * 1099511628211L;
        h = (h ^ Math.round(b.minX * 4)) * 1099511628211L;
        h = (h ^ Math.round(b.minY * 4)) * 1099511628211L;
        h = (h ^ Math.round(b.minZ * 4)) * 1099511628211L;
        h = (h ^ Math.round(b.maxY * 4)) * 1099511628211L;
        return (h ^ epoch) * 1099511628211L;
    }
}
