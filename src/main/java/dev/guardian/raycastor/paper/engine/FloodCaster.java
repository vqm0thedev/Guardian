package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;

/**
 * The visibility algorithm.
 *
 * <p>Phase 1 (flood-cast): breadth-first flood from the seeds through every transparent cell
 * (air, water, glass, leaves, slabs...) inside a cube of {@code radius}. Every cell reached is space the
 * player could actually look into: the cave they are in, the tunnel ahead, the ravine below.
 *
 * <p>Seeds: the eye, the feet, the F5 / third-person camera positions (up to 4 blocks in front of and
 * behind the eyes, clipped by walls like the vanilla camera), and with prediction the velocity look-ahead.
 *
 * <p>Phase 2 (wall shell): from every reached cell, walk {@code shell} layers into the surrounding solid
 * blocks. With prediction, the cone you are digging into gets {@code predictShell} layers instead.
 * Anything deeper is never sent.
 *
 * <p>Because the flood starts from the <b>server-side</b> eye position, a freecam / spectator camera that
 * flies into rock still only gets what the real body can see.
 */
public final class FloodCaster {
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};
    /** Vanilla third-person camera distance. */
    private static final double CAMERA_DISTANCE = 4.0;

    /**
     * Flood options: dig prediction, velocity look-ahead, and underground separation (undergroundDepth >= 0: while the
     * player is above ground, nothing deeper than that under the surface is revealed unless within sqrt(closeDist2)).
     */
    /**
     * @param skyMinY open-sky skipping: air at or above the column's surface (and at or above this Y) is never hidden,
     *                so the flood does not walk through it cell by cell. Integer.MAX_VALUE = off (nether, deep, end).
     */
    public record Predict(boolean mining, int shell, int range, double velX, double velY, double velZ, int velTicks,
                          int undergroundDepth, double closeDist2, int ball, int ext, int extCap, int skyMinY,
                          int baseShell, boolean voidShell, boolean losGate) {
        public static final int NO_SKY = Integer.MAX_VALUE;
    }

    /** Fast movers (elytra, riptide, minecarts on rails): the flood cube is shifted this many ticks ahead. */
    private static final double FAST = 0.6;
    private static final int LEAD_TICKS = 14;

    /** Underground separation: is this cell too deep under the surface for an above-ground viewer? */
    private static boolean tooDeep(BlockReader grid, Predict p, int x, int y, int z, double eyeX, double eyeY, double eyeZ) {
        if (p == null || p.undergroundDepth < 0) return false;
        int top = grid.surfaceTop(x, z);
        if (top == BlockReader.UNKNOWN || y >= top - p.undergroundDepth) return false;
        double dx = x + 0.5 - eyeX, dy = y + 0.5 - eyeY, dz = z + 0.5 - eyeZ;
        return dx * dx + dy * dy + dz * dz > p.closeDist2;
    }

    /** Marker for "surface top not looked up yet" in the per-column cache (never a real Y). */
    private static final int SURF_UNSET = Integer.MIN_VALUE + 1;

    /**
     * {@link #tooDeep} with a per-column cache: the flood asks this for every neighbour of every visited cell, so the
     * heightmap lookup has to happen once per column, not once per cell.
     */
    private static boolean tooDeep(BlockReader grid, Predict p, int[] surfCol, int s, int bx, int bz,
                                   int lx, int ly, int lz, int wy,
                                   double eyeX, double eyeY, double eyeZ) {
        if (p == null || p.undergroundDepth < 0) return false;
        int wx = bx + lx, wz = bz + lz;
        double dx = wx + 0.5 - eyeX, dy = wy + 0.5 - eyeY, dz = wz + 0.5 - eyeZ;
        if (dx * dx + dy * dy + dz * dz <= p.closeDist2) return false;
        int i = lx + s * lz;
        int top = surfCol[i];
        if (top == SURF_UNSET) {
            top = grid.surfaceTop(wx, wz);
            surfCol[i] = top;
        }
        return top != BlockReader.UNKNOWN && wy < top - p.undergroundDepth;
    }

    /** Per-thread scratch buffers, reused between computations (a radius-64 cube is 2.1M cells). */
    private static final class Buffers {
        byte[] dist = new byte[0];
        byte[] kind = new byte[0];
        int[] queue = new int[0];
        int[] shellQueue = new int[0];
        int[] surf = new int[0];

        void ensure(int total) {
            if (dist.length < total) {
                dist = new byte[total];
                kind = new byte[total];
                queue = new int[total];
                shellQueue = new int[total];
            } else {
                Arrays.fill(dist, 0, total, (byte) 0);
                Arrays.fill(kind, 0, total, (byte) 0);
            }
        }
    }

    private static final ThreadLocal<Buffers> BUFFERS = ThreadLocal.withInitial(Buffers::new);

    private FloodCaster() {}

    /** Full visibility from the player's eyes. */
    public static RevealMap compute(BlockReader grid, double eyeX, double eyeY, double eyeZ,
                                    double lookX, double lookY, double lookZ,
                                    int radius, int nodeCap, int shell, Predict predict) {
        IntArrayList seeds = new IntArrayList();
        int ox = (int) Math.floor(eyeX), oy = (int) Math.floor(eyeY), oz = (int) Math.floor(eyeZ);
        seeds.add(ox); seeds.add(oy); seeds.add(oz);
        seeds.add(ox); seeds.add(oy - 1); seeds.add(oz);
        IntArrayList walkSeeds = new IntArrayList();
        // the vanilla F5 camera is a legitimate viewpoint: an ore around a corner can be visible from it
        double[] camFront = null, camBack = null;
        double len = Math.sqrt(lookX * lookX + lookY * lookY + lookZ * lookZ);
        if (len > 1.0e-6) {
            double fx = lookX / len, fy = lookY / len, fz = lookZ / len;
            camFront = new double[3];
            camBack = new double[3];
            walk(grid, walkSeeds, eyeX, eyeY, eyeZ, fx, fy, fz, CAMERA_DISTANCE + 0.2, camFront);
            walk(grid, walkSeeds, eyeX, eyeY, eyeZ, -fx, -fy, -fz, CAMERA_DISTANCE + 0.2, camBack);
        }
        if (predict != null && predict.velTicks > 0) {
            double vx = predict.velX, vy = predict.velY, vz = predict.velZ;
            double vlen = Math.sqrt(vx * vx + vy * vy + vz * vz);
            if (vlen > 0.05) {
                walk(grid, walkSeeds, eyeX, eyeY, eyeZ, vx / vlen, vy / vlen, vz / vlen,
                        Math.min(vlen * predict.velTicks, radius - 2));
            }
        }
        int cx = ox, cy = oy, cz = oz;
        if (predict != null && predict.velTicks > 0) {
            double vx = predict.velX, vy = predict.velY, vz = predict.velZ;
            double v = Math.sqrt(vx * vx + vy * vy + vz * vz);
            if (v > FAST) {
                // flying fast: most of the cube in front of you (what's behind stays loaded by the sticky reveal)
                double lead = Math.min(v * LEAD_TICKS, radius * 0.5) / v;
                cx = (int) Math.floor(eyeX + vx * lead);
                cy = (int) Math.floor(eyeY + vy * lead);
                cz = (int) Math.floor(eyeZ + vz * lead);
            }
        }
        RevealMap map = run(grid, cx, cy, cz, radius, nodeCap, shell, seeds, walkSeeds, true,
                eyeX, eyeY, eyeZ, len > 1.0e-6 ? lookX / len : 0, len > 1.0e-6 ? lookY / len : 0,
                len > 1.0e-6 ? lookZ / len : 0, predict, camFront, camBack);
        map.originX = eyeX;
        map.originY = eyeY;
        map.originZ = eyeZ;
        map.lookX = lookX;
        map.lookY = lookY;
        map.lookZ = lookZ;
        return map;
    }

    /**
     * Instant local reveal: flood only from cells that just opened (mined / exploded) and touch visible space.
     * Small radius, meant to run on the server thread in the same tick as the block change.
     */
    public static RevealMap computeLocal(BlockReader reader, IntArrayList openedCells, int cx, int cy, int cz,
                                         int radius, int nodeCap, int shell,
                                         double eyeX, double eyeY, double eyeZ, double lookX, double lookY, double lookZ,
                                         Predict predict) {
        return run(reader, cx, cy, cz, radius, nodeCap, shell, openedCells, new IntArrayList(), false,
                eyeX, eyeY, eyeZ, lookX, lookY, lookZ, predict, null, null);
    }

    /**
     * True when a wall cell can actually be seen from one of the viewpoints. Reachability is not visibility: a cave
     * two blocks past a corner is reached by the flood but the ore on its wall is not in the player's line of sight.
     * This is the difference between "can walk into that space" and "can look at that block" and it is what stops
     * an x-ray client from reading a diamond ore around a corner.
     *
     * <p>Directions: the eye -> the cell centre, and the same from the F5 front/back cameras (vanilla lets a player
     * legitimately look through those). A cell only needs one clear ray. Rays are limited to
     * {@code cfg.exposureRayDistance} so this stays cheap; anything further is treated as not visible, which is also
     * what the client would show at that distance inside a cave.
     */
    private static boolean inSight(BlockReader grid, int x, int y, int z,
                                   double eyeX, double eyeY, double eyeZ,
                                   double[] camFront, double[] camBack, double maxDist) {
        if (clear(grid, eyeX, eyeY, eyeZ, x + 0.5, y + 0.5, z + 0.5, maxDist)) return true;
        if (camFront != null && clear(grid, camFront[0], camFront[1], camFront[2], x + 0.5, y + 0.5, z + 0.5, maxDist)) return true;
        if (camBack != null && clear(grid, camBack[0], camBack[1], camBack[2], x + 0.5, y + 0.5, z + 0.5, maxDist)) return true;
        return false;
    }

    /** DDA from `from` towards a cell centre; destination itself is allowed to be solid (that is the block we test). */
    private static boolean clear(BlockReader grid, double x0, double y0, double z0,
                                 double x1, double y1, double z1, double maxDist) {
        double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        double len2 = dx * dx + dy * dy + dz * dz;
        if (len2 > maxDist * maxDist) return false;
        double len = Math.sqrt(len2);
        if (len < 1.0e-9) return true;
        double step = 0.2; // 5 samples per block: no 1-pixel gaps at corners
        int ex = (int) Math.floor(x1), ey = (int) Math.floor(y1), ez = (int) Math.floor(z1);
        int scx = Integer.MIN_VALUE, scy = 0, scz = 0;
        boolean sectionClear = false;
        // march from just past the eye, so the eye's own cell never blocks
        for (double t = step; t < len; t += step) {
            double p = t / len;
            int bx = (int) Math.floor(x0 + dx * p);
            int by = (int) Math.floor(y0 + dy * p);
            int bz = (int) Math.floor(z0 + dz * p);
            if (bx == ex && by == ey && bz == ez) return true; // reached the tested cell
            int sx = bx >> 4, sy = by >> 4, sz = bz >> 4;
            if (sx != scx || sy != scy || sz != scz) {
                scx = sx;
                scy = sy;
                scz = sz;
                // a section whose palette has no occluder cannot block: skip its block reads entirely
                sectionClear = !grid.sectionMayOcclude(sx, sy, sz);
            }
            if (sectionClear) continue;
            BlockState st = grid.get(bx, by, bz);
            if (st == null) return false; // unloaded / unknown: never prove visibility through it
            if (BlockRules.isEspOccluder(st)) return false;
        }
        return true;
    }

    /**
     * Any crafted / structure block in the first wall layer means this sealed space is a build or an underground
     * structure (trial chamber, stronghold, mineshaft, ancient city), not a natural cave. Sampled on the wall queue the
     * flood already built, at most ~256 cells, so it costs almost nothing.
     */
    private static boolean shellHasBuilt(BlockReader grid, int[] shellQueue, int shellCount, int s, int bx, int by, int bz) {
        if (shellCount == 0) return false;
        int stride = Math.max(1, shellCount / 256);
        for (int i = 0; i < shellCount; i += stride) {
            int idx = shellQueue[i];
            int lx = idx % s, lz = (idx / s) % s, ly = idx / (s * s);
            BlockState st = grid.get(bx + lx, by + ly, bz + lz);
            if (BlockRules.isBuilt(st)) return true;
        }
        return false;
    }

    /** Walk from the eye along a direction through transparent cells, adding each as a seed, until a wall. */
    private static void walk(BlockReader grid, IntArrayList out, double x, double y, double z,
                             double dx, double dy, double dz, double maxDist) {
        walk(grid, out, x, y, z, dx, dy, dz, maxDist, null);
    }

    /** @param camera when non-null, receives {x,y,z} of the last transparent cell (the clipped F5 camera). */
    private static void walk(BlockReader grid, IntArrayList out, double x, double y, double z,
                             double dx, double dy, double dz, double maxDist, double[] camera) {
        int lastX = Integer.MIN_VALUE, lastY = 0, lastZ = 0;
        for (double d = 0.25; d <= maxDist; d += 0.25) {
            int bx = (int) Math.floor(x + dx * d), by = (int) Math.floor(y + dy * d), bz = (int) Math.floor(z + dz * d);
            if (bx == lastX && by == lastY && bz == lastZ) continue;
            lastX = bx;
            lastY = by;
            lastZ = bz;
            BlockState st = grid.get(bx, by, bz);
            if (st == null || !BlockRules.isPassable(st)) break; // the camera clips against this wall
            out.add(bx);
            out.add(by);
            out.add(bz);
            if (camera != null) {
                camera[0] = bx + 0.5;
                camera[1] = by + 0.5;
                camera[2] = bz + 0.5;
            }
        }
    }

    private static RevealMap run(BlockReader grid, int ox, int oy, int oz, int radius, int nodeCap, int shell,
                                 IntArrayList forcedSeeds, IntArrayList passableSeeds, boolean forceSolidSeeds,
                                 double eyeX, double eyeY, double eyeZ, double lookX, double lookY, double lookZ,
                                 Predict predict, double[] camFront, double[] camBack) {
        final boolean losGate = predict != null && predict.losGate();
        final int s = radius * 2 + 1;
        final int s2 = s * s;
        final int total = s2 * s;
        final int bx = ox - radius, by = oy - radius, bz = oz - radius;

        // only Guardian's own threads keep cached buffers: a ThreadLocal on a Netty or server thread would keep the
        // plugin's classes alive after a PlugManX unload (class-loader leak)
        Buffers buf = Thread.currentThread().getName().startsWith("Guardian-") ? BUFFERS.get() : new Buffers();
        buf.ensure(total);
        final byte[] dist = buf.dist;
        final byte[] kind = buf.kind;
        final int[] queue = buf.queue;
        final int[] shellQueue = buf.shellQueue;
        int head = 0, tail = 0, shTail = 0;

        // forced seeds: eye & feet (even inside a block: spectators), or the freshly opened cells
        for (int i = 0; i + 2 < forcedSeeds.size(); i += 3) {
            int lx = forcedSeeds.getInt(i) - bx, ly = forcedSeeds.getInt(i + 1) - by, lz = forcedSeeds.getInt(i + 2) - bz;
            if (lx < 0 || ly < 0 || lz < 0 || lx >= s || ly >= s || lz >= s) continue;
            int idx = lx + s * (lz + s * ly);
            if (!forceSolidSeeds && classify(grid, kind, idx, bx + lx, by + ly, bz + lz) != 1) continue;
            if (dist[idx] == 0) {
                dist[idx] = 1;
                queue[tail++] = idx;
            }
        }
        for (int i = 0; i + 2 < passableSeeds.size(); i += 3) {
            int lx = passableSeeds.getInt(i) - bx, ly = passableSeeds.getInt(i + 1) - by, lz = passableSeeds.getInt(i + 2) - bz;
            if (lx < 0 || ly < 0 || lz < 0 || lx >= s || ly >= s || lz >= s) continue;
            int idx = lx + s * (lz + s * ly);
            if (dist[idx] == 0) {
                dist[idx] = 1;
                queue[tail++] = idx;
            }
        }

        int visited = tail;
        boolean reachedEdge = false;   // passable space reached the cube boundary: the player is in the open
        boolean capHit = false;        // node cap stopped the flood: unknown, do not treat as sealed
        // open sky: walked by its skin only (the air touching terrain), the rest is never hidden anyway
        final int skyMinY = predict == null ? Predict.NO_SKY : predict.skyMinY;
        final int[] colTop = skyMinY == Predict.NO_SKY ? null : new int[s * s];
        if (colTop != null) java.util.Arrays.fill(colTop, Integer.MIN_VALUE);
        final int[] surfCol;
        if (predict != null && predict.undergroundDepth >= 0) {
            int n = s * s;
            surfCol = buf.surf.length >= n ? buf.surf : (buf.surf = new int[n]);
            java.util.Arrays.fill(surfCol, 0, n, SURF_UNSET);
        } else {
            surfCol = null;
        }
        boolean skyOpened = false;
        // open cave reaching the edge of the cube: remember where, the extended flood continues from there
        boolean extending = forceSolidSeeds && predict != null && predict.ext > radius;
        it.unimi.dsi.fastutil.longs.LongArrayList overflow = extending ? new it.unimi.dsi.fastutil.longs.LongArrayList() : null;
        while (head < tail) {
            int idx = queue[head++];
            int ly = idx / s2;
            int rem = idx - ly * s2;
            int lz = rem / s;
            int lx = rem - lz * s;
            for (int d = 0; d < 6; d++) {
                int nx = lx + DX[d], ny = ly + DY[d], nz = lz + DZ[d];
                if (nx < 0 || ny < 0 || nz < 0 || nx >= s || ny >= s || nz >= s) {
                    reachedEdge = true;
                    if (overflow != null && overflow.size() < 200_000) {
                        overflow.add(net.minecraft.core.BlockPos.asLong(bx + nx, by + ny, bz + nz));
                    }
                    continue;
                }
                int n = nx + s * (nz + s * ny);
                if (dist[n] != 0) continue;
                if (tooDeep(grid, predict, surfCol, s, bx, bz, nx, ny, nz, by + ny, eyeX, eyeY, eyeZ)) continue;
                byte k = classify(grid, kind, n, bx + nx, by + ny, bz + nz);
                if (k == 1 && colTop != null && isSky(grid, colTop, s, bx, bz, nx, nz, by + ny, skyMinY)) {
                    if (!skyOpened) {
                        skyOpened = true;
                        tail = openSky(grid, colTop, s, bx, by, bz, skyMinY, dist, queue, tail);
                        visited = tail;
                    }
                    if (dist[n] == 0) dist[n] = 1; // plain sky: visited, never expanded, not stored
                    continue;
                }
                if (k == 1) {
                    if (visited >= nodeCap) {
                        capHit = true;
                        // node cap reached inside a giant cave: the extended flood carries on from here
                        if (overflow != null && overflow.size() < 200_000) {
                            overflow.add(net.minecraft.core.BlockPos.asLong(bx + nx, by + ny, bz + nz));
                        }
                        continue;
                    }
                    visited++;
                    dist[n] = 1;
                    queue[tail++] = n;
                } else {
                    // Reachable is not visible. An ore / container sitting on the wall of a cave reached around a
                    // corner is in the flood but not in the player's line of sight: tested here, it stays unrevealed
                    // (so it is disguised), instead of being sent as a real block an x-ray client could read.
                    // Non-hideable wall blocks need no test: they are always sent as themselves, so the LOS rotation
                    // would only cost CPU (the flood already proves the face is reachable).
                    BlockState wall = grid.get(bx + nx, by + ny, bz + nz);
                    if (losGate && wall != null && BlockRules.isHideable(wall)
                            && !inSight(grid, bx + nx, by + ny, bz + nz, eyeX, eyeY, eyeZ,
                            camFront, camBack, radius)) {
                        continue; // not revealed: viewState disguises it
                    }
                    dist[n] = 2; // first wall layer, confirmed visible
                    shellQueue[shTail++] = n;
                }
            }
        }

        // A sealed space (the flood never reached open sky or the cube edge) is a base or an underground structure
        // when its wall contains crafted blocks (plenty of bases, trial chambers, strongholds, mineshafts, ancient
        // cities) or when the space itself is small (a hand-dug room out of plain stone). A large natural cave keeps
        // the normal rock shell; only its ores are hidden. Sealed spaces get 3 wall layers, then void.
        final boolean sealed = forceSolidSeeds && !skyOpened && !reachedEdge && !capHit;
        final int airCells = visited; // passable cells the flood had to expand
        final boolean base = sealed && predict != null && predict.voidShell()
                && (airCells < 3000 || shellHasBuilt(grid, shellQueue, shTail, s, bx, by, bz));
        final int wallShell = base ? Math.min(shell, predict.baseShell()) : shell;

        // phase 2: dig into the walls (solid only); deeper where the player is digging
        boolean predicting = predict != null && predict.mining && predict.shell > wallShell;
        // (velocity seeds are skipped when velTicks == 0)
        int maxShell = predicting ? predict.shell : wallShell;
        double range2 = predicting ? (double) predict.range * predict.range : 0;
        int shHead = 0;
        while (shHead < shTail) {
            int idx = shellQueue[shHead++];
            int depth = dist[idx] - 1;
            if (depth >= maxShell) continue;
            int lx = idx % s, lz = (idx / s) % s, ly = idx / s2;
            if (depth >= wallShell) {
                // only inside the dig cone
                double cx = bx + lx + 0.5 - eyeX, cy = by + ly + 0.5 - eyeY, cz = bz + lz + 0.5 - eyeZ;
                double d2 = cx * cx + cy * cy + cz * cz;
                if (d2 > range2) continue;
                double dot = (cx * lookX + cy * lookY + cz * lookZ) / Math.sqrt(Math.max(d2, 1.0e-6));
                if (dot < 0.8) continue;
            }
            for (int d = 0; d < 6; d++) {
                int nx = lx + DX[d], ny = ly + DY[d], nz = lz + DZ[d];
                if (nx < 0 || ny < 0 || nz < 0 || nx >= s || ny >= s || nz >= s) continue;
                int n = nx + s * (nz + s * ny);
                if (dist[n] != 0) continue;
                byte k = classify(grid, kind, n, bx + nx, by + ny, bz + nz);
                if (k != 2) continue; // a separate hidden air pocket: do not leak it through the wall
                if (tooDeep(grid, predict, bx + nx, by + ny, bz + nz, eyeX, eyeY, eyeZ)) continue;
                dist[n] = (byte) (depth + 2);
                shellQueue[shTail++] = n;
            }
        }

        // a ball around the player is always loaded (mining next to you never shows filler)
        if (forceSolidSeeds && predict != null && predict.ball > 0) {
            int b = Math.min(base ? Math.min(predict.ball, wallShell) : predict.ball, radius), b2 = b * b;
            int ex = (int) Math.floor(eyeX) - bx, ey = (int) Math.floor(eyeY) - by, ez = (int) Math.floor(eyeZ) - bz;
            for (int dy = -b; dy <= b; dy++) {
                for (int dz = -b; dz <= b; dz++) {
                    for (int dx = -b; dx <= b; dx++) {
                        if (dx * dx + dy * dy + dz * dz > b2) continue;
                        int lx = ex + dx, ly = ey + dy, lz = ez + dz;
                        if (lx < 0 || ly < 0 || lz < 0 || lx >= s || ly >= s || lz >= s) continue;
                        int n = lx + s * (lz + s * ly);
                        if (dist[n] != 0) continue;
                        dist[n] = 3; // depth 2: real blocks, containers stay disguised
                        shellQueue[shTail++] = n;
                    }
                }
            }
        }

        RevealMap map = new RevealMap();
        map.base = base;
        emit(map, grid, queue, tail, dist, s, s2, bx, by, bz);
        emit(map, grid, shellQueue, shTail, dist, s, s2, bx, by, bz);
        if (overflow != null && !overflow.isEmpty()) {
            extend(grid, map, overflow, ox, oy, oz, radius, predict, eyeX, eyeY, eyeZ);
        }
        return map;
    }

    /**
     * Extended flood: a big cave keeps going past the cube. Follow the same connected air (sparse hash-set BFS)
     * up to predict.ext blocks and load its air + the wall faces you can see, so a large cave never ends in a
     * flat stone wall. Only the visible face (1 layer) is loaded out there.
     */
    private static void extend(BlockReader grid, RevealMap map, it.unimi.dsi.fastutil.longs.LongArrayList seeds,
                               int ox, int oy, int oz, int radius, Predict p, double eyeX, double eyeY, double eyeZ) {
        long ext2 = (long) p.ext * p.ext;
        it.unimi.dsi.fastutil.longs.LongOpenHashSet seen = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue q = new it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue();
        int bottom = grid.bottomY(), top = grid.topY();
        for (int i = 0; i < seeds.size(); i++) {
            long k = seeds.getLong(i);
            if (!seen.add(k)) continue;
            int x = net.minecraft.core.BlockPos.getX(k), y = net.minecraft.core.BlockPos.getY(k), z = net.minecraft.core.BlockPos.getZ(k);
            if (y < bottom || y > top) continue;
            BlockState st = grid.get(x, y, z);
            if (st == null || tooDeep(grid, p, x, y, z, eyeX, eyeY, eyeZ)) continue;
            if (BlockRules.isPassable(st)) q.enqueue(k);
            else map.put(x, y, z, 1);
        }
        int visited = 0;
        while (!q.isEmpty() && visited < p.extCap) {
            long k = q.dequeueLong();
            int x = net.minecraft.core.BlockPos.getX(k), y = net.minecraft.core.BlockPos.getY(k), z = net.minecraft.core.BlockPos.getZ(k);
            map.put(x, y, z, 0);
            visited++;
            for (int d = 0; d < 6; d++) {
                int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                if (ny < bottom || ny > top) continue;
                if (map.depth(nx, ny, nz) >= 0) continue; // already loaded by the main flood
                long ddx = nx - ox, ddy = ny - oy, ddz = nz - oz;
                if (ddx * ddx + ddy * ddy + ddz * ddz > ext2) continue;
                long nk = net.minecraft.core.BlockPos.asLong(nx, ny, nz);
                if (!seen.add(nk)) continue;
                BlockState st = grid.get(nx, ny, nz);
                if (st == null || tooDeep(grid, p, nx, ny, nz, eyeX, eyeY, eyeZ)) continue;
                if (BlockRules.isPassable(st)) {
                    if (ny >= p.skyMinY) {
                        int t = grid.columnTop(nx, nz);
                        if (t != BlockReader.UNKNOWN && ny >= t) continue; // open sky: never hidden, don't burn the cap on it
                    }
                    q.enqueue(nk);
                } else if (BlockRules.isHideable(st) && p.losGate()) {
                    // a big cave bending around a corner: same rule as the main flood, only emit the ore if the eye
                    // can actually see it (extended air was reached by walking the cave, not by looking at this face)
                    if (clear(grid, eyeX, eyeY, eyeZ, nx + 0.5, ny + 0.5, nz + 0.5, radius * 2.0)) {
                        map.put(nx, ny, nz, 1);
                    }
                } else {
                    map.put(nx, ny, nz, 1); // visible wall face
                }
            }
        }
    }

    private static boolean isSky(BlockReader grid, int[] colTop, int s, int bx, int bz, int lx, int lz, int wy, int skyMinY) {
        if (wy < skyMinY) return false;
        return wy >= top(grid, colTop, s, bx, bz, lx, lz);
    }

    private static int top(BlockReader grid, int[] colTop, int s, int bx, int bz, int lx, int lz) {
        int i = lx + s * lz;
        int t = colTop[i];
        if (t == Integer.MIN_VALUE) {
            t = grid.columnTop(bx + lx, bz + lz);
            if (t == BlockReader.UNKNOWN) t = Integer.MAX_VALUE; // unloaded: never treat as sky
            colTop[i] = t;
        }
        return t;
    }

    /**
     * The first time the flood reaches open sky: queue only the sky cells that touch something that isn't sky (the
     * air right above each column, and beside cliffs / trees / builds that rise above their neighbours). Anything
     * reachable through the sky is next to one of these, so the result is the same as walking the whole sky, at a
     * fraction of the cells.
     */
    private static int openSky(BlockReader grid, int[] colTop, int s, int bx, int by, int bz, int skyMinY,
                               byte[] dist, int[] queue, int tail) {
        for (int lz = 0; lz < s; lz++) {
            for (int lx = 0; lx < s; lx++) {
                int t = top(grid, colTop, s, bx, bz, lx, lz);
                if (t == Integer.MAX_VALUE) continue;
                int low = Math.max(t, skyMinY);
                int high = low;
                if (lx > 0) high = Math.max(high, top(grid, colTop, s, bx, bz, lx - 1, lz) - 1);
                if (lx < s - 1) high = Math.max(high, top(grid, colTop, s, bx, bz, lx + 1, lz) - 1);
                if (lz > 0) high = Math.max(high, top(grid, colTop, s, bx, bz, lx, lz - 1) - 1);
                if (lz < s - 1) high = Math.max(high, top(grid, colTop, s, bx, bz, lx, lz + 1) - 1);
                if (high == Integer.MAX_VALUE - 1) high = low; // unloaded neighbour
                int y0 = Math.max(low - by, 0), y1 = Math.min(high - by, s - 1);
                for (int ly = y0; ly <= y1; ly++) {
                    int idx = lx + s * (lz + s * ly);
                    if (dist[idx] != 0) continue;
                    dist[idx] = 1;
                    queue[tail++] = idx;
                }
            }
        }
        return tail;
    }

    private static void emit(RevealMap map, BlockReader grid, int[] list, int count, byte[] dist,
                             int s, int s2, int bx, int by, int bz) {
        int bottom = grid.bottomY(), top = grid.topY();
        for (int i = 0; i < count; i++) {
            int idx = list[i];
            int lx = idx % s, lz = (idx / s) % s, ly = idx / s2;
            int wy = by + ly;
            if (wy < bottom || wy > top) continue;
            map.put(bx + lx, wy, bz + lz, dist[idx] - 1);
        }
    }

    private static byte classify(BlockReader grid, byte[] kind, int idx, int x, int y, int z) {
        byte k = kind[idx];
        if (k == 0) {
            BlockState st = grid.get(x, y, z);
            k = (st != null && BlockRules.isPassable(st)) ? (byte) 1 : (byte) 2;
            kind[idx] = k;
        }
        return k;
    }
}
