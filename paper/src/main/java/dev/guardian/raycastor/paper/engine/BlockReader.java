package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Read-only block, sky light and column access. Never loads chunks. One instance per thread.
 * On Paper, {@link #live(ServerLevel)} is safe from any thread: it only uses getChunkAtIfLoadedImmediately.
 */
public abstract class BlockReader {
    public static final int UNKNOWN = Integer.MIN_VALUE;

    private final Long2IntOpenHashMap surfaceLineCache = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap bottomCache = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap terrainCache = new Long2IntOpenHashMap();

    protected BlockReader() {
        surfaceLineCache.defaultReturnValue(Integer.MAX_VALUE);
        bottomCache.defaultReturnValue(Integer.MAX_VALUE);
        terrainCache.defaultReturnValue(Integer.MAX_VALUE);
    }

    /**
     * End: Y of the highest END STONE block in the column (the island's own surface), ignoring anything built or
     * grown on top of it (End cities, ships, chorus trees). UNKNOWN when the column has no end stone.
     */
    public int terrainTop(int x, int z) {
        long key = BlockPos.asLong(x, 0, z);
        int cached = terrainCache.get(key);
        if (cached != Integer.MAX_VALUE) return cached;
        int result = UNKNOWN;
        int top = columnTop(x, z);
        if (top != UNKNOWN) {
            int floor = Math.max(bottomY(), top - 200);
            for (int y = top; y >= floor; y--) {
                BlockState s = get(x, y, z);
                if (s != null && s.is(net.minecraft.world.level.block.Blocks.END_STONE)) {
                    result = y;
                    break;
                }
            }
        }
        terrainCache.put(key, result);
        return result;
    }

    public abstract LevelChunk chunkAt(int cx, int cz);

    public abstract int skyLight(int x, int y, int z);

    public abstract int bottomY();

    public abstract int topY();

    // single-entry section cache
    private int ckX = Integer.MIN_VALUE, ckY, ckZ;
    private LevelChunkSection ckSection;

    public BlockState get(int x, int y, int z) {
        if (y < bottomY() || y > topY()) return null;
        int cx = x >> 4, cy = y >> 4, cz = z >> 4;
        LevelChunkSection section;
        if (cx == ckX && cy == ckY && cz == ckZ) {
            section = ckSection;
        } else {
            LevelChunk c = chunkAt(cx, cz);
            if (c == null) return null;
            LevelChunkSection[] arr = c.getSections();
            int idx = cy - (bottomY() >> 4);
            section = idx >= 0 && idx < arr.length ? arr[idx] : null;
            ckX = cx;
            ckY = cy;
            ckZ = cz;
            ckSection = section;
        }
        if (section == null) return null;
        try {
            return section.getBlockState(x & 15, y & 15, z & 15);
        } catch (RuntimeException racedWithWrite) {
            return null;
        }
    }

    private final Long2IntOpenHashMap surfaceTopCache = new Long2IntOpenHashMap();

    /**
     * Height of the GROUND (or sea floor) in this column: the OCEAN_FLOOR heightmap counts leaves and logs, so under a
     * jungle canopy it sits 20-30 blocks up and the tree trunks would end up below the "surface" (= disguised as
     * stone). Walk down through trees, plants and snow until real terrain.
     */
    private final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap occluderSections = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();

    /**
     * Two-level raycasts: can this 16^3 section contain anything that blocks sight? Answered from the section's
     * palette (no block reads), cached per reader. Unloaded = "maybe" (the block read then reports it as blocking).
     */
    public boolean sectionMayOcclude(int sx, int sy, int sz) {
        long key = net.minecraft.core.SectionPos.asLong(sx, sy, sz);
        byte cached = occluderSections.getOrDefault(key, (byte) -1);
        if (cached >= 0) return cached == 1;
        boolean may;
        LevelChunk c = chunkAt(sx, sz);
        if (c == null) {
            may = true;
        } else {
            LevelChunkSection[] arr = c.getSections();
            int idx = sy - (bottomY() >> 4);
            LevelChunkSection s = idx >= 0 && idx < arr.length ? arr[idx] : null;
            try {
                may = s != null && !s.hasOnlyAir() && s.maybeHas(BlockRules::isEspOccluder);
            } catch (RuntimeException raced) {
                may = true;
            }
        }
        if (occluderSections.size() > 16_384) occluderSections.clear();
        occluderSections.put(key, may ? (byte) 1 : (byte) 0);
        return may;
    }

    public int surfaceTop(int x, int z) {
        long key = BlockPos.asLong(x, 0, z);
        int cached = surfaceTopCache.get(key);
        if (cached != 0 || surfaceTopCache.containsKey(key)) return cached;
        LevelChunk c = chunkAt(x >> 4, z >> 4);
        if (c == null) return UNKNOWN;
        int top = c.getHeight(Heightmap.Types.OCEAN_FLOOR, x & 15, z & 15);
        int floor = Math.max(bottomY(), top - 64);
        int y = top - 1; // heightmap = first free block above the top
        while (y > floor) {
            BlockState s = get(x, y, z);
            if (s == null) break;
            if (!BlockRules.isNotTerrain(s) && s.blocksMotion()) break;
            y--;
        }
        int result = y + 1;
        if (surfaceTopCache.size() > 65_536) surfaceTopCache.clear();
        surfaceTopCache.put(key, result);
        return result;
    }

    public int surfaceLine(int x, int z) {
        long key = BlockPos.asLong(x, 0, z);
        int cached = surfaceLineCache.get(key);
        if (cached != Integer.MAX_VALUE) return cached;
        int min = Integer.MAX_VALUE;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int t = surfaceTop(x + dx, z + dz);
                if (t != UNKNOWN && t < min) min = t;
            }
        }
        int line = min == Integer.MAX_VALUE ? UNKNOWN : min - GuardianConfig.get().surfaceDepth;
        surfaceLineCache.put(key, line);
        return line;
    }

    public int columnTop(int x, int z) {
        LevelChunk c = chunkAt(x >> 4, z >> 4);
        if (c == null) return UNKNOWN;
        return c.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
    }

    public int columnBottom(int x, int z) {
        long key = BlockPos.asLong(x, 0, z);
        int cached = bottomCache.get(key);
        if (cached != Integer.MAX_VALUE || bottomCache.containsKey(key)) return cached;
        int result = Integer.MAX_VALUE;
        LevelChunk c = chunkAt(x >> 4, z >> 4);
        if (c == null) {
            result = UNKNOWN;
        } else {
            LevelChunkSection[] arr = c.getSections();
            int baseY = bottomY() & ~15;
            outer:
            for (int i = 0; i < arr.length; i++) {
                LevelChunkSection s = arr[i];
                if (s == null || s.hasOnlyAir()) continue;
                for (int ly = 0; ly < 16; ly++) {
                    try {
                        if (!s.getBlockState(x & 15, ly, z & 15).isAir()) {
                            result = baseY + (i << 4) + ly;
                            break outer;
                        }
                    } catch (RuntimeException raced) {
                        result = UNKNOWN;
                        break outer;
                    }
                }
            }
        }
        bottomCache.put(key, result);
        return result;
    }

    /** Thread-safe on Paper (no chunk loads, concurrent chunk map). */
    public static BlockReader live(ServerLevel level) {
        return new BlockReader() {
            private final BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            private LevelChunk chunk;
            private int cx = Integer.MIN_VALUE, cz = Integer.MIN_VALUE;

            @Override
            public LevelChunk chunkAt(int x, int z) {
                if (x != cx || z != cz) {
                    cx = x;
                    cz = z;
                    chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
                }
                return chunk;
            }

            @Override
            public int skyLight(int x, int y, int z) {
                try {
                    return level.getLightEngine().getLayerListener(LightLayer.SKY).getLightValue(p.set(x, y, z));
                } catch (RuntimeException e) {
                    return 0;
                }
            }

            @Override
            public int bottomY() {
                return level.getMinY();
            }

            @Override
            public int topY() {
                return level.getMaxY();
            }
        };
    }
}
