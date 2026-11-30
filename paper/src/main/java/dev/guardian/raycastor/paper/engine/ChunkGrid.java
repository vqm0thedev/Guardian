package dev.guardian.raycastor.paper.engine;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;

/** A rectangle of loaded chunks captured up front, read from a worker thread. One copy() per thread. */
public final class ChunkGrid extends BlockReader {
    private final int minCX, minCZ, width, depth;
    private final LevelChunk[] chunks;
    private final LevelLightEngine light;
    private final BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();
    final int bottomY, topY;

    private ChunkGrid(int minCX, int minCZ, int width, int depth, LevelChunk[] chunks, int bottomY, int topY,
                      LevelLightEngine light) {
        this.minCX = minCX;
        this.minCZ = minCZ;
        this.width = width;
        this.depth = depth;
        this.chunks = chunks;
        this.bottomY = bottomY;
        this.topY = topY;
        this.light = light;
    }

    public static ChunkGrid capture(ServerLevel level, int centerX, int centerZ, int radius) {
        return captureBox(level, centerX - radius, centerZ - radius, centerX + radius, centerZ + radius, 0);
    }

    public static ChunkGrid captureBox(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int margin) {
        int minCX = (minX - margin) >> 4, maxCX = (maxX + margin) >> 4;
        int minCZ = (minZ - margin) >> 4, maxCZ = (maxZ + margin) >> 4;
        int w = maxCX - minCX + 1, d = maxCZ - minCZ + 1;
        LevelChunk[] arr = new LevelChunk[w * d];
        for (int cx = 0; cx < w; cx++) {
            for (int cz = 0; cz < d; cz++) {
                arr[cx + cz * w] = level.getChunkSource().getChunkAtIfLoadedImmediately(minCX + cx, minCZ + cz);
            }
        }
        return new ChunkGrid(minCX, minCZ, w, d, arr, level.getMinY(), level.getMaxY(), level.getLightEngine());
    }

    public ChunkGrid copy() {
        return new ChunkGrid(minCX, minCZ, width, depth, chunks, bottomY, topY, light);
    }

    @Override
    public LevelChunk chunkAt(int cx, int cz) {
        int gx = cx - minCX, gz = cz - minCZ;
        if (gx < 0 || gz < 0 || gx >= width || gz >= depth) return null;
        return chunks[gx + gz * width];
    }

    @Override
    public int skyLight(int x, int y, int z) {
        try {
            return light.getLayerListener(LightLayer.SKY).getLightValue(lightPos.set(x, y, z));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    @Override
    public int bottomY() {
        return bottomY;
    }

    @Override
    public int topY() {
        return topY;
    }
}
