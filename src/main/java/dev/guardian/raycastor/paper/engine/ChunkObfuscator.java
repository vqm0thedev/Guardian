package dev.guardian.raycastor.paper.engine;

import net.minecraft.core.BlockPos;

import dev.guardian.raycastor.paper.GuardianConfig;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Builds the per-player version of a chunk packet: sections, biomes, block entities and light. Any thread. */
public final class ChunkObfuscator {
    private ChunkObfuscator() {}

    private static final Field BUFFER, BE_DATA, BE_XZ, BE_Y;

    static {
        try {
            BUFFER = ClientboundLevelChunkPacketData.class.getDeclaredField("buffer");
            BUFFER.setAccessible(true);
            BE_DATA = ClientboundLevelChunkPacketData.class.getDeclaredField("blockEntitiesData");
            BE_DATA.setAccessible(true);
            Class<?> info = Class.forName(ClientboundLevelChunkPacketData.class.getName() + "$BlockEntityInfo");
            BE_XZ = info.getDeclaredField("packedXZ");
            BE_XZ.setAccessible(true);
            BE_Y = info.getDeclaredField("y");
            BE_Y.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** A brand-new chunk packet for this player (never mutates a packet someone else may hold). */
    public static ClientboundLevelChunkWithLightPacket build(PlayerView v, ServerLevel level, LevelChunk chunk, BlockReader r) {
        ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, false);
        if (!v.active()) return pkt;
        try {
            LevelChunkSection[] sections = buildSections(v, level, r, chunk);
            int size = 0;
            for (LevelChunkSection s : sections) size += s.getSerializedSize();
            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(size));
            for (LevelChunkSection s : sections) s.write(buf);
            byte[] bytes = new byte[buf.writerIndex()];
            buf.getBytes(0, bytes);
            BUFFER.set(pkt.getChunkData(), bytes);

            @SuppressWarnings("unchecked")
            List<Object> bes = (List<Object>) BE_DATA.get(pkt.getChunkData());
            int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
            bes.removeIf(info -> {
                try {
                    int xz = BE_XZ.getInt(info), y = BE_Y.getInt(info);
                    int x = bx + (xz >> 4), z = bz + (xz & 15);
                    BlockState real = r.get(x, y, z);
                    return real == null || Visibility.viewState(v, v.reveal, r, x, y, z, real) != real;
                } catch (IllegalAccessException e) {
                    return true;
                }
            });
            if (GuardianConfig.get().hideLight) maskLight(v, level, r, pkt.getLightData(), chunk.getPos().x, chunk.getPos().z);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Guardian could not rewrite a chunk packet", e);
        }
        return pkt;
    }

    public static LevelChunkSection[] buildSections(PlayerView v, ServerLevel level, BlockReader reader, LevelChunk chunk) {
        LevelChunkSection[] src = chunk.getSections();
        LevelChunkSection[] out = new LevelChunkSection[src.length];
        int bottomSection = level.getMinSectionY();
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        RevealMap map = v.reveal;
        int[] lines = Visibility.chunkSurfaceLines(v, reader, cx, cz);
        int surfaceTop = reader.columnTop((cx << 4) + 8, (cz << 4) + 8);
        PalettedContainer<Holder<Biome>> surfaceBiomes = surfaceBiomes(src, bottomSection, surfaceTop);
        for (int i = 0; i < src.length; i++) {
            out[i] = buildSection(v, map, level, reader, src[i], cx, bottomSection + i, cz, lines, surfaceBiomes, surfaceTop);
        }
        var honeypot = v.effective().honeypot;
        if (honeypot != null) {
            int bx = cx << 4, bz = cz << 4;
            for (var e : honeypot.long2ObjectEntrySet()) {
                long pos = e.getLongKey();
                int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
                if (x >> 4 != cx || z >> 4 != cz) continue;
                int i = (y >> 4) - bottomSection;
                if (i < 0 || i >= out.length || out[i] == null) continue;
                if (out[i] == src[i]) out[i] = src[i].copy(); // never write into the real world
                out[i].setBlockState(x - bx, y & 15, z - bz, e.getValue(), false);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<Holder<Biome>> biomes(LevelChunkSection s) {
        PalettedContainerRO<Holder<Biome>> b = s.getBiomes();
        return b instanceof PalettedContainer<?> pc ? (PalettedContainer<Holder<Biome>>) pc : null;
    }

    private static PalettedContainer<Holder<Biome>> surfaceBiomes(LevelChunkSection[] src, int bottomSection, int top) {
        if (!GuardianConfig.get().hideCaveBiomes) return null;
        if (top == BlockReader.UNKNOWN) return null;
        int idx = Math.max(0, Math.min(src.length - 1, (top >> 4) - bottomSection));
        return src[idx] == null ? null : biomes(src[idx]);
    }

    private static LevelChunkSection buildSection(PlayerView v, RevealMap map, ServerLevel level, BlockReader r,
                                                  LevelChunkSection orig, int cx, int sy, int cz, int[] lines,
                                                  PalettedContainer<Holder<Biome>> surfaceBiomes, int surfaceTop) {
        if (orig == null) return null;
        int minY = sy << 4, maxY = minY + 15;
        int bx = cx << 4, bz = cz << 4;
        boolean openTerrain = v.openTerrain;
        if (openTerrain) {
            // real blocks, but below the surface the biome palette stays the surface one: same seed-protection story
            // as every other path (a client must not read cave/deep-dark biome grids out of the real blocks)
            if (surfaceBiomes == null || surfaceTop == BlockReader.UNKNOWN || sy >= (surfaceTop >> 4)) return orig;
            return new LevelChunkSection(orig.getStates().copy(), surfaceBiomes);
        }
        byte[] arr = map == null ? null : map.section(SectionPos.asLong(cx, sy, cz));
        boolean hidTop = Visibility.isHiddenZone(v, maxY), hidBottom = Visibility.isHiddenZone(v, minY);
        boolean voidFill = Visibility.voidBehindShell(v, map);
        PalettedContainer<Holder<Biome>> ownBiomes = biomes(orig);

        if (hidTop && hidBottom && !voidFill) {
            // solid (default): rock, so no sky shows through and the client never floods caves with sunlight
            boolean solid = GuardianConfig.get().hiddenZoneSolid;
            LevelChunkSection out = solid
                    ? filled(v, level, bx, minY, bz, biomesFor(ownBiomes, arr, surfaceBiomes))
                    : new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(), biomesFor(ownBiomes, arr, surfaceBiomes));
            if (arr == null) return out;
            for (int idx = 0; idx < 4096; idx++) {
                if (arr[idx] == 0) continue;
                int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
                BlockState real = orig.getBlockState(lx, ly, lz);
                if (!solid && real.isAir()) continue;
                BlockState view = Visibility.viewState(v, map, r, bx + lx, minY + ly, bz + lz, real);
                if (solid || !view.isAir()) out.setBlockState(lx, ly, lz, view, false);
            }
            return out;
        }
        if (hidTop && hidBottom) {
            // enclosed base: the section starts as void and only the flood-cast-revealed cells exist
            LevelChunkSection out = new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(),
                    biomesFor(ownBiomes, arr, surfaceBiomes));
            if (arr == null) return out;
            for (int idx = 0; idx < 4096; idx++) {
                if (arr[idx] == 0) continue;
                int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
                BlockState real = orig.getBlockState(lx, ly, lz);
                if (real.isAir()) continue;
                out.setBlockState(lx, ly, lz, Visibility.viewState(v, map, r, bx + lx, minY + ly, bz + lz, real), false);
            }
            return out;
        }

        int minLine = lines[0];
        if (minLine != BlockReader.UNKNOWN && maxY < minLine) {
            LevelChunkSection out = voidFill
                    ? new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(),
                            biomesFor(ownBiomes, arr, surfaceBiomes))
                    : filled(v, level, bx, minY, bz, biomesFor(ownBiomes, arr, surfaceBiomes));
            if (arr != null) {
                for (int idx = 0; idx < 4096; idx++) {
                    if (arr[idx] == 0) continue;
                    int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
                    BlockState real = orig.getBlockState(lx, ly, lz);
                    if (voidFill && real.isAir()) continue;
                    out.setBlockState(lx, ly, lz, Visibility.viewState(v, map, r, bx + lx, minY + ly, bz + lz, real), false);
                }
            }
            return out;
        }

        boolean surfaceMixed = minLine != BlockReader.UNKNOWN && minY < lines[1];
        boolean endMixed = v.mode == WorldMode.END && GuardianConfig.get().endProtection;
        boolean perCell = hidTop != hidBottom || surfaceMixed || endMixed || voidFill;
        if (orig.hasOnlyAir()) return orig;
        if (!perCell && !orig.maybeHas(BlockRules::isHideable)) return orig;

        LevelChunkSection out = null;
        for (int idx = 0; idx < 4096; idx++) {
            int lx = idx & 15, lz = (idx >> 4) & 15, ly = idx >> 8;
            BlockState real = orig.getBlockState(lx, ly, lz);
            if (!perCell && !BlockRules.isHideable(real)) continue;
            if (voidFill && real.isAir()) continue;
            BlockState view = Visibility.viewState(v, map, r, bx + lx, minY + ly, bz + lz, real);
            if (view != real) {
                if (out == null) out = orig.copy();
                out.setBlockState(lx, ly, lz, view, false);
            }
        }
        return out == null ? orig : out;
    }

    /** A section completely made of fake rock (natural-looking when naturalFill is on). */
    private static LevelChunkSection filled(PlayerView v, ServerLevel level, int bx, int minY, int bz, PalettedContainer<Holder<Biome>> biomes) {
        BlockState base = BlockRules.solidFiller(v.mode, minY + 15);
        LevelChunkSection out = new LevelChunkSection(
                new PalettedContainer<>(base, level.palettedContainerFactory().blockStatesStrategy()), biomes);
        boolean natural = GuardianConfig.get().naturalFill;
        for (int ly = 0; ly < 16; ly++) {
            int y = minY + ly;
            if (!natural) {
                BlockState f = BlockRules.solidFiller(v.mode, y);
                if (f == base) continue;
                for (int lz = 0; lz < 16; lz++) for (int lx = 0; lx < 16; lx++) out.setBlockState(lx, ly, lz, f, false);
                continue;
            }
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    BlockState f = NaturalFill.at(v.mode, bx + lx, y, bz + lz);
                    if (f != base) out.setBlockState(lx, ly, lz, f, false);
                }
            }
        }
        return out;
    }

    private static PalettedContainer<Holder<Biome>> biomesFor(PalettedContainer<Holder<Biome>> own, byte[] revealed,
                                                             PalettedContainer<Holder<Biome>> surface) {
        return revealed == null && surface != null ? surface : own;
    }

    /** Light of hidden sections becomes "empty" (all zero). Only on a light data instance owned by this player. */
    public static void maskLight(PlayerView v, ServerLevel level, BlockReader r, ClientboundLightUpdatePacketData data, int cx, int cz) {
        if (!v.active()) return;
        int first = level.getMinSectionY() - 1;
        int minLine = Visibility.chunkSurfaceLines(v, r, cx, cz)[0];
        maskOne(v, data.getSkyYMask(), data.getEmptySkyYMask(), data.getSkyUpdates(), first, cx, cz, minLine);
        maskOne(v, data.getBlockYMask(), data.getEmptyBlockYMask(), data.getBlockUpdates(), first, cx, cz, minLine);
    }

    public static boolean anyLightHidden(PlayerView v, ServerLevel level, BlockReader r, BitSet sections, int cx, int cz) {
        int first = level.getMinSectionY() - 1;
        int minLine = Visibility.chunkSurfaceLines(v, r, cx, cz)[0];
        for (int i = sections.nextSetBit(0); i >= 0; i = sections.nextSetBit(i + 1)) {
            if (Visibility.isLightSectionHidden(v, cx, first + i, cz, minLine)) return true;
        }
        return false;
    }

    private static void maskOne(PlayerView v, BitSet inited, BitSet empty, List<byte[]> nibbles,
                                int first, int cx, int cz, int minLine) {
        if (inited.isEmpty()) return;
        List<byte[]> kept = new ArrayList<>(nibbles.size());
        int n = 0;
        boolean changed = false;
        for (int i = inited.nextSetBit(0); i >= 0; i = inited.nextSetBit(i + 1)) {
            byte[] nib = n < nibbles.size() ? nibbles.get(n) : null;
            n++;
            if (Visibility.isLightSectionHidden(v, cx, first + i, cz, minLine)) {
                inited.clear(i);
                empty.set(i);
                changed = true;
            } else if (nib != null) {
                kept.add(nib);
            }
        }
        if (changed) {
            nibbles.clear();
            nibbles.addAll(kept);
        }
    }
}
