package dev.guardian.raycastor.paper.engine;

import net.minecraft.core.BlockPos;

import dev.guardian.raycastor.paper.GuardianConfig;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

import java.lang.reflect.Field;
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
        RevealMap map = v.reveal;
        try {
            int cx = chunk.getPos().x, cz = chunk.getPos().z;
            int[] lines = Visibility.chunkSurfaceLines(v, r, cx, cz);
            LevelChunkSection[] sections = buildSections(v, level, r, chunk, map, lines);
            if (sections != chunk.getSections()) {
                int size = 0;
                for (LevelChunkSection section : sections) size += section.getSerializedSize();
                FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer(size));
                try {
                    for (LevelChunkSection section : sections) section.write(buf);
                    byte[] bytes = new byte[buf.writerIndex()];
                    buf.getBytes(0, bytes);
                    BUFFER.set(pkt.getChunkData(), bytes);
                } finally {
                    buf.release();
                }
                rewriteHeightmaps(pkt.getChunkData(), sections, level.getHeight());
            }

            @SuppressWarnings("unchecked")
            List<Object> bes = (List<Object>) BE_DATA.get(pkt.getChunkData());
            int minY = level.getMinY();
            bes.removeIf(info -> {
                try {
                    int xz = BE_XZ.getInt(info);
                    return !showsBlockEntity(sections, minY, xz >> 4, BE_Y.getInt(info), xz & 15);
                } catch (IllegalAccessException e) {
                    return true;
                }
            });
            pkt.getChunkData().getExtraPackets().removeIf(extra -> {
                if (!(extra instanceof ClientboundBlockEntityDataPacket data)) return true;
                BlockPos pos = data.getPos();
                return !showsBlockEntity(sections, minY, pos.getX() & 15, pos.getY(), pos.getZ() & 15);
            });
            if (GuardianConfig.get().hideLight) maskLight(v, map, level, pkt.getLightData(), cx, cz, lines[0]);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Guardian could not rewrite a chunk packet", e);
        }
        return pkt;
    }

    private static boolean showsBlockEntity(LevelChunkSection[] sections, int minY, int x, int y, int z) {
        int section = (y - minY) >> 4;
        return section >= 0 && section < sections.length
                && sections[section].getBlockState(x, y & 15, z).hasBlockEntity();
    }

    /** Heightmaps describe the same terrain as the block payload, including synthetic cover. */
    private static void rewriteHeightmaps(ClientboundLevelChunkPacketData packet, LevelChunkSection[] sections, int height) {
        packet.getHeightmaps().replaceAll((type, raw) -> {
            var opaque = type.isOpaque();
            SimpleBitStorage storage = new SimpleBitStorage(Mth.ceillog2(height + 1), 256);
            boolean[] candidates = new boolean[sections.length];
            for (int i = 0; i < sections.length; i++) candidates[i] = sections[i].maybeHas(opaque);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    column:
                    for (int i = sections.length - 1; i >= 0; i--) {
                        if (!candidates[i]) continue;
                        LevelChunkSection section = sections[i];
                        for (int y = 15; y >= 0; y--) {
                            if (!opaque.test(section.getBlockState(x, y, z))) continue;
                            storage.set(x + (z << 4), (i << 4) + y + 1);
                            break column;
                        }
                    }
                }
            }
            return storage.getRaw();
        });
    }

    public static LevelChunkSection[] buildSections(PlayerView v, ServerLevel level, BlockReader reader, LevelChunk chunk) {
        return buildSections(v, level, reader, chunk, v.reveal,
                Visibility.chunkSurfaceLines(v, reader, chunk.getPos().x, chunk.getPos().z));
    }

    private static LevelChunkSection[] buildSections(PlayerView v, ServerLevel level, BlockReader reader, LevelChunk chunk,
                                                    RevealMap map, int[] lines) {
        LevelChunkSection[] src = chunk.getSections();
        if (!v.active()) return src;
        LevelChunkSection[] out = src;
        int bottomSection = level.getMinSectionY();
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        boolean base = Visibility.sealedBase(map);
        PalettedContainer<Holder<Biome>> maskBiomes = null;
        if (GuardianConfig.get().hideCaveBiomes) {
            if (base) {
                var biome = switch (v.mode) {
                    case FULL_HIDE -> Biomes.NETHER_WASTES;
                    case END -> Biomes.THE_END;
                    default -> Biomes.PLAINS;
                };
                maskBiomes = new PalettedContainer<>(level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(biome),
                        level.palettedContainerFactory().biomeStrategy());
            } else {
                int surfaceTop = reader.columnTop((cx << 4) + 8, (cz << 4) + 8);
                maskBiomes = surfaceBiomes(src, bottomSection, surfaceTop);
            }
        }
        for (int i = 0; i < src.length; i++) {
            LevelChunkSection section = buildSection(v, map, level, reader, src[i], cx, bottomSection + i, cz, lines, maskBiomes);
            if (section == src[i]) continue;
            if (out == src) out = src.clone();
            out[i] = section;
        }
        var honeypot = v.effective().honeypot;
        if (honeypot != null && !base) {
            for (var e : honeypot.long2ObjectEntrySet()) {
                long pos = e.getLongKey();
                int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
                if (x >> 4 != cx || z >> 4 != cz) continue;
                int i = (y >> 4) - bottomSection;
                if (i < 0 || i >= out.length) continue;
                if (out == src) out = src.clone();
                if (out[i] == src[i]) out[i] = src[i].copy();
                out[i].setBlockState(x & 15, y & 15, z & 15, e.getValue(), false);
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
                                                  PalettedContainer<Holder<Biome>> maskBiomes) {
        int minY = sy << 4, maxY = minY + 15;
        int bx = cx << 4, bz = cz << 4;
        byte[] arr = map == null ? null : map.section(SectionPos.asLong(cx, sy, cz));
        boolean hidTop = Visibility.isHiddenZone(v, maxY), hidBottom = Visibility.isHiddenZone(v, minY);
        int minLine = lines[0];
        boolean underSurface = minLine != BlockReader.UNKNOWN && maxY < minLine;
        boolean base = Visibility.sealedBase(map);
        var ownBiomes = biomes(orig);
        if (base || (hidTop && hidBottom) || underSurface) {
            var palette = base || arr == null ? biomesFor(ownBiomes, maskBiomes) : ownBiomes;
            boolean solid = base || underSurface && !(hidTop && hidBottom) || GuardianConfig.get().hiddenZoneSolid;
            LevelChunkSection out = solid
                    ? filled(v, level, bx, minY, bz, palette, !base && GuardianConfig.get().naturalFill)
                    : new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(), palette);
            if (arr == null) return out;
            for (int idx = 0; idx < 4096; idx++) {
                if (arr[idx] == 0 || (base && arr[idx] > 2)) continue;
                int x = idx & 15, z = (idx >> 4) & 15, y = idx >> 8;
                BlockState real = orig.getBlockState(x, y, z);
                BlockState view = base ? real : Visibility.viewStateAtDepth(v, map, r, bx + x, minY + y, bz + z, real, arr[idx] - 1);
                if (out.getBlockState(x, y, z) != view) out.setBlockState(x, y, z, view, false);
            }
            return out;
        }

        boolean surfaceMixed = minLine != BlockReader.UNKNOWN && minY < lines[1];
        boolean endMixed = v.mode == WorldMode.END && GuardianConfig.get().endProtection;
        boolean perCell = hidTop != hidBottom || surfaceMixed || endMixed;
        if (!perCell && !orig.maybeHas(BlockRules::isHideable)) return orig;

        LevelChunkSection out = null;
        for (int idx = 0; idx < 4096; idx++) {
            int x = idx & 15, z = (idx >> 4) & 15, y = idx >> 8;
            BlockState real = orig.getBlockState(x, y, z);
            BlockState view = perCell || BlockRules.isHideable(real)
                    ? Visibility.viewStateAtDepth(v, map, r, bx + x, minY + y, bz + z, real, arr == null ? -1 : arr[idx] - 1)
                    : real;
            if (out == null && view != real) {
                // Starting with a fresh palette keeps replaced block IDs out of the serialized palette.
                out = new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(), ownBiomes);
                for (int prior = 0; prior < idx; prior++) {
                    int px = prior & 15, pz = (prior >> 4) & 15, py = prior >> 8;
                    BlockState state = orig.getBlockState(px, py, pz);
                    if (state != BlockRules.AIR) out.setBlockState(px, py, pz, state, false);
                }
            }
            if (out != null && view != BlockRules.AIR) out.setBlockState(x, y, z, view, false);
        }
        return out == null ? orig : out;
    }

    /** A section completely made of fake rock (natural-looking when naturalFill is on). */
    private static LevelChunkSection filled(PlayerView v, ServerLevel level, int bx, int minY, int bz, PalettedContainer<Holder<Biome>> biomes, boolean natural) {
        BlockState base = BlockRules.solidFiller(v.mode, minY + 15);
        LevelChunkSection out = new LevelChunkSection(
                new PalettedContainer<>(base, level.palettedContainerFactory().blockStatesStrategy()), biomes);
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

    private static PalettedContainer<Holder<Biome>> biomesFor(PalettedContainer<Holder<Biome>> own,
                                                             PalettedContainer<Holder<Biome>> surface) {
        return surface != null ? surface : own;
    }

    /** Light masks are changed only on packet data owned by this client. */
    public static void maskLight(PlayerView v, ServerLevel level, BlockReader r, ClientboundLightUpdatePacketData data, int cx, int cz) {
        maskLight(v, v.reveal, level, data, cx, cz, Visibility.chunkSurfaceLines(v, r, cx, cz)[0]);
    }

    private static void maskLight(PlayerView v, RevealMap map, ServerLevel level, ClientboundLightUpdatePacketData data,
                                  int cx, int cz, int minLine) {
        if (!v.active()) return;
        int first = level.getMinSectionY() - 1;
        maskOne(v, map, data.getSkyYMask(), data.getEmptySkyYMask(), data.getSkyUpdates(), first, cx, cz, minLine);
        maskOne(v, map, data.getBlockYMask(), data.getEmptyBlockYMask(), data.getBlockUpdates(), first, cx, cz, minLine);
    }

    public static boolean anyLightHidden(PlayerView v, ServerLevel level, BlockReader r, BitSet sections, int cx, int cz) {
        RevealMap map = v.reveal;
        if (Visibility.sealedBase(map)) return !sections.isEmpty();
        int first = level.getMinSectionY() - 1;
        int minLine = Visibility.chunkSurfaceLines(v, r, cx, cz)[0];
        for (int i = sections.nextSetBit(0); i >= 0; i = sections.nextSetBit(i + 1)) {
            if (Visibility.isLightSectionHidden(v, map, cx, first + i, cz, minLine)) return true;
        }
        return false;
    }

    private static void maskOne(PlayerView v, RevealMap map, BitSet inited, BitSet empty, List<byte[]> nibbles,
                                int first, int cx, int cz, int minLine) {
        var updates = nibbles.listIterator();
        for (int i = inited.nextSetBit(0); i >= 0; i = inited.nextSetBit(i + 1)) {
            byte[] data = updates.next();
            if (Visibility.isLightSectionHidden(v, map, cx, first + i, cz, minLine)) {
                inited.clear(i);
                empty.set(i);
                updates.remove();
            } else if (Visibility.sealedBase(map)) {
                byte[] revealed = map.section(SectionPos.asLong(cx, first + i, cz));
                updates.set(maskNibbles(data, revealed));
            }
        }
    }

    static byte[] maskNibbles(byte[] original, byte[] revealed) {
        byte[] masked = new byte[original.length];
        for (int i = 0; i < original.length; i++) {
            int cell = i << 1;
            int bits = 0;
            if (revealed[cell] == 1 || revealed[cell] == 2) bits |= 0x0F;
            if (revealed[cell + 1] == 1 || revealed[cell + 1] == 2) bits |= 0xF0;
            masked[i] = (byte) (original[i] & bits);
        }
        return masked;
    }
}
