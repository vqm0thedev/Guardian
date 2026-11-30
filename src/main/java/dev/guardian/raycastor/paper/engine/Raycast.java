package dev.guardian.raycastor.paper.engine;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Voxel DDA (Amanatides & Woo) line-of-sight test against "strong" blocks only:
 * opaque full cubes; glass and leaves are not opaque.
 * Never loads chunks; an unloaded chunk counts as blocking. Thread-safe with a per-thread {@link BlockReader}.
 */
public final class Raycast {
    private Raycast() {}

    /** Skip block reads inside sections whose palette has no occluder (benchmarks flip it to compare). */
    public static volatile boolean sectionSkip = true;

    public static boolean isClear(ServerLevel world, Vec3 from, Vec3 to) {
        return isClear(BlockReader.live(world), from.x, from.y, from.z, to.x, to.y, to.z, Long.MIN_VALUE);
    }

    public static boolean isClear(BlockReader reader, Vec3 from, Vec3 to) {
        return isClear(reader, from.x, from.y, from.z, to.x, to.y, to.z, Long.MIN_VALUE);
    }

    public static boolean isClear(ServerLevel world, double x0, double y0, double z0,
                                  double x1, double y1, double z1, long ignoreBlock) {
        return isClear(BlockReader.live(world), x0, y0, z0, x1, y1, z1, ignoreBlock);
    }

    /**
     * @param ignoreBlock BlockPos.asLong of a block that never blocks (the block being interacted with), or Long.MIN_VALUE.
     */
    public static boolean isClear(BlockReader reader, double x0, double y0, double z0,
                                  double x1, double y1, double z1, long ignoreBlock) {
        return obstruction(reader, x0, y0, z0, x1, y1, z1, ignoreBlock, false, 1, true) < 0;
    }

    static double cameraFraction(BlockReader reader, Vec3 from, Vec3 to) {
        double hit = obstruction(reader, from.x, from.y, from.z, to.x, to.y, to.z, Long.MIN_VALUE, true, 1, true);
        return hit < 0 ? 1 : Math.max(0, hit - 1.0e-5);
    }

    public static boolean hasVisibleSample(BlockReader reader, Vec3 from, AABB box) {
        return hasUnblockedSample(reader, from, box, Long.MIN_VALUE, 1, true);
    }

    public static boolean hasConfirmedCover(BlockReader reader, Vec3 from, AABB box, long ignoreBlock) {
        return !hasUnblockedSample(reader, from, box, ignoreBlock, 2, false);
    }

    private static boolean hasUnblockedSample(BlockReader reader, Vec3 from, AABB box, long ignoreBlock,
                                              int layers, boolean unknownBlocks) {
        Vec3 center = box.getCenter();
        if (unblocked(reader, from, center.x, center.y, center.z, ignoreBlock, layers, unknownBlocks)) return true;
        double dx = Math.max(0, box.getXsize() * 0.5 - 0.025);
        double dy = Math.max(0, box.getYsize() * 0.5 - 0.025);
        double dz = Math.max(0, box.getZsize() * 0.5 - 0.025);
        for (int corner = 0; corner < 8; corner++) {
            if (unblocked(reader, from, center.x + ((corner & 1) == 0 ? -dx : dx),
                    center.y + ((corner & 2) == 0 ? -dy : dy), center.z + ((corner & 4) == 0 ? -dz : dz),
                    ignoreBlock, layers, unknownBlocks)) return true;
        }
        for (int sign = -1; sign <= 1; sign += 2) {
            if (unblocked(reader, from, center.x + sign * dx, center.y, center.z, ignoreBlock, layers, unknownBlocks)
                    || unblocked(reader, from, center.x, center.y + sign * dy, center.z, ignoreBlock, layers, unknownBlocks)
                    || unblocked(reader, from, center.x, center.y, center.z + sign * dz, ignoreBlock, layers, unknownBlocks)) return true;
        }
        return false;
    }

    private static boolean unblocked(BlockReader reader, Vec3 from, double x, double y, double z,
                                     long ignoreBlock, int layers, boolean unknownBlocks) {
        return obstruction(reader, from.x, from.y, from.z, x, y, z, ignoreBlock, true, layers, unknownBlocks) < 0;
    }

    private static double obstruction(BlockReader reader, double x0, double y0, double z0,
                                      double x1, double y1, double z1, long ignoreBlock,
                                      boolean includeDestination, int layers, boolean unknownBlocks) {
        double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        if (dx * dx + dy * dy + dz * dz < 1.0e-12) return -1;

        int x = (int) Math.floor(x0), y = (int) Math.floor(y0), z = (int) Math.floor(z0);
        int ex = (int) Math.floor(x1), ey = (int) Math.floor(y1), ez = (int) Math.floor(z1);
        int stepX = dx > 0 ? 1 : dx < 0 ? -1 : 0;
        int stepY = dy > 0 ? 1 : dy < 0 ? -1 : 0;
        int stepZ = dz > 0 ? 1 : dz < 0 ? -1 : 0;
        double tDeltaX = stepX == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx);
        double tDeltaY = stepY == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy);
        double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);
        double tMaxX = stepX == 0 ? Double.MAX_VALUE : (stepX > 0 ? (x + 1 - x0) : (x0 - x)) * tDeltaX;
        double tMaxY = stepY == 0 ? Double.MAX_VALUE : (stepY > 0 ? (y + 1 - y0) : (y0 - y)) * tDeltaY;
        double tMaxZ = stepZ == 0 ? Double.MAX_VALUE : (stepZ > 0 ? (z + 1 - z0) : (z0 - z)) * tDeltaZ;

        int bottom = reader.bottomY(), top = reader.topY();
        int maxSteps = Math.abs(ex - x) + Math.abs(ey - y) + Math.abs(ez - z) + 2;
        boolean skip = sectionSkip;
        int scx = Integer.MIN_VALUE, scy = 0, scz = 0;
        boolean sectionClear = false;
        double entered = 0;

        for (int i = 0; i <= maxSteps; i++) {
            boolean destination = x == ex && y == ey && z == ez;
            if (destination && !includeDestination) return -1;
            if (y >= bottom && y <= top && BlockPos.asLong(x, y, z) != ignoreBlock) {
                if (skip) {
                    int sx = x >> 4, sy = y >> 4, sz = z >> 4;
                    if (sx != scx || sy != scy || sz != scz) {
                        scx = sx;
                        scy = sy;
                        scz = sz;
                        sectionClear = !reader.sectionMayOcclude(sx, sy, sz);
                    }
                }
                if (!skip || !sectionClear) {
                    BlockState s = reader.get(x, y, z);
                    if (s == null) return unknownBlocks ? entered : -1;
                    if (BlockRules.isEspOccluder(s) && --layers == 0) return entered;
                }
            }
            if (destination) return -1;
            double nextX = x == ex ? Double.POSITIVE_INFINITY : tMaxX;
            double nextY = y == ey ? Double.POSITIVE_INFINITY : tMaxY;
            double nextZ = z == ez ? Double.POSITIVE_INFINITY : tMaxZ;
            entered = Math.min(nextX, Math.min(nextY, nextZ));
            if (nextX == entered) { x += stepX; tMaxX += tDeltaX; }
            if (nextY == entered) { y += stepY; tMaxY += tDeltaY; }
            if (nextZ == entered) { z += stepZ; tMaxZ += tDeltaZ; }
        }
        return unknownBlocks ? 0 : -1;
    }

    /** Number of strong blocks crossed between two points (stops counting at `max`). */
    public static int countOccluders(BlockReader reader, Vec3 from, Vec3 to, int max) {
        double dx = to.x - from.x, dy = to.y - from.y, dz = to.z - from.z;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0e-6) return 0;
        int steps = (int) Math.ceil(len * 4);
        int count = 0, lx = Integer.MIN_VALUE, ly = 0, lz = 0;
        int ex = (int) Math.floor(to.x), ey = (int) Math.floor(to.y), ez = (int) Math.floor(to.z);
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            int x = (int) Math.floor(from.x + dx * t), y = (int) Math.floor(from.y + dy * t), z = (int) Math.floor(from.z + dz * t);
            if (x == lx && y == ly && z == lz) continue;
            lx = x;
            ly = y;
            lz = z;
            if (x == ex && y == ey && z == ez) break;
            BlockState s = reader.get(x, y, z);
            if (s == null || BlockRules.isEspOccluder(s)) {
                if (++count >= max) return count;
            }
        }
        return count;
    }
}
