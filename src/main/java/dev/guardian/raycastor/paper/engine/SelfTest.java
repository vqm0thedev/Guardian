package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * /guardian selftest: runs Guardian against virtual players (no client, no connection) and renders what their
 * client would receive. For each scenario it builds the exact chunk sections Guardian would send
 * ({@link ChunkObfuscator#buildSections}), ray-traces them into images next to the real world (normal view and an
 * x-ray view that only draws ores / containers), measures timings, counts leaks and checks anti-ESP between two
 * virtual players. Results go to plugins/GuardianRaycastor/selftest/.
 */
public final class SelfTest {
    private SelfTest() {}

    private static volatile boolean running;

    public static boolean isRunning() {
        return running;
    }

    private static final int W = 480, H = 270;
    private static final int LOAD_RADIUS = 9;     // chunks loaded around each test spot
    private static final int RENDER_CHUNKS = 7;   // client chunks built around the body

    private record Spot(String name, String about, World world, Vec3 body, float yaw, float pitch,
                        Vec3 camera, float camYaw, float camPitch) {}

    private interface Src {
        BlockState get(int x, int y, int z);
    }

    // ------------------------------------------------------------------ entry (server thread)

    public static void run(CommandSender sender, Player near) {
        if (running) {
            sender.sendMessage(Component.text("[Guardian] a self-test is already running", NamedTextColor.YELLOW));
            return;
        }
        running = true;
        World over = near != null ? near.getWorld() : Bukkit.getWorlds().get(0);
        org.bukkit.Location base = near != null ? near.getLocation() : over.getSpawnLocation();
        List<World> worlds = new ArrayList<>();
        List<int[]> centers = new ArrayList<>();
        worlds.add(over);
        centers.add(new int[]{base.getBlockX(), base.getBlockZ()});
        World nether = Bukkit.getWorlds().stream().filter(w -> w.getEnvironment() == World.Environment.NETHER).findFirst().orElse(null);
        if (nether != null && nether != over) {
            worlds.add(nether);
            centers.add(new int[]{0, 0});
        }
        sender.sendMessage(Component.text("[Guardian] self-test: loading test areas...", NamedTextColor.AQUA));

        List<CompletableFuture<?>> loads = new ArrayList<>();
        List<long[]> tickets = new ArrayList<>(); // {worldIndex, cx, cz}
        for (int i = 0; i < worlds.size(); i++) {
            World w = worlds.get(i);
            int ccx = centers.get(i)[0] >> 4, ccz = centers.get(i)[1] >> 4;
            for (int dx = -LOAD_RADIUS; dx <= LOAD_RADIUS; dx++) {
                for (int dz = -LOAD_RADIUS; dz <= LOAD_RADIUS; dz++) {
                    int cx = ccx + dx, cz = ccz + dz;
                    final int wi = i;
                    loads.add(w.getChunkAtAsync(cx, cz, true).thenAccept(c -> {
                        w.addPluginChunkTicket(cx, cz, GuardianPlugin.instance());
                        synchronized (tickets) {
                            tickets.add(new long[]{wi, cx, cz});
                        }
                    }));
                }
            }
        }
        CompletableFuture.allOf(loads.toArray(new CompletableFuture[0])).whenComplete((ok, err) ->
                Bukkit.getScheduler().runTaskAsynchronously(GuardianPlugin.instance(), () -> {
                    List<String> report = new ArrayList<>();
                    try {
                        report = suite(worlds, centers);
                    } catch (Throwable t) {
                        GuardianPlugin.LOGGER.error("Self-test failed", t);
                        report.add("FAILED: " + t);
                    }
                    List<String> out = report;
                    Bukkit.getScheduler().runTask(GuardianPlugin.instance(), () -> {
                        for (long[] t : tickets) worlds.get((int) t[0]).removePluginChunkTicket((int) t[1], (int) t[2], GuardianPlugin.instance());
                        for (String line : out) {
                            GuardianPlugin.LOGGER.info("[selftest] {}", line);
                            if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
                                sender.sendMessage(Component.text(line, line.startsWith("FAIL") || line.contains("LEAK") ? NamedTextColor.RED : NamedTextColor.GRAY));
                            }
                        }
                        running = false;
                    });
                }));
    }

    // ------------------------------------------------------------------ suite (async)

    private static List<String> suite(List<World> worlds, List<int[]> centers) throws Exception {
        List<String> report = new ArrayList<>();
        Path dir = GuardianPlugin.instance().getDataFolder().toPath().resolve("selftest");
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        GuardianConfig cfg = GuardianConfig.get();

        World over = worlds.get(0);
        ServerLevel ol = GuardianManager.level(over);
        BlockReader r = ChunkGrid.capture(ol, centers.get(0)[0], centers.get(0)[1], LOAD_RADIUS * 16);
        int bx = centers.get(0)[0], bz = centers.get(0)[1];
        int top = r.surfaceTop(bx, bz);
        if (top == BlockReader.UNKNOWN) top = ol.getSeaLevel();

        List<Spot> spots = new ArrayList<>();
        Vec3 surfaceEye = new Vec3(bx + 0.5, top + 1.62 + 4, bz + 0.5);
        float surfYaw = bestYaw(r, surfaceEye, 60);
        spots.add(new Spot("surface", "standing on the surface, looking around", over, surfaceEye, surfYaw, 20f, null, 0, 0));

        Vec3 fwd = dir(surfYaw, 0);
        Vec3 cam = new Vec3(surfaceEye.x + fwd.x * 6, top - 24, surfaceEye.z + fwd.z * 6);
        spots.add(new Spot("freecam", "body on the surface, freecam camera 24 blocks underground", over, surfaceEye, surfYaw, 20f,
                cam, surfYaw, 5f));

        Vec3 cave = findCave(r, bx, bz, Math.max(ol.getMinY() + 6, 0), top - 14, 40);
        if (cave != null) spots.add(new Spot("cave", "in a cave above Y 0", over, cave, bestYaw(r, cave, 40), 0f, null, 0, 0));
        else report.add("note: no cave above Y 0 found near the test spot");
        Vec3 deep = findCave(r, bx, bz, ol.getMinY() + 6, -6, 40);
        if (deep != null) spots.add(new Spot("deep", "in a cave below Y 0", over, deep, bestYaw(r, deep, 40), 0f, null, 0, 0));
        else report.add("note: no cave below Y 0 found near the test spot");

        if (worlds.size() > 1) {
            World nw = worlds.get(1);
            ServerLevel nl = GuardianManager.level(nw);
            BlockReader nr = ChunkGrid.capture(nl, 0, 0, LOAD_RADIUS * 16);
            Vec3 n = findCave(nr, 0, 0, 34, 110, 70);
            if (n != null) spots.add(new Spot("nether", "in the nether", nw, n, bestYaw(nr, n, 48), 0f, null, 0, 0));
        }

        report.add("=== Guardian self-test " + stamp + " ===");
        verifyOcclusion();
        report.add("PASS: sealed 3×5 walls, F5 clipping, doorways, confirmed cover, and collision shapes");
        for (Spot s : spots) report.addAll(runSpot(s, dir, stamp, cfg));

        // anti-ESP between two virtual players: one on the surface, one in the cave
        if (cave != null) {
            BlockReader rr = ChunkGrid.capture(ol, bx, bz, LOAD_RADIUS * 16);
            boolean seen = canSee(rr, surfaceEye, cave);
            report.add("anti-ESP: surface player -> cave player: " + (seen ? "VISIBLE (line of sight exists)" : "hidden (no line of sight) OK"));
            boolean seen2 = canSee(rr, cave, surfaceEye);
            report.add("anti-ESP: cave player -> surface player: " + (seen2 ? "VISIBLE (line of sight exists)" : "hidden (no line of sight) OK"));
        }

        report.addAll(raycastBench(ol, surfaceEye));
        report.add("images: " + dir.toAbsolutePath());
        Files.write(dir.resolve(stamp + "-report.txt"), report);
        return report;
    }

    private static List<String> runSpot(Spot s, Path dir, String stamp, GuardianConfig cfg) throws Exception {
        List<String> out = new ArrayList<>();
        ServerLevel level = GuardianManager.level(s.world);
        String dim = s.world.getKey().toString();
        WorldMode mode = cfg.fullHideDimensions.contains(dim) ? (cfg.netherHiding ? WorldMode.FULL_HIDE : WorldMode.GENERIC)
                : cfg.splitDimensions.contains(dim) ? WorldMode.SPLIT
                : cfg.endDimensions.contains(dim) ? WorldMode.END : WorldMode.GENERIC;
        PlayerView v = new PlayerView(UUID.randomUUID(), mode);
        Vec3 eye = s.body;
        int ex = (int) Math.floor(eye.x), ez = (int) Math.floor(eye.z);
        ChunkGrid grid = ChunkGrid.capture(level, ex, ez, LOAD_RADIUS * 16);
        v.aboveGround = mode == WorldMode.SPLIT && cfg.undergroundSeparation && cfg.surfaceHiding
                && GuardianManager.isAboveGround(level, eye.x, eye.y, eye.z, cfg);
        Vec3 look = dir(s.yaw, s.pitch);

        // flood-cast, best of 3 (with open-sky skipping), then once the old way to prove both give the same view
        long best = Long.MAX_VALUE;
        RevealMap map = null;
        for (int i = 0; i < 3; i++) {
            long t0 = System.nanoTime();
            map = FloodCaster.compute(grid.copy(), eye.x, eye.y, eye.z, look.x, look.y, look.z,
                    cfg.floodRadius, cfg.floodNodeCap, cfg.shellDepth, predict(v, cfg, GuardianManager.skyMinY(v, cfg)));
            best = Math.min(best, System.nanoTime() - t0);
        }
        long t1 = System.nanoTime();
        RevealMap full = FloodCaster.compute(grid.copy(), eye.x, eye.y, eye.z, look.x, look.y, look.z,
                cfg.floodRadius, cfg.floodNodeCap, cfg.shellDepth, predict(v, cfg, FloodCaster.Predict.NO_SKY));
        long fullNanos = System.nanoTime() - t1;
        int viewDiffs = 0;
        int[] diffKinds = new int[4];
        List<String> diffSamples = new ArrayList<>();
        {
            ChunkGrid g = grid.copy();
            it.unimi.dsi.fastutil.longs.LongOpenHashSet keys = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            for (var e : map.entries()) keys.add(e.getLongKey());
            for (var e : full.entries()) keys.add(e.getLongKey());
            for (long k : keys) {
                int sx = net.minecraft.core.SectionPos.x(k) << 4, sy = net.minecraft.core.SectionPos.y(k) << 4, sz = net.minecraft.core.SectionPos.z(k) << 4;
                for (int idx = 0; idx < 4096; idx++) {
                    int x = sx + (idx & 15), z = sz + ((idx >> 4) & 15), y = sy + (idx >> 8);
                    BlockState real = g.get(x, y, z);
                    if (real == null) continue;
                    BlockState a = Visibility.viewState(v, map, g, x, y, z, real), b = Visibility.viewState(v, full, g, x, y, z, real);
                    if (a != b) {
                        viewDiffs++;
                        boolean inCube = Math.abs(x - (int) Math.floor(eye.x)) <= cfg.floodRadius && Math.abs(y - (int) Math.floor(eye.y)) <= cfg.floodRadius
                                && Math.abs(z - (int) Math.floor(eye.z)) <= cfg.floodRadius;
                        int kind = (a == real ? 0 : 2) + (inCube ? 0 : 1); // 0: skip shows more in cube, 1: more outside, 2: skip hides in cube, 3: hides outside
                        diffKinds[kind]++;
                        if (diffSamples.size() < 6 && kind == 2) diffSamples.add(x + " " + y + " " + z + " real=" + real.getBlock().getDescriptionId()
                                + " skipDepth=" + map.depth(x, y, z) + " fullDepth=" + full.depth(x, y, z) + " top=" + g.columnTop(x, z));
                    }
                }
            }
        }
        v.reveal = map;

        // the client's world: exactly the sections Guardian would send
        Map<Long, LevelChunkSection[]> client = new HashMap<>();
        int ccx = ex >> 4, ccz = ez >> 4, chunks = 0;
        long tObf = 0;
        for (int dx = -RENDER_CHUNKS; dx <= RENDER_CHUNKS; dx++) {
            for (int dz = -RENDER_CHUNKS; dz <= RENDER_CHUNKS; dz++) {
                LevelChunk c = grid.chunkAt(ccx + dx, ccz + dz);
                if (c == null) continue;
                long t0 = System.nanoTime();
                LevelChunkSection[] secs = ChunkObfuscator.buildSections(v, level, grid.copy(), c);
                tObf += System.nanoTime() - t0;
                client.put(net.minecraft.world.level.ChunkPos.asLong(ccx + dx, ccz + dz), secs);
                chunks++;
            }
        }
        int minSection = level.getMinSectionY();
        ChunkGrid realGrid = grid.copy();
        Src real = realGrid::get;
        Src fake = (x, y, z) -> {
            LevelChunkSection[] secs = client.get(net.minecraft.world.level.ChunkPos.asLong(x >> 4, z >> 4));
            if (secs == null) return null;
            int i = (y >> 4) - minSection;
            if (i < 0 || i >= secs.length) return null;
            LevelChunkSection sec = secs[i];
            return sec == null ? BlockRules.AIR : sec.getBlockState(x & 15, y & 15, z & 15);
        };

        // leak check around the body
        int[] leaks = leakCheck(v, map, realGrid, fake, eye, 40);

        // images
        boolean freecam = s.camera != null;
        Vec3 cam = freecam ? s.camera : eye;
        float yaw = freecam ? s.camYaw : s.yaw, pitch = freecam ? s.camPitch : s.pitch;
        long t0 = System.nanoTime();
        BufferedImage img = new BufferedImage(W * 2, H * 2, BufferedImage.TYPE_INT_RGB);
        draw(img, 0, 0, render(real, cam, yaw, pitch, false, freecam));
        draw(img, W, 0, render(fake, cam, yaw, pitch, false, freecam));
        draw(img, 0, H, render(real, cam, yaw, pitch, true, freecam));
        draw(img, W, H, render(fake, cam, yaw, pitch, true, freecam));
        long tRender = System.nanoTime() - t0;
        label(img, s, freecam);
        File f = dir.resolve(stamp + "-" + s.name + ".png").toFile();
        ImageIO.write(img, "png", f);

        if (!freecam) {
            // cross-section through the body (east-west plane): real underground vs what the client holds
            int half = 96, top = Math.min(level.getMaxY(), (int) eye.y + 40), bottom = Math.max(level.getMinY(), (int) eye.y - 100);
            int sw = half * 2, sh = top - bottom;
            BufferedImage slice = new BufferedImage(sw * 2 * 2 + 8, sh * 2, BufferedImage.TYPE_INT_RGB);
            for (int side = 0; side < 2; side++) {
                Src src = side == 0 ? real : fake;
                for (int i = 0; i < sw; i++) {
                    for (int y = bottom; y < top; y++) {
                        BlockState st = src.get(ex - half + i, y, ez);
                        int c;
                        if (st == null) c = 0x202020;
                        else if (st.isAir()) c = y > eye.y + 1 && side == 0 && realGrid.skyLight(ex - half + i, y, ez) >= 15 ? 0x96BEFF : 0x101018;
                        else {
                            c = baseColor(st);
                            if (c < 0) c = 0x96BEFF;
                        }
                        if (Math.abs(ex - half + i - ex) <= 0 && Math.abs(y - (int) eye.y) <= 1) c = 0xFF2020;
                        int px = side * (sw * 2 + 8) + i * 2, py = (top - 1 - y) * 2;
                        for (int a = 0; a < 2; a++) for (int b = 0; b < 2; b++) slice.setRGB(px + a, py + b, c);
                    }
                }
            }
            try {
                Graphics2D g = slice.createGraphics();
                g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
                g.setColor(Color.WHITE);
                g.drawString("REAL (cross-section)", 8, 16);
                g.drawString("CLIENT (cross-section)", sw * 2 + 16, 16);
                g.dispose();
            } catch (Throwable ignored) {
            }
            ImageIO.write(slice, "png", dir.resolve(stamp + "-" + s.name + "-slice.png").toFile());
        }

        out.add("[" + s.name + "] " + s.about + " @ " + (int) eye.x + " " + (int) eye.y + " " + (int) eye.z
                + " (" + mode + (v.aboveGround ? ", above ground" : "") + ")");
        int lost = diffKinds[2] + diffKinds[3];
        out.add(String.format("  open-sky skipping: %.1f ms vs %.1f ms walking the whole sky (%.1fx); blocks it fails to show: %d%s; extra cave blocks it reaches (budget not burnt on sky): %d",
                best / 1e6, fullNanos / 1e6, best == 0 ? 0 : (double) fullNanos / best, lost, lost == 0 ? " OK" : " FAIL", diffKinds[0] + diffKinds[1]));
        for (String d : diffSamples) out.add("    missing e.g. " + d);
        out.add(String.format("  flood-cast %.1f ms, %d sections revealed; %d chunks obfuscated in %.1f ms (%.2f ms/chunk); render %.0f ms",
                best / 1e6, map.sectionCount(), chunks, tObf / 1e6, chunks == 0 ? 0 : tObf / 1e6 / chunks, tRender / 1e6));
        out.add(String.format("  ores/containers within 40: %d real, %d sent (%d of them out of sight%s)",
                leaks[0], leaks[1], leaks[2], leaks[2] > 0 ? " = LEAK" : ""));
        out.add(String.format("  hidden cave air within 40: %d real cells, %d sent as air while out of sight%s",
                leaks[3], leaks[4], leaks[4] > 0 ? " = LEAK" : ""));
        out.add("  image: " + f.getName());
        return out;
    }

    private static FloodCaster.Predict predict(PlayerView v, GuardianConfig cfg, int skyMinY) {
        return new FloodCaster.Predict(false, cfg.predictShellDepth, cfg.predictRange, 0, 0, 0, 0,
                v.aboveGround ? cfg.undergroundDepth : -1, cfg.undergroundCloseDistance * cfg.undergroundCloseDistance,
                cfg.playerRevealRadius, cfg.extendedFloodRadius, cfg.extendedNodeCap, skyMinY,
                cfg.baseShellDepth, false, cfg.lineOfSightOres); // sky-skip equivalence measured without the void shell
    }

    // ------------------------------------------------------------------ checks

    /**
     * {ores, oresSent, oresSentHidden, caveAir, caveAirSentHidden}. "Hidden" = not revealed by the flood and not exposed
     * to the sky: the client has no business knowing it.
     */
    private static int[] leakCheck(PlayerView v, RevealMap map, BlockReader real, Src fake, Vec3 eye, int radius) {
        int[] out = new int[5];
        int ex = (int) Math.floor(eye.x), ey = (int) Math.floor(eye.y), ez = (int) Math.floor(eye.z);
        for (int x = ex - radius; x <= ex + radius; x++) {
            for (int z = ez - radius; z <= ez + radius; z++) {
                int line = real.surfaceLine(x, z);
                for (int y = ey - radius; y <= ey + radius; y++) {
                    BlockState rs = real.get(x, y, z);
                    if (rs == null) continue;
                    BlockState cs = fake.get(x, y, z);
                    if (cs == null) continue;
                    boolean revealed = map.depth(x, y, z) >= 0;
                    if (BlockRules.isHideable(rs)) {
                        out[0]++;
                        if (cs == rs) {
                            out[1]++;
                            if (!revealed && !skyExposed(real, x, y, z)) out[2]++;
                        }
                    } else if (rs.isAir() && line != BlockReader.UNKNOWN && y < line - 2 && v.mode == WorldMode.SPLIT) {
                        out[3]++;
                        // void mode sends air on purpose past the wall shell: not something the client can mine
                        if (!GuardianConfig.get().voidBehindShell && cs.isAir() && !revealed) out[4]++;
                    }
                }
            }
        }
        return out;
    }

    private static boolean skyExposed(BlockReader r, int x, int y, int z) {
        int[][] d = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        for (int[] o : d) {
            BlockState s = r.get(x + o[0], y + o[1], z + o[2]);
            if (s != null && BlockRules.isPassable(s) && r.skyLight(x + o[0], y + o[1], z + o[2]) > 0) return true;
        }
        return false;
    }

    private static boolean canSee(BlockReader r, Vec3 eyeA, Vec3 eyeB) {
        double feet = eyeB.y - 1.62;
        return Raycast.hasVisibleSample(r, eyeA, new AABB(eyeB.x - 0.3, feet, eyeB.z - 0.3,
                eyeB.x + 0.3, feet + 1.8, eyeB.z + 0.3));
    }

    static void verifyOcclusion() {
        Vec3 eye = new Vec3(0.5, 65.62, -0.5);
        Vec3 forward = new Vec3(0, 0, 1);
        for (int thickness = 3; thickness <= 5; thickness++) {
            for (BlockState material : List.of(Blocks.STONE.defaultBlockState(), Blocks.OAK_LOG.defaultBlockState())) {
                BlockReader closed = testWall(thickness, false, material);
                AABB player = testPlayer(thickness);
                Vec3 front = EntityCuller.f5Camera(closed, eye, forward);
                Vec3 rear = EntityCuller.f5Camera(closed, eye, forward.scale(-1));
                require(front.z < 0, "F5 camera crossed a sealed wall");
                require(!EntityCuller.visibleFromAnyEye(closed, new Vec3[]{eye, front, rear}, player), "player visible through a sealed wall");
                require(Raycast.hasConfirmedCover(closed, eye, player, Long.MIN_VALUE), "solid cover not confirmed");
                BlockReader open = testWall(thickness, true, material);
                require(Raycast.hasVisibleSample(open, eye, player), "player hidden behind an open doorway");
                require(!Raycast.hasConfirmedCover(open, eye, player, Long.MIN_VALUE), "doorway counted as solid cover");
            }
        }
        BlockReader thin = testWall(1, false, Blocks.STONE.defaultBlockState());
        require(!Raycast.hasVisibleSample(thin, eye, testPlayer(1)), "close player bypassed a solid wall");
        require(!Raycast.hasConfirmedCover(thin, eye, testPlayer(1), Long.MIN_VALUE), "one layer worked as confirmed cover");
        BlockReader unknown = testWall(3, false, null);
        require(!Raycast.hasConfirmedCover(unknown, eye, testPlayer(3), Long.MIN_VALUE), "unloaded blocks counted as freecam evidence");
        BlockReader glass = testWall(3, false, Blocks.GLASS.defaultBlockState());
        require(Raycast.hasVisibleSample(glass, eye, testPlayer(3)), "glass blocked player visibility");
        require(EntityCuller.viewKey(new Vec3[]{eye, eye.add(4, 0, 0)}, 0, 0)
                != EntityCuller.viewKey(new Vec3[]{eye, eye.add(0, 0, 4)}, 0, 0), "camera turn reused a stale visibility key");
        require(GuardianManager.collisionDiffers(Blocks.OAK_STAIRS.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty()), "fake full block matched stair collision");
        require(!GuardianManager.collisionDiffers(Blocks.DEEPSLATE.defaultBlockState(), Blocks.STONE.defaultBlockState(),
                EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty()), "equivalent full cubes had different collision");
    }

    private static AABB testPlayer(int wallThickness) {
        return new AABB(0.2, 64, wallThickness + 0.2, 0.8, 65.8, wallThickness + 0.8);
    }

    private static BlockReader testWall(int thickness, boolean doorway, BlockState material) {
        return new BlockReader() {
            @Override public LevelChunk chunkAt(int x, int z) { return null; }
            @Override public int bottomY() { return -64; }
            @Override public int topY() { return 319; }
            @Override public int skyLight(int x, int y, int z) { return 0; }
            @Override public boolean sectionMayOcclude(int x, int y, int z) { return true; }

            @Override
            public BlockState get(int x, int y, int z) {
                if (x >= -2 && x <= 2 && y >= 64 && y < 67 && z >= 0 && z < thickness
                        && !(doorway && x == 0 && y < 66)) return material;
                return Blocks.AIR.defaultBlockState();
            }
        };
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException("Raycast regression: " + reason);
    }

    /** Same rays with and without section skipping: speed and identical answers. */
    private static List<String> raycastBench(ServerLevel level, Vec3 eye) {
        List<String> out = new ArrayList<>();
        int n = 40_000;
        Vec3[] to = new Vec3[n];
        SplittableRandom rnd = new SplittableRandom(42);
        for (int i = 0; i < n; i++) {
            to[i] = eye.add(rnd.nextDouble(-96, 96), rnd.nextDouble(-48, 48), rnd.nextDouble(-96, 96));
        }
        boolean[] a = new boolean[n], b = new boolean[n];
        boolean prev = Raycast.sectionSkip;
        long[] times = new long[2];
        for (int pass = 0; pass < 4; pass++) { // warm-up passes 0-1, measured 2-3
            boolean skip = pass % 2 == 0;
            Raycast.sectionSkip = skip;
            BlockReader r = ChunkGrid.capture(level, (int) eye.x, (int) eye.z, LOAD_RADIUS * 16);
            long t0 = System.nanoTime();
            boolean[] res = skip ? a : b;
            for (int i = 0; i < n; i++) res[i] = Raycast.isClear(r, eye, to[i]);
            if (pass >= 2) times[skip ? 0 : 1] = System.nanoTime() - t0;
        }
        Raycast.sectionSkip = prev;
        int mismatch = 0, clear = 0;
        for (int i = 0; i < n; i++) {
            if (a[i] != b[i]) mismatch++;
            if (a[i]) clear++;
        }
        out.add(String.format("raycast benchmark: %d rays (%d clear), section skipping %.1f ms vs plain DDA %.1f ms (%.1fx), mismatches: %d%s",
                n, clear, times[0] / 1e6, times[1] / 1e6, times[0] == 0 ? 0 : (double) times[1] / times[0], mismatch,
                mismatch == 0 ? " OK" : " FAIL"));
        return out;
    }

    // ------------------------------------------------------------------ test spot search

    private static Vec3 findCave(BlockReader r, int cx, int cz, int yMin, int yMax, int radius) {
        if (yMax <= yMin) return null;
        for (int ring = 0; ring <= radius; ring += 3) {
            for (int dx = -ring; dx <= ring; dx += 3) {
                for (int dz = -ring; dz <= ring; dz += 3) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    int x = cx + dx, z = cz + dz;
                    for (int y = yMax; y >= yMin; y--) {
                        BlockState feet = r.get(x, y, z), head = r.get(x, y + 1, z), floor = r.get(x, y - 1, z);
                        if (feet == null || head == null || floor == null) continue;
                        if (!feet.isAir() || !head.isAir() || BlockRules.isPassable(floor)) continue;
                        if (r.skyLight(x, y, z) > 0) continue; // not a cave: open to the sky
                        if (airAround(r, x, y, z) >= 70) return new Vec3(x + 0.5, y + 1.62, z + 0.5);
                    }
                }
            }
        }
        return null;
    }

    private static int airAround(BlockReader r, int x, int y, int z) {
        int n = 0;
        for (int dx = -3; dx <= 3; dx++)
            for (int dy = 0; dy <= 4; dy++)
                for (int dz = -3; dz <= 3; dz++) {
                    BlockState s = r.get(x + dx, y + dy, z + dz);
                    if (s != null && s.isAir()) n++;
                }
        return n;
    }

    /** Horizontal direction with the longest clear view (so the picture shows the cave, not the wall). */
    private static float bestYaw(BlockReader r, Vec3 eye, int max) {
        float best = 0;
        int bestLen = -1;
        for (int i = 0; i < 16; i++) {
            float yaw = i * 22.5f;
            Vec3 d = dir(yaw, 0);
            int len = 0;
            for (; len < max; len++) {
                BlockState s = r.get((int) Math.floor(eye.x + d.x * len), (int) Math.floor(eye.y), (int) Math.floor(eye.z + d.z * len));
                if (s == null || !BlockRules.isPassable(s)) break;
            }
            if (len > bestLen) {
                bestLen = len;
                best = yaw;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ renderer

    /** Minecraft yaw/pitch to a direction (yaw 0 = +Z, pitch + = down). */
    private static Vec3 dir(float yaw, float pitch) {
        double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
        return new Vec3(-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p));
    }

    private static int[] colorCache = new int[0];
    private static int[] oreCache = new int[0];

    private static int baseColor(BlockState s) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(s);
        if (id < 0) return 0x808080;
        if (colorCache.length <= id) {
            int[] c = new int[Block.BLOCK_STATE_REGISTRY.size()];
            java.util.Arrays.fill(c, -2);
            colorCache = c;
        }
        int c = colorCache[id];
        if (c == -2) {
            int ore = oreColor(s);
            if (ore >= 0) c = ore;
            else {
                try {
                    c = s.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                } catch (RuntimeException e) {
                    c = 0x808080;
                }
                if (c == 0) c = -1; // no map colour: decoration (torch, grass...) -> see-through
            }
            colorCache[id] = c;
        }
        return c;
    }

    private static int oreColor(BlockState s) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(s);
        if (oreCache.length <= id) {
            int[] c = new int[Block.BLOCK_STATE_REGISTRY.size()];
            java.util.Arrays.fill(c, -2);
            oreCache = c;
        }
        if (oreCache[id] != -2) return oreCache[id];
        String key = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
        int c;
        if (key.contains("diamond_ore")) c = 0x50EBE6;
        else if (key.contains("emerald_ore")) c = 0x28DC5A;
        else if (key.contains("gold_ore")) c = 0xFAD228;
        else if (key.contains("iron_ore")) c = 0xDCAA82;
        else if (key.contains("redstone_ore")) c = 0xE01E1E;
        else if (key.contains("lapis_ore")) c = 0x2846DC;
        else if (key.contains("copper_ore")) c = 0xE67846;
        else if (key.contains("coal_ore")) c = 0x5A5A5A;
        else if (key.equals("ancient_debris")) c = 0x8C5A46;
        else if (key.contains("quartz_ore")) c = 0xF0F0E6;
        else if (key.contains("amethyst") || key.equals("calcite")) c = 0xAA6EE6;
        else if (key.equals("spawner") || key.equals("trial_spawner")) c = 0xFF30FF;
        else if (s.hasBlockEntity() && BlockRules.isHideable(s)) c = 0xC850DC;
        else if (BlockRules.isHideable(s)) c = 0xFF00FF;
        else c = -1;
        oreCache[id] = c;
        return c;
    }

    /**
     * Ray-traced view (voxel DDA). x-ray: only ores / containers are drawn, everything else is see-through (what an
     * x-ray client or texture pack shows). freecam: the camera starts inside rock and sees through it until the
     * first open space, like a no-clip camera.
     */
    private static int[] render(Src src, Vec3 cam, float yaw, float pitch, boolean xray, boolean freecam) {
        int[] px = new int[W * H];
        Vec3 f = dir(yaw, pitch);
        Vec3 right = new Vec3(-Math.cos(Math.toRadians(yaw)), 0, -Math.sin(Math.toRadians(yaw)));
        Vec3 up = right.cross(f);
        double tanH = Math.tan(Math.toRadians(35)), aspect = (double) W / H;
        double maxDist = 96;
        int sky = xray ? 0x0A0A0A : 0x96BEFF;
        for (int j = 0; j < H; j++) {
            for (int i = 0; i < W; i++) {
                double sx = ((i + 0.5) / W * 2 - 1) * tanH * aspect, sy = (1 - (j + 0.5) / H * 2) * tanH;
                double dx = f.x + right.x * sx + up.x * sy, dy = f.y + right.y * sx + up.y * sy, dz = f.z + right.z * sx + up.z * sy;
                double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
                px[j * W + i] = trace(src, cam.x, cam.y, cam.z, dx / len, dy / len, dz / len, maxDist, xray, freecam, sky);
            }
        }
        return px;
    }

    private static int trace(Src src, double ox, double oy, double oz, double dx, double dy, double dz, double maxDist,
                             boolean xray, boolean freecam, int sky) {
        int x = (int) Math.floor(ox), y = (int) Math.floor(oy), z = (int) Math.floor(oz);
        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        double tdx = dx == 0 ? 1e30 : Math.abs(1 / dx), tdy = dy == 0 ? 1e30 : Math.abs(1 / dy), tdz = dz == 0 ? 1e30 : Math.abs(1 / dz);
        double tmx = dx == 0 ? 1e30 : (dx > 0 ? x + 1 - ox : ox - x) * tdx;
        double tmy = dy == 0 ? 1e30 : (dy > 0 ? y + 1 - oy : oy - y) * tdy;
        double tmz = dz == 0 ? 1e30 : (dz > 0 ? z + 1 - oz : oz - z) * tdz;
        double t = 0;
        int face = 1; // 0 x, 1 y, 2 z
        boolean insideRock = freecam;
        double water = 0;
        while (t < maxDist) {
            BlockState s = src.get(x, y, z);
            if (s == null) return mix(0x202020, sky, t / maxDist);
            boolean open = s.isAir() || BlockRules.isPassable(s) && s.getFluidState().isEmpty() && baseColor(s) < 0;
            if (insideRock) {
                if (s.isAir() || !s.getFluidState().isEmpty()) insideRock = false;
            } else if (!s.isAir()) {
                if (!s.getFluidState().isEmpty() && !xray) {
                    water = Math.min(0.55, water + 0.12);
                } else if (xray) {
                    int c = oreColor(s);
                    if (c >= 0) return shade(c, face, dy, t, maxDist, 0x0A0A0A, 0);
                } else if (!open) {
                    int c = baseColor(s);
                    if (c >= 0) return shade(c, face, dy, t, maxDist, sky, water);
                }
            }
            if (tmx < tmy && tmx < tmz) { t = tmx; x += stepX; tmx += tdx; face = 0; }
            else if (tmy < tmz) { t = tmy; y += stepY; tmy += tdy; face = 1; }
            else { t = tmz; z += stepZ; tmz += tdz; face = 2; }
        }
        return xray ? 0x0A0A0A : mix(sky, 0x2050C0, water);
    }

    private static int shade(int c, int face, double dy, double t, double maxDist, int fog, double water) {
        double k = face == 0 ? 0.8 : face == 2 ? 0.65 : (dy < 0 ? 1.0 : 0.5);
        int r = (int) (((c >> 16) & 255) * k), g = (int) (((c >> 8) & 255) * k), b = (int) ((c & 255) * k);
        int lit = (r << 16) | (g << 8) | b;
        if (water > 0) lit = mix(lit, 0x2050C0, water);
        return mix(lit, fog, Math.pow(t / maxDist, 2) * 0.85);
    }

    private static int mix(int a, int b, double t) {
        t = Math.max(0, Math.min(1, t));
        int r = (int) (((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int g = (int) (((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int bl = (int) ((a & 255) * (1 - t) + (b & 255) * t);
        return (r << 16) | (g << 8) | bl;
    }

    private static void draw(BufferedImage img, int ox, int oy, int[] px) {
        img.setRGB(ox, oy, W, H, px, 0, W);
    }

    private static void label(BufferedImage img, Spot s, boolean freecam) {
        try {
            Graphics2D g = img.createGraphics();
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
            String[] tags = {"REAL WORLD", "CLIENT (Guardian)", "REAL - x-ray", "CLIENT - x-ray"};
            int[][] at = {{0, 0}, {W, 0}, {0, H}, {W, H}};
            for (int i = 0; i < 4; i++) {
                String text = tags[i] + "  |  " + s.name + (freecam ? " (freecam camera)" : "");
                g.setColor(new Color(0, 0, 0, 160));
                g.fillRect(at[i][0] + 4, at[i][1] + 4, g.getFontMetrics().stringWidth(text) + 10, 19);
                g.setColor(Color.WHITE);
                g.drawString(text, at[i][0] + 9, at[i][1] + 18);
            }
            g.setColor(Color.BLACK);
            g.fillRect(W - 1, 0, 2, H * 2);
            g.fillRect(0, H - 1, W * 2, 2);
            g.dispose();
        } catch (Throwable ignored) {
            // no fonts on a headless box: images without labels
        }
    }
}
