package dev.guardian.raycastor.paper.engine;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.SplittableRandom;

/**
 * Fake rock that looks like real underground terrain: granite / diorite / andesite / dirt / gravel / tuff blobs and
 * the dithered stone-to-deepslate transition between Y 0 and Y 8, the way vanilla generates it.
 *
 * <p>The pattern comes from a 64^3 tile of random ellipsoid blobs built once at startup (wrapping at the edges, so the
 * tile repeats seamlessly). A lookup is one array read, so disguising a whole chunk costs about as much as copying
 * it. The pattern depends only on the position and a random salt chosen at startup: it carries no information about
 * what is really there (a fake granite blob does not mean real granite, a missing one does not mean a cave).
 */
public final class NaturalFill {
    private NaturalFill() {}

    private static final int TILE = 64, MASK = TILE - 1;
    private static final byte BASE = 0, GRANITE = 1, DIORITE = 2, ANDESITE = 3, DIRT = 4, GRAVEL = 5, TUFF = 6;

    private static final byte[] PATTERN = new byte[TILE * TILE * TILE];
    /** Second layer with a different period (61): together they only repeat every 3904 blocks. */
    private static final int TILE_B = 61;
    private static final byte[] PATTERN_B = new byte[TILE_B * TILE_B * TILE_B];
    private static final int SALT_X, SALT_Y, SALT_Z;
    private static final long DITHER_SALT;

    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState DEEPSLATE = Blocks.DEEPSLATE.defaultBlockState();
    private static final BlockState NETHERRACK = Blocks.NETHERRACK.defaultBlockState();
    private static final BlockState END_STONE = Blocks.END_STONE.defaultBlockState();

    /** [kind] -> state, above the deepslate line / below it / nether. */
    private static final BlockState[] UPPER = {
            STONE, Blocks.GRANITE.defaultBlockState(), Blocks.DIORITE.defaultBlockState(), Blocks.ANDESITE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(), Blocks.GRAVEL.defaultBlockState(), STONE};
    private static final BlockState[] LOWER = {
            DEEPSLATE, DEEPSLATE, DEEPSLATE, DEEPSLATE, DEEPSLATE, Blocks.GRAVEL.defaultBlockState(), Blocks.TUFF.defaultBlockState()};
    private static final BlockState[] NETHER = {
            NETHERRACK, NETHERRACK, Blocks.BLACKSTONE.defaultBlockState(), NETHERRACK, NETHERRACK,
            Blocks.GRAVEL.defaultBlockState(), Blocks.SOUL_SOIL.defaultBlockState()};

    static {
        SplittableRandom rnd = new SplittableRandom();
        SALT_X = rnd.nextInt();
        SALT_Y = rnd.nextInt();
        SALT_Z = rnd.nextInt();
        DITHER_SALT = rnd.nextLong();
        // kind, blob count, min radius, max radius (counts are per 64^3 tile; vanilla-ish density)
        for (int layer = 0; layer < 2; layer++) {
            byte[] p = layer == 0 ? PATTERN : PATTERN_B;
            int size = layer == 0 ? TILE : TILE_B;
            blobs(rnd, p, size, ANDESITE, 24, 2.5, 5.5);
            blobs(rnd, p, size, GRANITE, 22, 2.5, 5.5);
            blobs(rnd, p, size, DIORITE, 22, 2.5, 5.5);
            blobs(rnd, p, size, TUFF, 30, 2.5, 5.5);
            blobs(rnd, p, size, DIRT, 15, 1.5, 3.5);
            blobs(rnd, p, size, GRAVEL, 13, 1.5, 3.0);
        }
    }

    private static void blobs(SplittableRandom rnd, byte[] pattern, int size, byte kind, int count, double rMin, double rMax) {
        for (int n = 0; n < count; n++) {
            double cx = rnd.nextDouble() * size, cy = rnd.nextDouble() * size, cz = rnd.nextDouble() * size;
            double rx = rMin + rnd.nextDouble() * (rMax - rMin);
            double ry = rx * (0.55 + rnd.nextDouble() * 0.45); // a bit flattened, like ore-feature blobs
            double rz = rMin + rnd.nextDouble() * (rMax - rMin);
            int ex = (int) Math.ceil(rx), ey = (int) Math.ceil(ry), ez = (int) Math.ceil(rz);
            for (int dx = -ex; dx <= ex; dx++) {
                for (int dy = -ey; dy <= ey; dy++) {
                    for (int dz = -ez; dz <= ez; dz++) {
                        double fx = (Math.floor(cx) + dx + 0.5 - cx) / rx;
                        double fy = (Math.floor(cy) + dy + 0.5 - cy) / ry;
                        double fz = (Math.floor(cz) + dz + 0.5 - cz) / rz;
                        // ragged edge: a little noise on the radius
                        if (fx * fx + fy * fy + fz * fz > 1.0 - rnd.nextDouble() * 0.25) continue;
                        int x = Math.floorMod((int) Math.floor(cx) + dx, size), y = Math.floorMod((int) Math.floor(cy) + dy, size),
                                z = Math.floorMod((int) Math.floor(cz) + dz, size);
                        pattern[(y * size + z) * size + x] = kind;
                    }
                }
            }
        }
    }

    private static int kind(int x, int y, int z) {
        int k = PATTERN[(((y + SALT_Y) & MASK) << 12) | (((z + SALT_Z) & MASK) << 6) | ((x + SALT_X) & MASK)];
        if (k != 0) return k;
        int bx = Math.floorMod(x + SALT_Z, TILE_B), by = Math.floorMod(y + SALT_X, TILE_B), bz = Math.floorMod(z + SALT_Y, TILE_B);
        return PATTERN_B[(by * TILE_B + bz) * TILE_B + bx];
    }

    /** Vanilla: below Y 0 always deepslate, above Y 8 always stone, a random mix in between. */
    private static boolean deepslateAt(int x, int y, int z) {
        if (y < 0) return true;
        if (y >= 8) return false;
        long h = (x * 0x9E3779B97F4A7C15L) ^ (y * 0xC2B2AE3D27D4EB4FL) ^ (z * 0x165667B19E3779F9L) ^ DITHER_SALT;
        h ^= h >>> 31;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 29;
        double t = (h >>> 11) * 0x1.0p-53;
        return t < 1.0 - y / 8.0;
    }

    /** Fake rock for this block. */
    public static BlockState at(WorldMode mode, int x, int y, int z) {
        int k = kind(x, y, z);
        return switch (mode) {
            case END -> END_STONE;
            case FULL_HIDE -> NETHER[k];
            case GENERIC -> UPPER[k];
            default -> deepslateAt(x, y, z) ? LOWER[k] : UPPER[k];
        };
    }
}
