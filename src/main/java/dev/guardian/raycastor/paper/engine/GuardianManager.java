package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import dev.guardian.raycastor.paper.net.PacketInterceptor;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Owns every PlayerView, schedules flood-casts on worker threads and pushes reveal/hide diffs to clients. */
public final class GuardianManager {
    private static final long RESEND_TIME_BUDGET_NANOS = 3_000_000L;
    private static final Map<UUID, PlayerView> VIEWS = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<Result> RESULTS = new ConcurrentLinkedQueue<>();
    private static ThreadPoolExecutor workers;
    private static volatile long tick;
    private static int resendCountdown;
    private static int resendCursor;

    public static volatile long computeCount, lastComputeNanos, instantPatches, explosionPredictions, recoveries, pistonSyncs,
            collisionReveals, stuckFixes;
    private static long lastErrorLog = Long.MIN_VALUE / 2;

    private record Result(PlayerView view, int generation, RevealMap map, RevealMap old,
                          Long2ObjectOpenHashMap<ShortArrayList> candidates, long nanos) {}

    private record Candidate(PlayerView view, double priority) {}

    private GuardianManager() {}

    public static void start() {
        stop();
        AtomicInteger n = new AtomicInteger();
        workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(GuardianConfig.get().workerThreads, r -> {
            Thread t = new Thread(r, "Guardian-Raycastor-" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
    }

    public static boolean isIdle() {
        return workers == null || (workers.getQueue().isEmpty() && workers.getActiveCount() == 0);
    }

    /** PlugManX-safe: threads are really gone when this returns (no class-loader leak). */
    public static void stop() {
        if (workers != null) {
            workers.shutdownNow();
            try {
                workers.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        workers = null;
        VIEWS.clear();
        RESULTS.clear();
    }

    public static long currentTick() {
        return tick;
    }

    public static PlayerView get(UUID id) {
        return VIEWS.get(id);
    }

    public static PlayerView get(Player p) {
        PlayerView v = VIEWS.get(p.getUniqueId());
        if (v != null && v.player != p) v.player = p;
        return v;
    }

    public static PlayerView getOrCreate(Player p) {
        PlayerView v = get(p);
        if (v == null) {
            v = VIEWS.computeIfAbsent(p.getUniqueId(), k -> new PlayerView(p));
        }
        return v;
    }

    public static PlayerView ensure(Player p) {
        PlayerView v = getOrCreate(p);
        if (v.worldId == null) refresh(v);
        return v;
    }

    public static void remove(UUID id) {
        PlayerView v = VIEWS.remove(id);
        if (v != null) v.generation++;
        for (PlayerView o : VIEWS.values()) o.culledPlayers.remove(id);
    }

    public static Iterable<PlayerView> views() {
        return VIEWS.values();
    }

    public static ServerLevel level(World w) {
        return ((CraftWorld) w).getHandle();
    }

    // ------------------------------------------------------------------ mode / zones

    static WorldMode computeMode(Player player) {
        GuardianConfig cfg = GuardianConfig.get();
        if (!cfg.enabled) return WorldMode.NONE;
        PlayerView self = VIEWS.get(player.getUniqueId());
        if (self != null && self.spectating) {
            // Guardian spectate: real world, or exactly the target's view (same world only)
            PlayerView m = self.mirror;
            if (self.spectateRealView || m == null || m.player == null || !m.player.isOnline()
                    || !m.player.getWorld().equals(player.getWorld())) return WorldMode.NONE;
            return m.mode;
        }
        // Spectator is freecam: it must not bypass through a rank. Checked before the bypass rules.
        if (player.getGameMode() == GameMode.SPECTATOR && !cfg.obfuscateSpectators) return WorldMode.NONE;
        if (dev.guardian.raycastor.paper.staff.Perms.bypasses(player)) return WorldMode.NONE; // op / developer & owner
        String dim = player.getWorld().getKey().toString();
        if (cfg.fullHideDimensions.contains(dim)) return cfg.netherHiding ? WorldMode.FULL_HIDE : WorldMode.GENERIC;
        if (cfg.splitDimensions.contains(dim)) return WorldMode.SPLIT;
        if (cfg.endDimensions.contains(dim)) return WorldMode.END;
        return WorldMode.GENERIC;
    }

    /** @return true if the zone layout changed and already-sent chunks must be re-sent. */
    static boolean refresh(PlayerView v) {
        Player p = v.player;
        UUID world = p.getWorld().getUID();
        if (v.needsMainReset) {
            v.needsMainReset = false;
            RevealMap keep = v.reveal;
            v.resetForWorld();
            v.reveal = keep;
        }
        if (!world.equals(v.worldId)) {
            synchronized (v.computeLock) {
                v.worldId = world;
                v.resetForWorld();
                v.sentChunks.clear();
            }
            v.mode = computeMode(p);
            v.deep = isDeep(v, false);
            return false;
        }
        WorldMode mode = computeMode(p);
        PlayerView eff = v.effective();
        boolean deep = mode == WorldMode.SPLIT && (eff != v ? eff.deep : isDeep(v, v.deep));
        boolean changed = mode != v.mode || deep != v.deep;
        v.mode = mode;
        v.deep = deep;
        return changed;
    }

    /**
     * Deep = the surface is not sent at all; only what you can see (your base) + 3 wall layers exists for you.
     * You are deep below y -15, or (underground unload) when your eyes are 10+ blocks under the grass / sea floor
     * above you. Hysteresis + a 2 s dwell stop it from flipping (and re-sending chunks) when you hover at the edge.
     */
    private static boolean isDeep(PlayerView v, boolean wasDeep) {
        GuardianConfig cfg = GuardianConfig.get();
        if (v.mode != WorldMode.SPLIT) return false;
        if (!cfg.deepSwitching) return false;
        double eyeY = v.player.getEyeLocation().getY();
        boolean byY = cfg.deepZoneHiding && (wasDeep ? eyeY <= cfg.surfaceShowAboveY : eyeY < cfg.surfaceHideBelowY);
        boolean byDepth = false;
        if (cfg.undergroundUnloadSurface && cfg.undergroundSeparation && cfg.surfaceHiding) {
            // lowest ground in a 5x5 area (not just the column above you): walking under hills doesn't flip it
            int line5 = BlockReader.live(level(v.player.getWorld()))
                    .surfaceLine(v.player.getLocation().getBlockX(), v.player.getLocation().getBlockZ());
            if (line5 != BlockReader.UNKNOWN) {
                double line = line5 + cfg.surfaceDepth - cfg.undergroundDepth;
                byDepth = wasDeep ? eyeY < line + cfg.deepFlipHysteresis : eyeY < line;
            }
        }
        boolean deep = byY || byDepth;
        if (deep != wasDeep) {
            if (tick - v.lastDeepFlipTick < cfg.deepFlipDwellTicks) return wasDeep;
            v.lastDeepFlipTick = tick;
        }
        return deep;
    }

    // ------------------------------------------------------------------ Netty-side hooks

    /**
     * Netty thread: the player changed world and the server thread has not noticed yet. Switch the
     * view right here so the new world's first chunks are already obfuscated (no dimension-change leak).
     * The server thread finishes the reset (queues, entity maps) on its next tick.
     */
    public static void netSyncWorld(PlayerView v) {
        UUID world = v.player.getWorld().getUID();
        if (world.equals(v.worldId)) return;
        synchronized (v.computeLock) {
            if (world.equals(v.worldId)) return;
            v.generation++;
            v.reveal = null;
            v.sentChunks.clear();
            v.mode = computeMode(v.player);
            v.deep = false;
            v.openTerrain = false;
            v.worldId = world;
            v.needsMainReset = true;
        }
    }

    /**
     * Netty thread: make sure visibility exists before the first chunk leaves (the "rejoin at y -5 and see
     * everything" leak). Safe on any thread: it only reads already-loaded chunks.
     */
    public static void ensureReveal(PlayerView v, ServerLevel level) {
        if (v.reveal != null || !v.active()) return;
        PlayerView eff = v.effective();
        if (eff != v) {
            RevealMap m = eff.reveal;
            if (m != null) {
                v.reveal = m;
                return;
            }
        }
        synchronized (v.computeLock) {
            if (v.reveal == null) computeNow(v, level);
        }
    }

    /**
     * Netty thread: a block update is about to reach this player. Used instead of a world hook to learn which
     * walls just opened (mining, explosions) and to wake the flood-cast; kelp/crops/redstone never wake it.
     */
    public static void noteBlockChange(PlayerView v, BlockPos pos, BlockState newState) {
        RevealMap m = v.reveal;
        if (m == null || !v.active()) return;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        int depth = m.depth(x, y, z);
        boolean open = BlockRules.isPassable(newState);
        boolean touches = depth >= 0 || m.depth(x + 1, y, z) == 0 || m.depth(x - 1, y, z) == 0 || m.depth(x, y + 1, z) == 0
                || m.depth(x, y - 1, z) == 0 || m.depth(x, y, z + 1) == 0 || m.depth(x, y, z - 1) == 0;
        if (!touches) return;
        if (depth == 0 && open) return; // was open, still open (water flow, kelp, crops...)
        if (depth > 0 && !open) return; // was wall, still wall
        v.dirty = true;
        v.blockEpoch++;
        if (open && v.pendingOpen.size() < 4096) v.pendingOpen.add(pos.asLong());
    }

    public static void onMining(Player p) {
        PlayerView v = get(p);
        if (v != null) v.lastMiningTick = tick;
    }

    // ------------------------------------------------------------------ tick (server thread)

    public static void tick() {
        tick++;
        GuardianConfig cfg = GuardianConfig.get();
        LoadGovernor.tick();
        if (resendCountdown > 0 && --resendCountdown == 0) resendEveryone();

        Result r;
        while ((r = RESULTS.poll()) != null) applyResult(r);

        List<Candidate> candidates = new ArrayList<>();
        List<PlayerView> resendViews = new ArrayList<>();
        int inFlight = 0;
        int pistonBudget = cfg.pistonSyncPerTick;
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerView v = getOrCreate(player);
            ServerLevel level = level(player.getWorld());
            resendViews.add(v);

            v.velX = player.getX() - v.lastX;
            v.velY = player.getY() - v.lastY;
            v.velZ = player.getZ() - v.lastZ;
            v.lastX = player.getX();
            v.lastY = player.getY();
            v.lastZ = player.getZ();

            if (refresh(v)) scheduleResendAll(v, false);
            if (!v.active()) {
                v.pendingOpen.clear();
                if (v.reveal != null) {
                    v.reveal = null;
                    scheduleResendAll(v);
                }
                continue;
            }
            boolean above = separationActive(v, cfg) && isAboveGround(level, player.getX(), player.getEyeLocation().getY(), player.getZ(), cfg, v.aboveGround, 1.5);
            if (above != v.aboveGround) {
                v.statAboveFlips++;
                v.aboveGround = above;
                v.dirty = true;
                v.blockEpoch++;
            }
            // open flat terrain: no fake rock at all while the player stands in the open there
            boolean open = cfg.openTerrainBypass && cfg.surfaceHiding && v.mode == WorldMode.SPLIT && !v.deep
                    && (v.effective() != v ? v.effective().openTerrain : isOpenFlatTerrain(player, level, v.openTerrain));
            if (open != v.openTerrain) {
                v.openTerrain = open;
                v.dirty = true;
                v.blockEpoch++;
                scheduleResendAll(v, false); // chunks built under the other rule must be rebuilt
            }
            if (v.inFlight && tick - v.lastComputeTick > 200) {
                v.inFlight = false;
                v.generation++;
                v.dirty = true;
            }
            if (v.recoveryPending && cfg.recovery) {
                v.recoveryPending = false;
                recoveries++;
                v.reveal = null;
                v.overlay = null;
                scheduleResendAll(v);
            }
            if (v.effective() != v) {
                mirrorTick(v, level, cfg);
                continue;
            }
            if (!v.pendingOpen.isEmpty()) instantReveal(v, level, cfg);
            if (cfg.collisionGuard && player.getGameMode() != GameMode.SPECTATOR) collisionGuard(v, level, cfg, player);
            if (!v.updateQueue.isEmpty()) drainUpdates(v, level, cfg.maxSectionUpdatesPerTick);
            // budget first: a due sync that finds no budget must stay pending (it is the only exact re-check)
            if (pistonBudget > 0 && dueForPistonSync(v)) {
                pistonBudget--;
                syncRecompute(v, level, cfg);
            }
            if (cfg.hideGrowth && (tick + v.uuid.hashCode()) % 10 == 0) resyncGrowth(v, level);

            if (v.inFlight) {
                inFlight++;
            } else if (workers != null && tick - v.lastComputeTick >= LoadGovernor.recomputeMinTicks()) {
                ServerPlayer sp = v.handle();
                double moved2 = Double.MAX_VALUE;
                boolean turned = false;
                RevealMap m = v.reveal;
                if (m != null) {
                    Vec3 eye = sp.getEyePosition();
                    double dx = eye.x - m.originX, dy = eye.y - m.originY, dz = eye.z - m.originZ;
                    moved2 = dx * dx + dy * dy + dz * dz;
                    Vec3 look = sp.getLookAngle();
                    turned = look.x * m.lookX + look.y * m.lookY + look.z * m.lookZ < 0.9;
                }
                boolean moved = moved2 >= cfg.recomputeDistance * cfg.recomputeDistance;
                if (moved || turned || v.dirty) {
                    double prio = (v.dirty ? 1000 : 0) + Math.min(Math.sqrt(moved2), 500) * 10
                            + (turned ? 50 : 0) + (tick - v.lastComputeTick);
                    candidates.add(new Candidate(v, prio));
                }
            }
        }

        if (!candidates.isEmpty()) {
            candidates.sort((a, b) -> Double.compare(b.priority, a.priority));
            int budget = cfg.smartScheduling ? cfg.maxSchedulesPerTick : Integer.MAX_VALUE;
            int maxInFlight = cfg.smartScheduling ? cfg.workerThreads * 4 : Integer.MAX_VALUE;
            for (Candidate c : candidates) {
                if (budget <= 0 || inFlight >= maxInFlight) break;
                scheduleAsync(c.view, level(c.view.player.getWorld()), cfg);
                budget--;
                inFlight++;
            }
        }
        processResends(resendViews, cfg);
    }

    private static FloodCaster.Predict predictFor(PlayerView v, GuardianConfig cfg) {
        return predictFor(v, cfg, false);
    }

    /** @param extended follow big caves past the cube (async flood only: it is the expensive part) */
    private static FloodCaster.Predict predictFor(PlayerView v, GuardianConfig cfg, boolean extended) {
        boolean p = cfg.prediction;
        return new FloodCaster.Predict(p && v.isMining(tick), cfg.predictShellDepth, cfg.predictRange,
                v.velX, v.velY, v.velZ, p ? cfg.predictVelocityTicks : 0,
                v.aboveGround ? cfg.undergroundDepth : -1, closeDist2(v, cfg),
                cfg.playerRevealRadius,
                extended ? (int) Math.round(cfg.extendedFloodRadius * Math.min(1.0, LoadGovernor.floodRadius() / (double) cfg.floodRadius)) : 0,
                cfg.extendedNodeCap, skyMinY(v, cfg), cfg.baseShellDepth, cfg.voidBehindShell,
                cfg.lineOfSightOres);
    }

    /** Underground separation: what's this close is always shown; more when you move fast (falling down a hole). */
    private static double closeDist2(PlayerView v, GuardianConfig cfg) {
        double speed = Math.sqrt(v.velX * v.velX + v.velY * v.velY + v.velZ * v.velZ);
        double d = Math.min(48, cfg.undergroundCloseDistance + speed * 15);
        return d * d;
    }

    /** Open-sky skipping is exact only where air above the surface is never hidden: overworld, not deep. */
    static int skyMinY(PlayerView v, GuardianConfig cfg) {
        if (!cfg.skySkip || v.mode != WorldMode.SPLIT || v.deep) return FloodCaster.Predict.NO_SKY;
        return cfg.deepZoneHiding ? cfg.deepZoneY : Integer.MIN_VALUE + 1;
    }

    static boolean separationActive(PlayerView v, GuardianConfig cfg) {
        return cfg.undergroundSeparation && cfg.surfaceHiding && v.mode == WorldMode.SPLIT && !v.deep;
    }

    private static void scheduleAsync(PlayerView v, ServerLevel level, GuardianConfig cfg) {
        ServerPlayer sp = v.handle();
        Vec3 eye = sp.getEyePosition();
        Vec3 look = sp.getLookAngle();
        RevealMap old = v.reveal;
        int radius = LoadGovernor.floodRadius(), cap = LoadGovernor.nodeCap(), shell = cfg.shellDepth;
        int extra = 0;
        if (old != null) {
            double dx = eye.x - old.originX, dz = eye.z - old.originZ;
            extra = (int) Math.ceil(Math.sqrt(dx * dx + dz * dz)) + Math.max(0, cfg.floodRadius - radius);
        }
        int reach = Math.max(radius, cfg.extendedFloodRadius);
        int gridRadius = Math.min(reach + 1 + extra, reach * 2 + 2);
        ChunkGrid grid = ChunkGrid.capture(level, (int) Math.floor(eye.x), (int) Math.floor(eye.z), gridRadius);
        int gen = v.generation;
        FloodCaster.Predict predict = predictFor(v, cfg, true);
        v.inFlight = true;
        v.dirty = false;
        v.overlay = null;
        v.lastComputeTick = tick;
        workers.execute(() -> {
            try {
                long t0 = System.nanoTime();
                RevealMap map = FloodCaster.compute(grid, eye.x, eye.y, eye.z, look.x, look.y, look.z,
                        radius, cap, shell, predict);
                Long2ObjectOpenHashMap<ShortArrayList> cand = old == null ? null : diffCandidates(v, old, map, grid, null);
                RESULTS.add(new Result(v, gen, map, old, cand, System.nanoTime() - t0));
            } catch (Throwable t) {
                GuardianPlugin.LOGGER.error("Flood-cast failed", t);
                RESULTS.add(new Result(v, gen, null, null, null, 0));
            }
        });
    }

    /** Any thread (uses only loaded chunks). */
    static void computeNow(PlayerView v, ServerLevel level) {
        GuardianConfig cfg = GuardianConfig.get();
        ServerPlayer sp = v.handle();
        Vec3 eye = sp.getEyePosition();
        Vec3 look = sp.getLookAngle();
        int radius = LoadGovernor.floodRadius();
        ChunkGrid grid = ChunkGrid.capture(level, (int) Math.floor(eye.x), (int) Math.floor(eye.z), radius + 1);
        v.reveal = FloodCaster.compute(grid, eye.x, eye.y, eye.z, look.x, look.y, look.z,
                radius, LoadGovernor.nodeCap(), cfg.shellDepth, predictFor(v, cfg));
        v.overlay = null;
        v.lastComputeTick = tick;
        v.dirty = false;
    }

    private static void applyResult(Result r) {
        PlayerView v = r.view;
        if (r.generation != v.generation) return;
        v.inFlight = false;
        if (r.map == null || !v.active() || VIEWS.get(v.uuid) != v) return;
        computeCount++;
        lastComputeNanos = r.nanos;
        RevealMap current = v.reveal;
        RevealMap overlay = v.overlay;
        RevealMap next = overlay != null ? RevealMap.merge(r.map, overlay) : r.map;
        // sticky reveal: what you just walked past stays loaded until you are stickyRevealRadius away
        // (re-hiding it right away only makes the client rebuild sections = render lag)
        if (current != null && GuardianConfig.get().stickyRevealRadius > 0) {
            // flying fast (elytra): keep a longer trail, re-hiding what you just flew past is pure render churn
            double speed = Math.sqrt(v.velX * v.velX + v.velY * v.velY + v.velZ * v.velZ);
            double sticky = Math.min(160, GuardianConfig.get().stickyRevealRadius + speed * 60);
            RevealMap keep = current.sectionsWithin(next.originX, next.originY, next.originZ, sticky);
            if (keep.sectionCount() > 0) next = RevealMap.merge(next, keep);
        }
        v.reveal = next;
        if (current == null) return;
        ServerLevel level = level(v.player.getWorld());
        Long2ObjectOpenHashMap<ShortArrayList> cand;
        if (r.old != null && r.candidates != null) {
            cand = r.candidates;
            if (overlay != null) {
                cand = new Long2ObjectOpenHashMap<>(cand);
                cand.putAll(diffCandidates(v, current, next, null, overlay.sectionKeys()));
            }
        } else {
            cand = diffCandidates(v, current, next, null, null);
        }
        applyDiff(v, level, current, next, cand, false);
    }

    // ------------------------------------------------------------------ instant reveal (same tick)

    private static void instantReveal(PlayerView v, ServerLevel level, GuardianConfig cfg) {
        RevealMap current = v.reveal;
        if (current == null) {
            v.pendingOpen.clear();
            return;
        }
        ServerPlayer sp = v.handle();
        Vec3 eye = sp.getEyePosition();
        IntArrayList seeds = new IntArrayList();
        long sx = 0, sy = 0, sz = 0;
        Long packed;
        int budget = 4096;
        while ((packed = v.pendingOpen.poll()) != null && budget-- > 0) {
            int x = BlockPos.getX(packed), y = BlockPos.getY(packed), z = BlockPos.getZ(packed);
            double dx = x + 0.5 - eye.x, dy = y + 0.5 - eye.y, dz = z + 0.5 - eye.z;
            if (dx * dx + dy * dy + dz * dz > 4.0 * cfg.instantRevealRadius * cfg.instantRevealRadius) continue;
            seeds.add(x);
            seeds.add(y);
            seeds.add(z);
            sx += x;
            sy += y;
            sz += z;
        }
        if (seeds.isEmpty()) return;
        int n = seeds.size() / 3;
        Vec3 look = sp.getLookAngle();
        RevealMap patch = FloodCaster.computeLocal(BlockReader.live(level), seeds, (int) (sx / n), (int) (sy / n), (int) (sz / n),
                cfg.instantRevealRadius, 60_000, cfg.shellDepth, eye.x, eye.y, eye.z, look.x, look.y, look.z,
                predictFor(v, cfg));
        if (patch.sectionCount() == 0) return;
        RevealMap next = RevealMap.merge(current, patch);
        v.reveal = next;
        v.overlay = v.overlay == null ? patch : RevealMap.merge(v.overlay, patch);
        instantPatches++;
        applyDiff(v, level, current, next, diffCandidates(v, current, next, null, patch.sectionKeys()));
    }

    // ------------------------------------------------------------------ spectate mirror

    /** Staff watching a target in POV mode: their client gets exactly what the target's client gets. */
    private static void mirrorTick(PlayerView v, ServerLevel level, GuardianConfig cfg) {
        PlayerView m = v.effective();
        v.pendingOpen.clear();
        v.aboveGround = m.aboveGround;
        RevealMap target = m.reveal;
        RevealMap old = v.reveal;
        if (target != null && target != old) {
            v.reveal = target;
            if (old != null) applyDiff(v, level, old, target, diffCandidates(v, old, target, null, null), false);
        }
        if (!v.updateQueue.isEmpty()) drainUpdates(v, level, cfg.maxSectionUpdatesPerTick * 2);
    }

    /** Send these exact cells again as this player's client should see them now (honeypot spawn / removal). */
    public static void resendCells(PlayerView v, ServerLevel level, it.unimi.dsi.fastutil.longs.LongCollection cells) {
        if (v == null || v.player == null) return;
        BlockReader live = BlockReader.live(level);
        Long2ObjectOpenHashMap<Short2ObjectOpenHashMap<BlockState>> bySection = new Long2ObjectOpenHashMap<>();
        LongIterator it = cells.iterator();
        while (it.hasNext()) {
            long pos = it.nextLong();
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            if (!v.sentChunks.contains(ChunkPos.asLong(x >> 4, z >> 4))) continue;
            BlockState real = live.get(x, y, z);
            if (real == null) continue;
            BlockState view = Visibility.viewState(v, v.reveal, live, x, y, z, real);
            bySection.computeIfAbsent(SectionPos.asLong(x >> 4, y >> 4, z >> 4), k -> new Short2ObjectOpenHashMap<>())
                    .put((short) (((x & 15) << 8) | ((z & 15) << 4) | (y & 15)), view);
        }
        for (var e : bySection.long2ObjectEntrySet()) {
            long k = e.getLongKey();
            PacketInterceptor.sendTrusted(v, new ClientboundSectionBlocksUpdatePacket(
                    SectionPos.of(SectionPos.x(k), SectionPos.y(k), SectionPos.z(k)), e.getValue()));
        }
    }

    // ------------------------------------------------------------------ collision guard (same tick)

    /**
     * Fake rock is only safe where you can't touch it. Every tick, the cells your hitbox (and your vehicle) sweeps
     * through over the next collisionLookaheadTicks are checked: where the client would collide with something that
     * isn't really there (or fall through fake air), the real block is sent right now. Only collision-relevant cells
     * are touched (a hidden ore stays disguised as stone: same collision), and the sweep stops at the first real wall
     * so walking into a wall can't probe the cave behind it.
     */
    private static void collisionGuard(PlayerView v, ServerLevel level, GuardianConfig cfg, Player player) {
        RevealMap current = v.reveal;
        if (current == null) return;
        ServerPlayer sp = v.handle();
        net.minecraft.world.entity.Entity root = sp.getRootVehicle();
        AABB box = sp.getBoundingBox();
        if (root != sp) box = box.minmax(root.getBoundingBox());
        double vx = v.velX, vy = v.velY, vz = v.velZ;
        double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (speed > 6.0) { // teleport, not movement
            vx = vy = vz = 0;
            speed = 0;
        }
        int ticks = cfg.collisionLookaheadTicks;
        int steps = speed < 1.0e-3 || ticks == 0 ? 0 : (int) Math.min(80, Math.ceil(speed * ticks / 0.5));
        double margin = cfg.collisionMargin;
        BlockReader live = BlockReader.live(level);
        CollisionContext context = CollisionContext.of(sp);
        LongOpenHashSet seen = new LongOpenHashSet();
        RevealMap patch = null;
        Long2ObjectOpenHashMap<ShortArrayList> cand = null;

        for (int s = 0; s <= steps; s++) {
            double t = steps == 0 ? 0 : (double) s * ticks / steps;
            AABB body = box.move(vx * t, vy * t, vz * t);
            if (s > 0 && hitsRealWall(live, body)) break;
            AABB b = body.inflate(margin);
            int x0 = (int) Math.floor(b.minX), x1 = (int) Math.floor(b.maxX - 1.0e-7);
            int y0 = Math.max(level.getMinY(), (int) Math.floor(b.minY)), y1 = Math.min(level.getMaxY(), (int) Math.floor(b.maxY - 1.0e-7));
            int z0 = (int) Math.floor(b.minZ), z1 = (int) Math.floor(b.maxZ - 1.0e-7);
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    for (int y = y0; y <= y1; y++) {
                        if (!seen.add(BlockPos.asLong(x, y, z))) continue;
                        if (current.depth(x, y, z) >= 0) continue; // already real
                        BlockState real = live.get(x, y, z);
                        if (real == null) continue;
                        BlockState fake = Visibility.viewState(v, current, live, x, y, z, real);
                        if (fake == real) continue;
                        boolean realSolid = real.blocksMotion();
                        if (realSolid && BlockRules.isHideable(real)) continue; // never uncover an ore for this
                        if (!collisionDiffers(real, fake, level, new BlockPos(x, y, z), context)) continue;
                        if (patch == null) {
                            patch = new RevealMap();
                            cand = new Long2ObjectOpenHashMap<>();
                        }
                        patch.put(x, y, z, BlockRules.isPassable(real) ? 0 : 1);
                        cand.computeIfAbsent(SectionPos.asLong(x >> 4, y >> 4, z >> 4), k -> new ShortArrayList())
                                .add((short) RevealMap.localIndex(x, y, z));
                    }
                }
            }
        }

        if (patch != null) {
            RevealMap next = RevealMap.merge(current, patch);
            v.reveal = next;
            v.overlay = v.overlay == null ? patch : RevealMap.merge(v.overlay, patch);
            collisionReveals++;
            applyDiff(v, level, current, next, cand, true);
        }

        if (cfg.stuckRecovery && root == sp) stuckRecovery(v, level, cfg, player, box, live);
    }

    static boolean collisionDiffers(BlockState real, BlockState displayed, BlockGetter level, BlockPos pos, CollisionContext context) {
        var realShape = real.getCollisionShape(level, pos, context);
        var displayedShape = displayed.getCollisionShape(level, pos, context);
        return realShape != displayedShape && Shapes.joinIsNotEmpty(realShape, displayedShape, BooleanOp.NOT_SAME);
    }

    /** Does this box overlap a block that really blocks movement. */
    private static boolean hitsRealWall(BlockReader live, AABB b) {
        int x0 = (int) Math.floor(b.minX), x1 = (int) Math.floor(b.maxX - 1.0e-7);
        int y0 = (int) Math.floor(b.minY), y1 = (int) Math.floor(b.maxY - 1.0e-7);
        int z0 = (int) Math.floor(b.minZ), z1 = (int) Math.floor(b.maxZ - 1.0e-7);
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++)
                for (int y = y0; y <= y1; y++) {
                    BlockState s = live.get(x, y, z);
                    if (s != null && s.blocksMotion()) return true;
                }
        return false;
    }

    /**
     * Pushing a movement key without moving for stuckTicks: the client may hold a stale fake block (lost / reordered
     * update). Re-send exactly what the client should have around the hitbox. Never reveals anything new.
     */
    private static void stuckRecovery(PlayerView v, ServerLevel level, GuardianConfig cfg, Player player, AABB box, BlockReader live) {
        org.bukkit.Input in = player.getCurrentInput();
        boolean pushing = in.isForward() || in.isBackward() || in.isLeft() || in.isRight();
        double h2 = v.velX * v.velX + v.velZ * v.velZ;
        if (!pushing || h2 > 1.0e-4) {
            v.stuckTicks = 0;
            return;
        }
        if (++v.stuckTicks < cfg.stuckTicks || tick - v.lastStuckFix < 20) return;
        v.stuckTicks = 0;
        v.lastStuckFix = tick;
        RevealMap map = v.reveal;
        AABB b = box.inflate(1.0);
        int x0 = (int) Math.floor(b.minX), x1 = (int) Math.floor(b.maxX - 1.0e-7);
        int y0 = Math.max(level.getMinY(), (int) Math.floor(b.minY)), y1 = Math.min(level.getMaxY(), (int) Math.floor(b.maxY - 1.0e-7));
        int z0 = (int) Math.floor(b.minZ), z1 = (int) Math.floor(b.maxZ - 1.0e-7);
        int sent = 0;
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++)
                for (int y = y0; y <= y1; y++) {
                    if (!v.sentChunks.contains(ChunkPos.asLong(x >> 4, z >> 4))) continue;
                    BlockState real = live.get(x, y, z);
                    if (real == null) continue;
                    BlockState view = Visibility.viewState(v, map, live, x, y, z, real);
                    PacketInterceptor.sendTrusted(v, new ClientboundBlockUpdatePacket(new BlockPos(x, y, z), view));
                    sent++;
                }
        if (sent > 0) stuckFixes++;
    }

    public static boolean isAboveGround(ServerLevel level, double x, double eyeY, double z, GuardianConfig cfg) {
        return isAboveGround(level, x, eyeY, z, cfg, true, 0);
    }

    /**
     * "Ground" is the highest ground around you (7x7), not the floor under your feet: at the bottom of a shaft or a
     * ravine the floor is right below you, but you are underground. Hysteresis (+-hyst blocks) stops it flipping
     * while you hover at the line.
     */
    public static boolean isAboveGround(ServerLevel level, double x, double eyeY, double z, GuardianConfig cfg,
                                        boolean wasAbove, double hyst) {
        BlockReader r = BlockReader.live(level);
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        int top = BlockReader.UNKNOWN;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int t = r.surfaceTop(bx + dx, bz + dz);
                if (t != BlockReader.UNKNOWN && (top == BlockReader.UNKNOWN || t > top)) top = t;
            }
        }
        if (top == BlockReader.UNKNOWN) return true;
        double line = top - cfg.undergroundDepth;
        return wasAbove ? eyeY >= line - hyst : eyeY >= line + hyst;
    }

    /**
     * Biomes with an open flat surface: oceans, flat grass and desert (plus their beaches). The fake-rock ceiling is
     * visible from those surfaces and there is nothing to hide under a flat horizon, so these players get real blocks.
     */
    private static final Set<String> OPEN_TERRAIN_BIOMES = Set.of(
            "ocean", "deep_ocean", "warm_ocean", "lukewarm_ocean", "deep_lukewarm_ocean",
            "cold_ocean", "deep_cold_ocean", "frozen_ocean", "deep_frozen_ocean",
            "plains", "sunflower_plains", "snowy_plains", "meadow",
            "desert", "beach", "snowy_beach");

    /**
     * Standing in the open on flat terrain: the biome is one of OPEN_TERRAIN_BIOMES and the eyes are above the ground
     * of the player's own column. surfaceTop is the first free block over whatever is highest in that column, so a
     * cave, a shaft or a roofed base drops the flag automatically; standing on the ground puts the eye ~1.6 above it.
     * `wasOpen` gives the rule hysteresis: every toggle rebuilds every chunk this client has, so a jump at the
     * boundary must not flip it.
     */
    static boolean isOpenFlatTerrain(Player player, ServerLevel level, boolean wasOpen) {
        if (player.getGameMode() == GameMode.SPECTATOR) return false;
        int bx = player.getLocation().getBlockX();
        int by = Math.max(level.getMinY(), Math.min(level.getMaxY(), player.getLocation().getBlockY()));
        int bz = player.getLocation().getBlockZ();
        String biome = player.getWorld().getBiome(bx, by, bz).getKey().getKey();
        if (!OPEN_TERRAIN_BIOMES.contains(biome)) return false;
        int top = BlockReader.live(level).surfaceTop(bx, bz);
        if (top == BlockReader.UNKNOWN) return false;
        double eye = player.getEyeLocation().getY();
        return wasOpen ? eye >= top - 0.5 : eye >= top + 1.0;
    }

    // ------------------------------------------------------------------ piston doors

    /**
     * A piston starts moving. Viewers near it get an exact recompute next tick (the moving blocks count as solid,
     * so a closing door hides the base as the animation starts); the async pass that follows catches the finished
     * animation. Redstone clocks are rate limited per player so a door pulsing every tick cannot flood the main
     * thread with full-radius recomputes.
     */
    public static void pistonMoved(ServerLevel level, int x, int y, int z) {
        GuardianConfig cfg = GuardianConfig.get();
        if (!cfg.pistonInstantUpdate) return;
        UUID worldId = level.getWorld().getUID();
        double r = Math.min(cfg.floodRadius + 4, cfg.pistonInstantRadius);
        long due = tick + 1;
        for (PlayerView v : VIEWS.values()) {
            if (!v.active() || !worldId.equals(v.worldId) || v.reveal == null) continue;
            double dx = v.lastX - x, dy = v.lastY - y, dz = v.lastZ - z;
            if (dx * dx + dy * dy + dz * dz > r * r) continue;
            v.blockEpoch++; // anti-ESP re-checks players behind the door right away
            if (v.lastPistonSyncTick >= 0 && tick - v.lastPistonSyncTick < cfg.pistonSyncMinTicks) {
                v.dirty = true; // rate limited: the async pass still catches up within recomputeMinTicks
                continue;
            }
            if (v.pistonSyncA < 0 || v.pistonSyncA > due) {
                v.pistonSyncA = due;
                v.dirty = true; // the async pass follows the sync and catches the finished animation
            }
        }
    }

    private static boolean dueForPistonSync(PlayerView v) {
        if (v.pistonSyncA >= 0 && tick >= v.pistonSyncA) {
            v.pistonSyncA = -1;
            return true;
        }
        return false;
    }

    /** Exact visibility right now on the server thread; any in-flight async result is discarded as stale. */
    private static void syncRecompute(PlayerView v, ServerLevel level, GuardianConfig cfg) {
        RevealMap current = v.reveal;
        if (current == null) return;
        ServerPlayer sp = v.handle();
        Vec3 eye = sp.getEyePosition();
        Vec3 look = sp.getLookAngle();
        int radius = LoadGovernor.floodRadius();
        double dx = eye.x - current.originX, dz = eye.z - current.originZ;
        int extra = (int) Math.ceil(Math.sqrt(dx * dx + dz * dz)) + Math.max(0, cfg.floodRadius - radius);
        ChunkGrid grid = ChunkGrid.capture(level, (int) Math.floor(eye.x), (int) Math.floor(eye.z),
                Math.min(radius + 1 + extra, cfg.floodRadius * 2 + 2));
        RevealMap next = FloodCaster.compute(grid, eye.x, eye.y, eye.z, look.x, look.y, look.z,
                radius, LoadGovernor.nodeCap(), cfg.shellDepth, predictFor(v, cfg));
        v.generation++;      // drop the async flood that was computed before the door moved
        v.inFlight = false;
        v.overlay = null;
        v.lastComputeTick = tick;
        v.lastPistonSyncTick = tick;
        v.reveal = next;
        pistonSyncs++;
        applyDiff(v, level, current, next, diffCandidates(v, current, next, grid, null), true);
        v.dirty = true; // animation over: the async pass re-checks without blocking this tick
    }

    // ------------------------------------------------------------------ future generation (explosives)

    /** Something is about to explode: everyone who can see it gets a ball of real blocks around it right now. */
    public static void predictExplosion(ServerLevel level, double cx, double cy, double cz, float power) {
        GuardianConfig cfg = GuardianConfig.get();
        if (!cfg.explosivePrediction || VIEWS.isEmpty()) return;
        int r = Math.min(cfg.explosiveMaxRadius, (int) Math.ceil(power) + cfg.explosiveExtraRadius);
        int bx = (int) Math.floor(cx), by = (int) Math.floor(cy), bz = (int) Math.floor(cz);
        UUID worldId = level.getWorld().getUID();
        for (PlayerView v : VIEWS.values()) {
            RevealMap current = v.reveal;
            if (!v.active() || current == null || !worldId.equals(v.worldId)) continue;
            Vec3 eye = v.handle().getEyePosition();
            double dx = eye.x - cx, dy = eye.y - cy, dz = eye.z - cz;
            boolean near = dx * dx + dy * dy + dz * dz <= 16 * 16;
            if (current.depth(bx, by, bz) < 0 && !near) continue;
            RevealMap patch = new RevealMap();
            for (int x = -r; x <= r; x++) {
                for (int y = -r; y <= r; y++) {
                    int wy = by + y;
                    if (wy < level.getMinY() || wy > level.getMaxY()) continue;
                    for (int z = -r; z <= r; z++) {
                        if (x * x + y * y + z * z > r * r) continue;
                        patch.put(bx + x, wy, bz + z, 2);
                    }
                }
            }
            RevealMap next = RevealMap.merge(current, patch);
            v.reveal = next;
            v.overlay = v.overlay == null ? patch : RevealMap.merge(v.overlay, patch);
            explosionPredictions++;
            applyDiff(v, level, current, next, diffCandidates(v, current, next, null, patch.sectionKeys()));
        }
    }

    // ------------------------------------------------------------------ seed protection (biomes)

    /**
     * True when this chunk is inside the flood-cast radius, i.e. the player can legitimately see its terrain. Used to
     * decide whether biome data may be sent: biome layouts are a seed-cracking oracle, so distant chunks lose theirs.
     */
    public static boolean chunkKnown(PlayerView v, int cx, int cz) {
        RevealMap map = v.reveal;
        if (map == null) return false;
        double dx = (cx << 4) + 8 - map.originX, dz = (cz << 4) + 8 - map.originZ;
        double r = GuardianConfig.get().floodRadius;
        return dx * dx + dz * dz <= r * r;
    }

    /** Any thread: something went wrong for this player, rebuild their world on the next tick. */
    public static void reportError(PlayerView v, Throwable t) {
        if (v == null) return;
        v.recoveryPending = true;
        if (tick - lastErrorLog > 200) {
            lastErrorLog = tick;
            GuardianPlugin.LOGGER.error("Guardian error for {} (recovering)", v.player.getName(), t);
        }
    }

    /** Throw this player's view away and re-send every chunk (spectate mode / mirror switches). Server thread. */
    public static void rebuild(PlayerView v) {
        synchronized (v.computeLock) {
            v.generation++;
            v.inFlight = false;
            v.reveal = null;
            v.overlay = null;
            v.dirty = true;
            v.pendingOpen.clear();
        }
        v.updateQueue.clear();
        if (v.player != null) v.mode = computeMode(v.player);
        scheduleResendAll(v);
    }

    public static void resync(Player p) {
        getOrCreate(p).recoveryPending = true;
    }

    // ------------------------------------------------------------------ growth (kelp, crops...)

    public static boolean isInSight(PlayerView v, ServerLevel level, BlockReader r, BlockPos pos) {
        Vec3 eye = v.handle().getEyePosition();
        double cx = pos.getX() + 0.5, cy = pos.getY() + 0.5, cz = pos.getZ() + 0.5;
        double dx = cx - eye.x, dy = cy - eye.y, dz = cz - eye.z;
        if (dx * dx + dy * dy + dz * dz <= 64) return true;
        return Raycast.isClear(r, eye.x, eye.y, eye.z, cx, cy, cz, pos.asLong());
    }

    private static void resyncGrowth(PlayerView v, ServerLevel level) {
        List<BlockPos> send = new ArrayList<>();
        BlockReader r = BlockReader.live(level);
        synchronized (v.staleGrowth) {
            if (v.staleGrowth.isEmpty()) return;
            int budget = 64;
            LongIterator it = v.staleGrowth.iterator();
            while (it.hasNext() && budget-- > 0) {
                long key = it.nextLong();
                BlockPos pos = BlockPos.of(key);
                if (!v.sentChunks.contains(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4))) {
                    it.remove();
                    continue;
                }
                if (isInSight(v, level, r, pos)) {
                    it.remove();
                    send.add(pos);
                }
            }
        }
        for (BlockPos pos : send) {
            BlockState real = level.getBlockState(pos);
            PacketInterceptor.sendTrusted(v, new ClientboundBlockUpdatePacket(pos,
                    Visibility.viewState(v, v.reveal, r, pos.getX(), pos.getY(), pos.getZ(), real)));
        }
    }

    // ------------------------------------------------------------------ diffs

    static Long2ObjectOpenHashMap<ShortArrayList> diffCandidates(PlayerView v, RevealMap oldMap, RevealMap newMap,
                                                                 ChunkGrid grid, LongSet onlyKeys) {
        Long2ObjectOpenHashMap<ShortArrayList> out = new Long2ObjectOpenHashMap<>();
        LongOpenHashSet keys = new LongOpenHashSet();
        if (onlyKeys != null) {
            keys.addAll(onlyKeys);
        } else {
            for (Long2ObjectMap.Entry<byte[]> e : oldMap.entries()) keys.add(e.getLongKey());
            for (Long2ObjectMap.Entry<byte[]> e : newMap.entries()) keys.add(e.getLongKey());
        }
        for (long key : keys) {
            byte[] a = oldMap.section(key), b = newMap.section(key);
            if (a == b || (a != null && b != null && java.util.Arrays.equals(a, b))) continue;
            int bx = SectionPos.x(key) << 4, by = SectionPos.y(key) << 4, bz = SectionPos.z(key) << 4;
            ShortArrayList list = new ShortArrayList();
            for (int idx = 0; idx < 4096; idx++) {
                byte va = a == null ? 0 : a[idx], vb = b == null ? 0 : b[idx];
                if (va == vb) continue;
                int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
                if (grid != null) {
                    BlockState real = grid.get(bx + lx, by + ly, bz + lz);
                    if (real != null) {
                        BlockState before = Visibility.viewState(v, oldMap, grid, bx + lx, by + ly, bz + lz, real);
                        BlockState after = Visibility.viewState(v, newMap, grid, bx + lx, by + ly, bz + lz, real);
                        if (before == after) continue;
                    }
                }
                list.add((short) idx);
            }
            if (!list.isEmpty() || (a == null) != (b == null)) out.put(key, list);
        }
        return out;
    }

    private static final long LIGHT_KEY_SALT = 0x5A5A5A5A5A5A5A5AL;

    /** Send now (urgent) or queue (throttled); a section never has two batches out of order. */
    private static void emit(PlayerView v, ServerLevel level, long key, List<Packet<?>> packets, boolean urgent) {
        List<Packet<?>> queued = v.updateQueue.remove(key);
        if (queued != null) sendQueued(v, level, queued);
        if (urgent) {
            for (Packet<?> p : packets) PacketInterceptor.sendTrusted(v, p);
        } else {
            v.updateQueue.put(key, packets);
        }
    }

    /** Server tick: send at most maxSectionUpdatesPerTick queued sections (the client rebuilds them smoothly). */
    private static void drainUpdates(PlayerView v, ServerLevel level, int budget) {
        var it = v.updateQueue.entrySet().iterator();
        while (it.hasNext() && budget-- > 0) {
            var e = it.next();
            it.remove();
            long key = e.getKey();
            boolean chunkSent = isLightKey(v, key) || v.sentChunks.contains(ChunkPos.asLong(SectionPos.x(key), SectionPos.z(key)));
            if (!chunkSent) continue; // chunk unloaded meanwhile: the next full send is up to date anyway
            sendQueued(v, level, e.getValue());
        }
    }

    private static void sendQueued(PlayerView v, ServerLevel level, List<Packet<?>> packets) {
        if (packets.getFirst() instanceof ClientboundSectionBlocksUpdatePacket blockUpdates) {
            packets = refreshQueuedBlocks(v, level, blockUpdates);
        }
        for (Packet<?> packet : packets) PacketInterceptor.sendTrusted(v, packet);
    }

    static List<Packet<?>> refreshQueuedBlocks(PlayerView v, ServerLevel level, ClientboundSectionBlocksUpdatePacket queued) {
        BlockReader live = BlockReader.live(level);
        RevealMap map = v.reveal;
        var changes = new Short2ObjectOpenHashMap<BlockState>();
        List<Packet<?>> updates = new ArrayList<>();
        SectionPos[] section = new SectionPos[1];
        queued.runUpdates((pos, previous) -> {
            BlockState real = live.get(pos.getX(), pos.getY(), pos.getZ());
            if (real == null) return;
            if (section[0] == null) section[0] = SectionPos.of(pos);
            BlockState displayed = Visibility.viewState(v, map, live, pos.getX(), pos.getY(), pos.getZ(), real);
            changes.put(SectionPos.sectionRelativePos(pos), displayed);
            if (displayed == real && real.hasBlockEntity()) {
                BlockEntity blockEntity = level.getBlockEntity(pos);
                if (blockEntity != null && blockEntity.getUpdatePacket() instanceof Packet<?> packet) updates.add(packet);
            }
        });
        if (!changes.isEmpty()) updates.addFirst(new ClientboundSectionBlocksUpdatePacket(section[0], changes));
        return updates;
    }

    private static boolean isLightKey(PlayerView v, long key) {
        return v.sentChunks.contains(key ^ LIGHT_KEY_SALT);
    }

    /** A chunk is being re-sent whole: drop queued updates for it (they would be older than the new copy). */
    private static void dropQueued(PlayerView v, int cx, int cz) {
        if (v.updateQueue.isEmpty()) return;
        long light = ChunkPos.asLong(cx, cz) ^ LIGHT_KEY_SALT;
        v.updateQueue.keySet().removeIf(k -> k == light || (SectionPos.x(k) == cx && SectionPos.z(k) == cz));
    }

    private static void applyDiff(PlayerView v, ServerLevel level, RevealMap oldMap, RevealMap newMap,
                                  Long2ObjectOpenHashMap<ShortArrayList> candidates) {
        applyDiff(v, level, oldMap, newMap, candidates, true);
    }

    private static void applyDiff(PlayerView v, ServerLevel level, RevealMap oldMap, RevealMap newMap,
                                  Long2ObjectOpenHashMap<ShortArrayList> candidates, boolean urgent) {
        v.statDiffs++;
        Map<Long, BitSet> lightChanges = new HashMap<>();
        List<Packet<?>> beUpdates = new ArrayList<>();
        List<Object[]> batches = new ArrayList<>(); // {key, packets, distance2}
        double px = v.lastX, py = v.lastY, pz = v.lastZ;
        int rh = GuardianConfig.get().rehideDistance;
        double rehide2 = rh < 0 ? -1 : (double) rh * rh;
        int bottomSection = level.getMinSectionY();
        BlockReader live = BlockReader.live(level);

        for (Long2ObjectMap.Entry<ShortArrayList> entry : candidates.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            int sx = SectionPos.x(key), sy = SectionPos.y(key), sz = SectionPos.z(key);
            long chunkKey = ChunkPos.asLong(sx, sz);
            if (!v.sentChunks.contains(chunkKey) || v.resendPending.contains(chunkKey)) continue;
            LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(sx, sz);
            if (chunk == null) continue;
            int si = sy - bottomSection;
            LevelChunkSection[] arr = chunk.getSections();
            if (si < 0 || si >= arr.length) continue;
            LevelChunkSection section = arr[si];

            Short2ObjectOpenHashMap<BlockState> changes = null;
            beUpdates = new ArrayList<>();
            int bx = sx << 4, by = sy << 4, bz = sz << 4;
            ShortArrayList list = entry.getValue();
            for (int i = 0; i < list.size(); i++) {
                int idx = list.getShort(i) & 0xFFFF;
                int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
                BlockState real = section.getBlockState(lx, ly, lz);
                int x = bx + lx, y = by + ly, z = bz + lz;
                BlockState before = Visibility.viewState(v, oldMap, live, x, y, z, real);
                BlockState after = Visibility.viewState(v, newMap, live, x, y, z, real);
                if (before == after) continue;
                if (before == real && after != real && (urgent ? 32 * 32 : rehide2) >= 0) {
                    // moving on: re-hiding something this client already saw protects nothing (it's known) and makes
                    // walls flicker. Urgent diffs (a piston door closing, a hole being sealed) re-hide within 32 blocks. Later
                    // changes there are still withheld, because the cell counts as hidden again.
                    double ddx = x + 0.5 - px, ddy = y + 0.5 - py, ddz = z + 0.5 - pz;
                    if (ddx * ddx + ddy * ddy + ddz * ddz > (urgent ? 32 * 32 : rehide2)) continue;
                }
                if (before == real && after != real) v.statNearRehideCells++;
                else if (after == real) v.statRevealCells++;
                if (changes == null) changes = new Short2ObjectOpenHashMap<>();
                changes.put((short) ((lx << 8) | (lz << 4) | ly), after);
                if (after == real && real.hasBlockEntity()) {
                    BlockEntity be = chunk.getBlockEntity(new BlockPos(x, y, z));
                    if (be != null) {
                        Packet<?> p = be.getUpdatePacket();
                        if (p != null) beUpdates.add(p);
                    }
                }
            }
            if (changes != null) {
                List<Packet<?>> packets = new ArrayList<>(1 + beUpdates.size());
                packets.add(new ClientboundSectionBlocksUpdatePacket(SectionPos.of(sx, sy, sz), changes));
                packets.addAll(beUpdates);
                double dx = bx + 8 - px, dy = by + 8 - py, dz = bz + 8 - pz;
                batches.add(new Object[]{key, packets, dx * dx + dy * dy + dz * dz});
            }
            if ((oldMap.section(key) != null) != (newMap.section(key) != null)) {
                lightChanges.computeIfAbsent(chunkKey, k -> new BitSet()).set(sy - (bottomSection - 1));
            }
        }

        // nearest sections first, so what you look at updates first
        batches.sort((a, b) -> Double.compare((double) a[2], (double) b[2]));
        for (Object[] b : batches) {
            @SuppressWarnings("unchecked") List<Packet<?>> packets = (List<Packet<?>>) b[1];
            emit(v, level, (long) b[0], packets, urgent);
        }

        if (GuardianConfig.get().hideLight) {
            for (Map.Entry<Long, BitSet> e : lightChanges.entrySet()) {
                ChunkPos cp = new ChunkPos(e.getKey());
                ClientboundLightUpdatePacket pkt = new ClientboundLightUpdatePacket(cp, level.getLightEngine(), e.getValue(), e.getValue());
                ChunkObfuscator.maskLight(v, level, live, pkt.getLightData(), cp.x, cp.z);
                List<Packet<?>> one = new ArrayList<>(1);
                one.add(pkt);
                emit(v, level, e.getKey() ^ LIGHT_KEY_SALT, one, urgent);
            }
        }
    }

    // ------------------------------------------------------------------ full re-sends

    static void scheduleResendAll(PlayerView v) {
        scheduleResendAll(v, true);
    }

    private static void scheduleResendAll(PlayerView v, boolean computeImmediately) {
        v.statResendAll++;
        v.generation++;
        v.inFlight = false;
        v.dirty = true;
        if (computeImmediately && v.active() && v.reveal == null) computeNow(v, level(v.player.getWorld()));
        int pcx = v.player.getLocation().getBlockX() >> 4, pcz = v.player.getLocation().getBlockZ() >> 4;
        v.resendQueue.clear();
        v.resendPending.clear();
        v.updateQueue.clear(); // everything is being re-sent whole
        long[] keys;
        synchronized (v.sentChunks) {
            keys = v.sentChunks.toLongArray();
        }
        List<long[]> withDist = new ArrayList<>(keys.length);
        for (long k : keys) {
            int dx = ChunkPos.getX(k) - pcx, dz = ChunkPos.getZ(k) - pcz;
            withDist.add(new long[]{k, (long) dx * dx + (long) dz * dz});
        }
        withDist.sort((x, y) -> Long.compare(x[1], y[1]));
        for (long[] kd : withDist) {
            v.resendQueue.add(kd[0]);
            v.resendPending.add(kd[0]);
        }
    }

    private static void processResends(List<PlayerView> views, GuardianConfig cfg) {
        if (views.isEmpty()) return;
        int budget = LoadGovernor.chunkResendBudget();
        int index = resendCursor % views.size();
        long deadline = System.nanoTime() + RESEND_TIME_BUDGET_NANOS;
        for (int visited = 0; visited < views.size(); visited++) {
            PlayerView view = views.get(index);
            index = (index + 1) % views.size();
            if (view.resendQueue.isEmpty() || (view.active() && view.effective().reveal == null)) continue;
            budget -= processResends(view, level(view.player.getWorld()), Math.min(cfg.resendChunksPerTick, budget), deadline);
            if (budget == 0 || System.nanoTime() - deadline >= 0) break;
        }
        resendCursor = index;
    }

    private static int processResends(PlayerView v, ServerLevel level, int limit, long deadline) {
        int take = 0;
        BlockReader r = BlockReader.live(level);
        while (take < limit && take < v.resendQueue.size() && (take == 0 || System.nanoTime() - deadline < 0)) {
            long key = v.resendQueue.getLong(take++);
            if (!v.resendPending.remove(key) || !v.sentChunks.contains(key)) continue;
            LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (chunk == null) continue;
            dropQueued(v, ChunkPos.getX(key), ChunkPos.getZ(key));
            PacketInterceptor.sendTrusted(v, ChunkObfuscator.build(v, level, chunk, r));
        }
        v.resendQueue.removeElements(0, take);
        return take;
    }

    public static void requestResendEveryone() {
        resendCountdown = 20;
    }

    /** Config reload / GUI toggle / plugin enable: re-send everything to everyone. */
    public static void resendEveryone() {
        BlockRules.rebuild();
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerView v = getOrCreate(p);
            refresh(v);
            v.reveal = null;
            v.overlay = null;
            scheduleResendAll(v, false);
        }
    }
}
