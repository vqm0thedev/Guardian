package dev.guardian.raycastor.paper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.LoadGovernor;
import dev.guardian.raycastor.paper.engine.PlayerView;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * World pregeneration, so players never wait for terrain generation.
 * <ul>
 *   <li><b>Auto pregen</b>: on startup every world is generated out to autoPregenRadius around its spawn. Progress is
 *       saved to pregen-state.json, so restarts resume and finished worlds are never redone. Already generated
 *       chunks are skipped instantly. Lag-aware: pauses above lagMspt, slower while players are online.</li>
 *   <li><b>Pregen ahead</b>: beyond that, chunks just past each moving player's view distance are generated in
 *       the direction they travel.</li>
 *   <li><b>/guardian pregen &lt;radius&gt;</b>: one-off job; handed to Chunky when Chunky is installed.</li>
 * </ul>
 */
public final class Pregenerator {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Saved progress per world name. */
    private static final class WorldState {
        int radius;
        int next;
        boolean done;
    }

    private static final class Job {
        World world;
        boolean auto;
        int centerCX, centerCZ, total, next;
        int x, z, dx = 0, dz = -1; // spiral walker
        CommandSender owner;
        long startedAt, lastReport, lastSave;
        final AtomicInteger done = new AtomicInteger();

        /** Advance the spiral one step (O(1)); returns chunk coords packed. */
        long step() {
            long out = ((long) (centerCX + x) << 32) | ((centerCZ + z) & 0xFFFFFFFFL);
            if (x == z || (x < 0 && x == -z) || (x > 0 && x == 1 - z)) {
                int t = dx;
                dx = -dz;
                dz = t;
            }
            x += dx;
            z += dz;
            return out;
        }
    }

    private static BukkitTask task;
    private static Job job;
    private static final ArrayDeque<World> autoQueue = new ArrayDeque<>();
    private static final AtomicInteger inFlight = new AtomicInteger();
    private static Map<String, WorldState> state = new LinkedHashMap<>();
    private static Path stateFile;
    private static long tickCount;

    private Pregenerator() {}

    public static boolean chunkyPresent() {
        return Bukkit.getPluginManager().isPluginEnabled("Chunky");
    }

    // ------------------------------------------------------------------ lifecycle

    public static void enable(Path dataFolder) {
        draining = false;
        stateFile = dataFolder.resolve("pregen-state.json");
        loadState();
        GuardianConfig cfg = GuardianConfig.get();
        autoQueue.clear();
        if (cfg.autoPregen && chunkyPresent()) {
            GuardianPlugin.LOGGER.info("Auto pregen skipped: Chunky is installed (two generators at once can overload the server)");
        } else if (cfg.autoPregen) {
            for (World w : Bukkit.getWorlds()) {
                if (!cfg.autoPregenWorlds.isEmpty() && !cfg.autoPregenWorlds.contains(w.getName())) continue;
                WorldState s = state.get(w.getName());
                if (s != null && s.done && s.radius >= cfg.autoPregenRadius) continue;
                autoQueue.add(w);
            }
            if (!autoQueue.isEmpty()) {
                GuardianPlugin.LOGGER.info("Auto pregen: {} world(s) to generate out to {} blocks (resumes after restarts)",
                        autoQueue.size(), cfg.autoPregenRadius);
            }
        }
        task = Bukkit.getScheduler().runTaskTimer(GuardianPlugin.instance(), Pregenerator::tick, 40L, 1L);
    }

    public static void disable() {
        saveProgress();
        if (task != null) task.cancel();
        task = null;
        job = null;
        autoQueue.clear();
    }

    private static boolean draining;

    static boolean readyToStop(boolean idleServer) {
        draining = idleServer && (job == null || job.auto);
        return draining && inFlight.get() == 0;
    }

    // ------------------------------------------------------------------ manual jobs

    public static void start(CommandSender sender, World w, int centerX, int centerZ, int radiusBlocks) {
        saveProgress();
        job = newJob(w, centerX >> 4, centerZ >> 4, radiusBlocks, false, sender, 0);
        sender.sendMessage(Component.text("[Guardian] pregenerating " + job.total + " chunks of " + w.getName()
                + ". /guardian pregen stop to cancel", NamedTextColor.AQUA));
    }

    public static void stop(CommandSender sender) {
        saveProgress();
        boolean wasAuto = job != null && job.auto;
        job = null;
        if (wasAuto) autoQueue.clear(); // stop means stop: auto resumes next restart
        if (sender != null) sender.sendMessage(Component.text("[Guardian] pregeneration stopped", NamedTextColor.YELLOW));
    }

    public static String status() {
        Job j = job;
        if (j == null) return autoQueue.isEmpty() ? "no pregeneration running" : autoQueue.size() + " world(s) waiting for auto pregen";
        return String.format("%s pregen %s: %d/%d chunks (%.1f%%)", j.auto ? "auto" : "manual", j.world.getName(),
                j.done.get(), j.total, j.done.get() * 100.0 / j.total);
    }

    private static Job newJob(World w, int ccx, int ccz, int radiusBlocks, boolean auto, CommandSender owner, int resumeAt) {
        Job j = new Job();
        int r = Math.max(1, radiusBlocks >> 4);
        j.world = w;
        j.auto = auto;
        j.owner = owner;
        j.centerCX = ccx;
        j.centerCZ = ccz;
        j.total = (r * 2 + 1) * (r * 2 + 1);
        j.startedAt = j.lastReport = j.lastSave = System.currentTimeMillis();
        // resume: walk the spiral forward once (O(n))
        for (int i = 0; i < resumeAt && i < j.total; i++) j.step();
        j.next = Math.min(resumeAt, j.total);
        j.done.set(j.next);
        return j;
    }

    // ------------------------------------------------------------------ tick

    private static void tick() {
        if (draining && (job == null || job.auto) && Bukkit.getOnlinePlayers().isEmpty()) return;
        tickCount++;
        GuardianConfig cfg = GuardianConfig.get();
        if (job == null && !autoQueue.isEmpty()) {
            World w = autoQueue.poll();
            WorldState s = state.computeIfAbsent(w.getName(), k -> new WorldState());
            int resume = s.radius == cfg.autoPregenRadius ? s.next : 0;
            s.radius = cfg.autoPregenRadius;
            job = newJob(w, w.getSpawnLocation().getBlockX() >> 4, w.getSpawnLocation().getBlockZ() >> 4,
                    cfg.autoPregenRadius, true, null, resume);
            GuardianPlugin.LOGGER.info("Auto pregen {}: {} chunks{}", w.getName(), job.total,
                    resume > 0 ? " (resuming at " + resume + ")" : "");
        }
        if (tickCount % 20 == 0 && cfg.pregenAhead) ahead(cfg);
        if (job == null || !safeToWork(cfg)) return; // nothing to do / server busy

        Job j = job;
        boolean playersOnline = !Bukkit.getOnlinePlayers().isEmpty();
        if (j.auto && playersOnline && cfg.autoPregenOnlyWhenEmpty) return; // live SMP: wait until it's empty
        int parallel = j.auto && playersOnline ? cfg.autoPregenParallelWithPlayers : cfg.pregenParallel;
        // never World#isChunkGenerated here: on Paper it blocks the main thread on disk I/O (that froze the server).
        // Every chunk is requested async; an existing chunk just loads from disk, which is cheap.
        while (j.next < j.total && inFlight.get() < parallel) {
            long c = j.step();
            j.next++;
            int cx = (int) (c >> 32), cz = (int) c;
            inFlight.incrementAndGet();
            World w = j.world;
            w.getChunkAtAsync(cx, cz, true).whenComplete((chunk, err) -> {
                try {
                    j.done.incrementAndGet();
                    release(w, cx, cz);
                } finally {
                    inFlight.decrementAndGet();
                }
            });
        }

        long now = System.currentTimeMillis();
        int d = j.done.get();
        if (now - j.lastReport > 30_000 || d >= j.total) {
            j.lastReport = now;
            double rate = (d - 0.0) / Math.max(1.0, (now - j.startedAt) / 1000.0);
            String msg = String.format("[Guardian] %s pregen %s %d/%d chunks (%.1f%%)", j.auto ? "auto" : "manual",
                    j.world.getName(), d, j.total, d * 100.0 / j.total);
            GuardianPlugin.LOGGER.info(msg);
            if (j.owner instanceof Player p && p.isOnline()) p.sendMessage(Component.text(msg, NamedTextColor.GRAY));
        }
        if (j.auto && now - j.lastSave > 30_000) {
            j.lastSave = now;
            saveProgress();
        }
        if (d >= j.total && inFlight.get() == 0) {
            if (j.auto) {
                WorldState s = state.computeIfAbsent(j.world.getName(), k -> new WorldState());
                s.done = true;
                s.next = j.total;
                saveState();
                GuardianPlugin.LOGGER.info("Auto pregen {} finished", j.world.getName());
            } else if (j.owner != null) {
                j.owner.sendMessage(Component.text("[Guardian] pregeneration finished", NamedTextColor.GREEN));
            }
            job = null;
        }
    }

    /** Pregen ahead: generate a few chunks past each moving player's view distance, in their direction. */
    private static void ahead(GuardianConfig cfg) {
        if (!safeToWork(cfg) || inFlight.get() > cfg.pregenParallel) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerView v = GuardianManager.get(p);
            if (v == null) continue;
            double vx = v.velX, vz = v.velZ;
            double speed = Math.sqrt(vx * vx + vz * vz);
            if (speed < 0.05) continue; // standing still: nothing new will be needed
            int vd = p.getViewDistance();
            int pcx = p.getLocation().getBlockX() >> 4, pcz = p.getLocation().getBlockZ() >> 4;
            double nx = vx / speed, nz = vz / speed;
            int budget = 2;
            World w = p.getWorld();
            for (int dist = vd + 1; dist <= vd + cfg.pregenAheadChunks && budget > 0; dist++) {
                for (int side = -dist / 2; side <= dist / 2 && budget > 0; side++) {
                    int cx = pcx + (int) Math.round(nx * dist - nz * side);
                    int cz = pcz + (int) Math.round(nz * dist + nx * side);
                    if (w.isChunkLoaded(cx, cz)) continue; // instant check (isChunkGenerated would block on disk)
                    budget--;
                    inFlight.incrementAndGet();
                    final int fx = cx, fz = cz;
                    w.getChunkAtAsync(cx, cz, true).whenComplete((c, e) -> {
                        try {
                            release(w, fx, fz);
                        } finally {
                            inFlight.decrementAndGet();
                        }
                    });
                }
            }
        }
    }

    /** Only work when the server has room: low MSPT and enough free heap. */
    private static long lastTickNanos;

    private static boolean safeToWork(GuardianConfig cfg) {
        long now = System.nanoTime();
        long gap = lastTickNanos == 0 ? 50_000_000L : now - lastTickNanos;
        lastTickNanos = now;
        if (gap > 70_000_000L) return false; // the last tick was slow: back off right now, not after the average catches up
        if (LoadGovernor.mspt() > cfg.pregenMaxMspt) return false;
        Runtime rt = Runtime.getRuntime();
        double used = (rt.totalMemory() - rt.freeMemory()) / (double) rt.maxMemory();
        return used < cfg.pregenMaxHeapUsage;
    }

    /** Generated: let it go right away instead of keeping it in memory (on the main thread, as Paper requires). */
    private static void release(World w, int cx, int cz) {
        if (GuardianPlugin.instance() == null) return;
        Bukkit.getScheduler().runTask(GuardianPlugin.instance(), () -> {
            if (w.isChunkLoaded(cx, cz) && w.getPlayers().stream().noneMatch(p ->
                    Math.abs((p.getLocation().getBlockX() >> 4) - cx) <= p.getViewDistance() + 1
                            && Math.abs((p.getLocation().getBlockZ() >> 4) - cz) <= p.getViewDistance() + 1)) {
                w.unloadChunkRequest(cx, cz);
            }
        });
    }

    // ------------------------------------------------------------------ persistence

    private static void saveProgress() {
        Job j = job;
        if (j != null && j.auto) {
            WorldState s = state.computeIfAbsent(j.world.getName(), k -> new WorldState());
            s.next = Math.max(0, j.next - inFlight.get());
            saveState();
        }
    }

    private static void loadState() {
        try {
            if (stateFile != null && Files.exists(stateFile)) {
                Map<String, WorldState> read = GSON.fromJson(Files.readString(stateFile), new TypeToken<LinkedHashMap<String, WorldState>>() {}.getType());
                if (read != null) state = read;
            }
        } catch (IOException | RuntimeException e) {
            GuardianPlugin.LOGGER.warn("pregen-state.json unreadable, starting pregen progress over");
            state = new LinkedHashMap<>();
        }
    }

    private static void saveState() {
        if (stateFile == null) return;
        try {
            Path tmp = stateFile.resolveSibling("pregen-state.json.tmp");
            Files.writeString(tmp, GSON.toJson(state));
            Files.move(tmp, stateFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            GuardianPlugin.LOGGER.warn("Could not save pregen progress");
        }
    }
}
