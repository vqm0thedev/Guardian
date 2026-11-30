package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;

/**
 * The single source of truth for "what does this player's client get to see at x,y,z".
 * Chunk packets, block updates, diffs, block entities, sounds and light all go through here,
 * so there is never a second code path that could leak.
 *
 * <p>Rules, in order:
 * <ol>
 *   <li>Revealed by the flood-cast (visible space + 3 wall layers): real block.</li>
 *   <li>Hidden zone (overworld below Y 0, everything when deep, the whole nether): air ("unloaded").</li>
 *   <li>Overworld surface: deeper than 5 layers under the surface / sea floor: stone or deepslate
 *       (caves, strongholds, mineshafts, ancient cities never half-show).</li>
 *   <li>End: inside an island (not touching open void air): end stone.</li>
 *   <li>Ores / containers / amethyst not exposed: stone / deepslate / netherrack / end stone.</li>
 * </ol>
 */
public final class Visibility {
    private Visibility() {}

    private static final int[] NX = {1, -1, 0, 0, 0, 0};
    private static final int[] NY = {0, 0, 1, -1, 0, 0};
    private static final int[] NZ = {0, 0, 0, 0, 1, -1};

    /** True when this Y is in a zone where only flood-cast-visible blocks exist for the client (sent as air). */
    public static boolean isHiddenZone(PlayerView v, int y) {
        return switch (v.mode) {
            case FULL_HIDE -> true;
            case SPLIT -> v.deep || (GuardianConfig.get().deepZoneHiding && y < GuardianConfig.get().deepZoneY);
            default -> false;
        };
    }

    /** Overworld: deeper than surfaceDepth under the surface / sea floor. */
    public static boolean isUnderSurface(PlayerView v, BlockReader r, int x, int y, int z) {
        if (v.mode != WorldMode.SPLIT || v.deep || !GuardianConfig.get().surfaceHiding) return false;
        int line = r.surfaceLine(x, z);
        return line != BlockReader.UNKNOWN && y < line;
    }

    /**
     * End: a cell below the island's own end stone surface that does not touch open air (caves / bases dug into
     * an island). Anything on top of an island (End cities, chorus trees) or floating (ships) is never disguised.
     */
    public static boolean isEndInterior(PlayerView v, BlockReader r, int x, int y, int z) {
        if (v.mode != WorldMode.END || !GuardianConfig.get().endProtection) return false;
        int terrain = r.terrainTop(x, z);
        if (terrain == BlockReader.UNKNOWN || y >= terrain) return false;
        if (isOutsideAir(r, x, y, z)) return false;
        for (int d = 0; d < 6; d++) {
            if (isOutsideAir(r, x + NX[d], y + NY[d], z + NZ[d])) return false;
        }
        return true;
    }

    /** Transparent cell above the top or below the bottom of its column = the open void around End islands. */
    private static boolean isOutsideAir(BlockReader r, int x, int y, int z) {
        BlockState s = r.get(x, y, z);
        if (s == null) return true; // unknown / out of world: never disguise against it
        if (!BlockRules.isPassable(s)) return false;
        int terrain = r.terrainTop(x, z);
        if (terrain == BlockReader.UNKNOWN || y > terrain) return true; // above the island surface / no island here
        int bottom = r.columnBottom(x, z);
        return bottom == BlockReader.UNKNOWN || y < bottom;
    }

    /** Cell that the client must not know anything about: its view never changes, updates about it are dropped. */
    public static boolean isHiddenCell(PlayerView v, BlockReader r, int x, int y, int z) {
        if (!v.active()) return false;
        RevealMap m = v.reveal;
        if (m != null && m.depth(x, y, z) >= 0) return false;
        return isHiddenZone(v, y) || isUnderSurface(v, r, x, y, z) || isEndInterior(v, r, x, y, z);
    }

    public static boolean isHiddenCell(PlayerView v, ServerLevel world, int x, int y, int z) {
        return isHiddenCell(v, BlockReader.live(world), x, y, z);
    }

    public static BlockState viewState(PlayerView v, ServerLevel world, int x, int y, int z, BlockState real) {
        return viewState(v, v.reveal, BlockReader.live(world), x, y, z, real);
    }

    /** The block state this player's client should have at x,y,z. Thread-safe as long as `r` is owned by the caller. */
    public static BlockState viewState(PlayerView v, RevealMap map, BlockReader r, int x, int y, int z, BlockState real) {
        if (!v.active()) return real;
        var honeypot = v.effective().honeypot;
        if (honeypot != null) {
            BlockState fake = honeypot.get(net.minecraft.core.BlockPos.asLong(x, y, z));
            if (fake != null) return fake;
        }
        int depth = map == null ? -1 : map.depth(x, y, z);
        GuardianConfig cfg = GuardianConfig.get();
        if (depth >= 0) {
            // visible, but containers/spawners deeper in the wall than blockEntityShellDepth stay disguised
            // ores / containers inside the revealed wall shell stay disguised until they touch visible space:
            // the shell exists so mining never shows void, not so x-ray can read 5 layers into every wall.
            // Breaking the block in front exposes them in the same tick (instant reveal).
            if (depth > 0 && BlockRules.isHideable(real)
                    && depth > (real.hasBlockEntity() ? cfg.blockEntityShellDepth : cfg.oreShellDepth)) {
                return BlockRules.solidFiller(v.mode, x, y, z);
            }
            return real;
        }
        if (isHiddenZone(v, y)) return cfg.hiddenZoneSolid ? BlockRules.solidFiller(v.mode, x, y, z) : BlockRules.AIR;
        if (isUnderSurface(v, r, x, y, z)) return BlockRules.solidFiller(v.mode, x, y, z);
        if (isEndInterior(v, r, x, y, z)) return BlockRules.END_STONE;
        if (BlockRules.isHideable(real) && !isExposed(v, r, x, y, z)) return BlockRules.solidFiller(v.mode, x, y, z);
        return real;
    }

    /** Visible from the open world: a transparent neighbour lit by the sky (or open void air in the End). */
    private static boolean isExposed(PlayerView v, BlockReader r, int x, int y, int z) {
        for (int d = 0; d < 6; d++) {
            int nx = x + NX[d], ny = y + NY[d], nz = z + NZ[d];
            if (v.mode == WorldMode.END) {
                if (isOutsideAir(r, nx, ny, nz)) return true;
                continue;
            }
            BlockState s = r.get(nx, ny, nz);
            if (s == null || !BlockRules.isPassable(s)) continue;
            if (r.skyLight(nx, ny, nz) > 0) return true;
        }
        return false;
    }

    /** Should a block entity at this position be sent at all. */
    public static boolean isBlockEntityVisible(PlayerView v, ServerLevel world, BlockPos pos, BlockState real) {
        if (!v.active()) return true;
        return viewState(v, world, pos.getX(), pos.getY(), pos.getZ(), real) == real;
    }

    /**
     * Light section is entirely made of cells the client knows nothing about (or that are disguised as solid rock).
     * @param chunkMinLine lowest surfaceLine over the chunk's columns, or UNKNOWN
     */
    public static boolean isLightSectionHidden(PlayerView v, int chunkX, int sectionY, int chunkZ, int chunkMinLine) {
        if (!v.active() || !GuardianConfig.get().hideLight) return false;
        RevealMap m = v.reveal;
        if (m != null && m.hasSection(chunkX, sectionY, chunkZ)) return false;
        int minY = sectionY << 4, maxY = minY + 15;
        if (isHiddenZone(v, minY) && isHiddenZone(v, maxY)) return true;
        return chunkMinLine != BlockReader.UNKNOWN && v.mode == WorldMode.SPLIT && !v.deep
                && GuardianConfig.get().surfaceHiding && maxY < chunkMinLine;
    }

    /** Lowest / highest surfaceLine across a chunk's 256 columns: {min, max}, UNKNOWN when nothing is known. */
    public static int[] chunkSurfaceLines(PlayerView v, BlockReader r, int cx, int cz) {
        if (v.mode != WorldMode.SPLIT || v.deep || !GuardianConfig.get().surfaceHiding) {
            return new int[]{BlockReader.UNKNOWN, BlockReader.UNKNOWN};
        }
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        int bx = cx << 4, bz = cz << 4;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int l = r.surfaceLine(bx + x, bz + z);
                if (l == BlockReader.UNKNOWN) continue;
                if (l < min) min = l;
                if (l > max) max = l;
            }
        }
        if (min == Integer.MAX_VALUE) return new int[]{BlockReader.UNKNOWN, BlockReader.UNKNOWN};
        return new int[]{min, max};
    }
}
