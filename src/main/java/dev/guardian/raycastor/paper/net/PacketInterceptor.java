package dev.guardian.raycastor.paper.net;

import com.google.common.collect.MapMaker;
import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import dev.guardian.raycastor.paper.engine.BlockReader;
import dev.guardian.raycastor.paper.engine.BlockRules;
import dev.guardian.raycastor.paper.engine.ChunkObfuscator;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.PlayerView;
import dev.guardian.raycastor.paper.engine.Raycast;
import dev.guardian.raycastor.paper.engine.Visibility;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Netty outbound handler on every player connection: the Paper equivalent of the Fabric packet mixin.
 * Runs on the connection's event-loop thread; only reads already-loaded chunks (Paper's chunk map is concurrent).
 */
public final class PacketInterceptor extends ChannelDuplexHandler {
    public static final String NAME = "guardian_raycastor";

    /** Packets Guardian built itself: pass straight through. Weak identity keys: nothing leaks if one is never sent. */
    private static final Map<Object, Boolean> TRUSTED = new MapMaker().weakKeys().makeMap();

    /** Unknown until the player joins (the login packet goes out before that: only the seed rewrite applies). */
    private volatile UUID uuid;

    private PacketInterceptor(UUID uuid) {
        this.uuid = uuid;
    }

    /** Every new connection gets a handler as soon as its pipeline exists (catches the login packet). */
    public static void initialize(Channel ch) {
        if (ch.pipeline().get("packet_handler") != null && ch.pipeline().get(NAME) == null) {
            ch.pipeline().addBefore("packet_handler", NAME, new PacketInterceptor(null));
        }
    }

    // ------------------------------------------------------------------ install / remove (PlugManX safe)

    private static Channel channel(Player p) {
        return ((CraftPlayer) p).getHandle().connection.connection.channel;
    }

    public static void inject(Player p) {
        Channel ch = channel(p);
        if (ch == null) return;
        GuardianPlugin.instance().trackChannel(ch);
        UUID id = p.getUniqueId();
        ch.eventLoop().execute(() -> {
            if (ch.pipeline().get(NAME) instanceof PacketInterceptor existing) {
                existing.uuid = id; // installed at connection time: just bind it to the player
            } else if (ch.pipeline().get("packet_handler") != null) {
                ch.pipeline().addBefore("packet_handler", NAME, new PacketInterceptor(id));
            }
        });
    }

    public static void uninject(Player p) {
        try {
            Channel ch = channel(p);
            if (ch == null) return;
            ch.eventLoop().submit(() -> {
                if (ch.pipeline().get(NAME) != null) ch.pipeline().remove(NAME);
            }).await(2000);
        } catch (Exception e) {
            GuardianPlugin.LOGGER.warn("Could not remove Guardian handler from {}", p.getName());
        }
    }

    /** Send a packet Guardian already made safe for this player. */
    public static void sendTrusted(PlayerView v, Packet<?> packet) {
        TRUSTED.put(packet, Boolean.TRUE);
        v.handle().connection.send(packet);
    }

    // ------------------------------------------------------------------ filtering

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof Packet<?> packet) {
            Object out;
            try {
                out = filter(packet);
            } catch (Throwable t) {
                // recovery: never let a half-filtered world packet through; rebuild this player's view instead
                UUID id = uuid;
                GuardianManager.reportError(id == null ? null : GuardianManager.get(id), t);
                out = packet instanceof ClientboundLevelChunkWithLightPacket || packet instanceof ClientboundBlockUpdatePacket
                        || packet instanceof ClientboundSectionBlocksUpdatePacket ? null : packet;
                if (id == null) GuardianPlugin.LOGGER.error("Guardian packet filter failed", t);
            }
            if (out == null) {
                promise.setSuccess();
                return;
            }
            msg = out;
        }
        super.write(ctx, msg, promise);
    }

    private Packet<?> filter(Packet<?> packet) {
        if (GuardianConfig.get().seedProtection) {
            // SeedCrackerX & co. need the hashed seed to turn a structure seed into the world seed: give them a fake one
            if (packet instanceof net.minecraft.network.protocol.game.ClientboundLoginPacket l) {
                return new net.minecraft.network.protocol.game.ClientboundLoginPacket(l.playerId(), l.hardcore(), l.levels(),
                        l.maxPlayers(), l.chunkRadius(), l.simulationDistance(), l.reducedDebugInfo(), l.showDeathScreen(),
                        l.doLimitedCrafting(), fakeSeed(l.commonPlayerSpawnInfo()), l.enforcesSecureChat());
            }
            if (packet instanceof net.minecraft.network.protocol.game.ClientboundRespawnPacket r) {
                return new net.minecraft.network.protocol.game.ClientboundRespawnPacket(fakeSeed(r.commonPlayerSpawnInfo()), r.dataToKeep());
            }
        }
        UUID id = uuid;
        if (id == null) return packet;
        PlayerView v = GuardianManager.get(id);
        if (v == null) return packet;
        if (TRUSTED.remove(packet) != null) {
            if (packet instanceof ClientboundLevelChunkWithLightPacket c) v.sentChunks.add(ChunkPos.asLong(c.getX(), c.getZ()));
            return packet;
        }
        if (packet instanceof ClientboundChunksBiomesPacket b && (GuardianConfig.get().hideCaveBiomes || GuardianConfig.get().seedProtection)) {
            return filterBiomes(v, b);
        }
        if (packet instanceof ClientboundForgetLevelChunkPacket f) {
            v.sentChunks.remove(f.pos().toLong());
            v.resendPending.remove(f.pos().toLong());
            return packet;
        }
        if (!v.culledIds.isEmpty()) {
            // anti-ESP at packet level: nothing about a culled entity reaches this client
            Packet<?> e = dropCulled(v, packet);
            if (e != packet) return e;
        }
        GuardianManager.netSyncWorld(v);
        ServerLevel level = GuardianManager.level(v.player.getWorld());
        if (packet instanceof ClientboundLevelChunkWithLightPacket c) {
            if (!v.active()) {
                v.sentChunks.add(ChunkPos.asLong(c.getX(), c.getZ()));
                return packet;
            }
            LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(c.getX(), c.getZ());
            if (chunk == null) return null; // cannot make it safe: do not leak it
            GuardianManager.ensureReveal(v, level);
            ClientboundLevelChunkWithLightPacket built = ChunkObfuscator.build(v, level, chunk, BlockReader.live(level));
            v.sentChunks.add(ChunkPos.asLong(c.getX(), c.getZ()));
            return built;
        }
        if (!v.active()) return packet;
        return filterIn(v, level, BlockReader.live(level), packet);
    }

    /**
     * Biome data is a seed-cracking oracle: exact biome layouts let tools recover the world seed. A chunk the player
     * can actually see keeps its biomes (colours stay correct); every chunk Guardian is hiding loses its biome update.
     */
    private static Packet<?> filterBiomes(PlayerView v, ClientboundChunksBiomesPacket packet) {
        if (!v.active()) return packet;
        if (GuardianConfig.get().hideCaveBiomes) return null;
        List<ClientboundChunksBiomesPacket.ChunkBiomeData> out = new ArrayList<>(packet.chunkBiomeData().size());
        boolean changed = false;
        for (ClientboundChunksBiomesPacket.ChunkBiomeData data : packet.chunkBiomeData()) {
            if (GuardianManager.chunkKnown(v, data.pos().x, data.pos().z)) {
                out.add(data);
            } else {
                changed = true;
            }
        }
        if (!changed) return packet;
        return out.isEmpty() ? null : new ClientboundChunksBiomesPacket(out);
    }

    /** One interceptor = one connection: the rotated hash is stable for the session, fresh on every login. */
    private final long joinHash = new java.security.SecureRandom().nextLong();

    private long fakeHash() {
        GuardianConfig cfg = GuardianConfig.get();
        return cfg.rotateSeedHash ? joinHash : cfg.fakeSeedHash;
    }

    private net.minecraft.network.protocol.game.CommonPlayerSpawnInfo fakeSeed(net.minecraft.network.protocol.game.CommonPlayerSpawnInfo i) {
        return new net.minecraft.network.protocol.game.CommonPlayerSpawnInfo(i.dimensionType(), i.dimension(),
                fakeHash(), i.gameType(), i.previousGameType(), i.isDebug(), i.isFlat(),
                i.lastDeathLocation(), i.portalCooldown(), i.seaLevel());
    }

    @SuppressWarnings("unchecked")
    private static Packet<?> dropCulled(PlayerView v, Packet<?> packet) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
            boolean changed = false;
            for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                int id = EntityPackets.entityId(sub);
                if (id >= 0 && v.culledIds.contains(id)) {
                    changed = true;
                    continue;
                }
                out.add(sub);
            }
            if (!changed) return packet;
            return out.isEmpty() ? null : new ClientboundBundlePacket(out);
        }
        int id = EntityPackets.entityId(packet);
        return id >= 0 && v.culledIds.contains(id) ? null : packet;
    }

    @SuppressWarnings("unchecked")
    private Packet<?> filterIn(PlayerView v, ServerLevel level, BlockReader r, Packet<?> packet) {
        GuardianConfig cfg = GuardianConfig.get();

        if (packet instanceof ClientboundBlockUpdatePacket p) return blockUpdate(v, level, r, p, cfg);
        if (packet instanceof ClientboundSectionBlocksUpdatePacket p) return sectionUpdate(v, level, r, p, cfg);
        if (packet instanceof ClientboundBlockEntityDataPacket p) return blockAt(v, r, p.getPos()) ? p : null;
        if (packet instanceof ClientboundLightUpdatePacket p) return cfg.hideLight ? light(v, level, r, p) : p;
        if (cfg.hideBlockEvents) {
            if (packet instanceof ClientboundBlockEventPacket p) return blockAt(v, r, p.getPos()) ? p : null;
            if (packet instanceof ClientboundBlockDestructionPacket p) return blockAt(v, r, p.getPos()) ? p : null;
            if (packet instanceof ClientboundLevelEventPacket p) return levelEvent(v, r, p);
            if (packet instanceof ClientboundLevelParticlesPacket p) {
                BlockPos pos = BlockPos.containing(p.getX(), p.getY(), p.getZ());
                return Visibility.isHiddenCell(v, r, pos.getX(), pos.getY(), pos.getZ()) ? null : p;
            }
        }
        if (cfg.hideExplosions && packet instanceof ClientboundExplodePacket p) {
            BlockPos pos = BlockPos.containing(p.center());
            if (p.playerKnockback().isEmpty() && Visibility.isHiddenCell(v, r, pos.getX(), pos.getY(), pos.getZ())) return null;
            return p;
        }
        if (cfg.hideSounds && packet instanceof ClientboundSoundPacket p) return sound(v, r, p, cfg);
        if (packet instanceof ClientboundBundlePacket bundle) {
            List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
            boolean changed = false;
            for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                Packet<?> f = filter(sub);
                if (f != sub) changed = true;
                if (f != null) out.add((Packet<? super ClientGamePacketListener>) f);
            }
            if (!changed) return bundle;
            return out.isEmpty() ? null : new ClientboundBundlePacket(out);
        }
        return packet;
    }

    private static boolean blockAt(PlayerView v, BlockReader r, BlockPos pos) {
        if (Visibility.isHiddenCell(v, r, pos.getX(), pos.getY(), pos.getZ())) return false;
        BlockState real = r.get(pos.getX(), pos.getY(), pos.getZ());
        return real != null && Visibility.viewState(v, v.reveal, r, pos.getX(), pos.getY(), pos.getZ(), real) == real;
    }

    private static boolean withholdGrowth(PlayerView v, ServerLevel level, BlockReader r, BlockPos pos, BlockState state, GuardianConfig cfg) {
        if (!cfg.hideGrowth || !BlockRules.isGrowth(state)) return false;
        if (GuardianManager.isInSight(v, level, r, pos)) return false;
        synchronized (v.staleGrowth) {
            if (v.staleGrowth.size() < 8192) v.staleGrowth.add(pos.asLong());
        }
        return true;
    }

    private static Packet<?> blockUpdate(PlayerView v, ServerLevel level, BlockReader r, ClientboundBlockUpdatePacket p, GuardianConfig cfg) {
        BlockPos pos = p.getPos();
        GuardianManager.noteBlockChange(v, pos, p.getBlockState());
        if (Visibility.isHiddenCell(v, r, pos.getX(), pos.getY(), pos.getZ())) return null;
        BlockState view = Visibility.viewState(v, v.reveal, r, pos.getX(), pos.getY(), pos.getZ(), p.getBlockState());
        if (view == p.getBlockState() && withholdGrowth(v, level, r, pos, view, cfg)) return null;
        return view == p.getBlockState() ? p : new ClientboundBlockUpdatePacket(pos, view);
    }

    private static Packet<?> sectionUpdate(PlayerView v, ServerLevel level, BlockReader r, ClientboundSectionBlocksUpdatePacket p, GuardianConfig cfg) {
        Short2ObjectOpenHashMap<BlockState> kept = new Short2ObjectOpenHashMap<>();
        SectionPos[] sec = new SectionPos[1];
        boolean[] changed = new boolean[1];
        p.runUpdates((pos, state) -> {
            BlockPos imm = pos.immutable();
            if (sec[0] == null) sec[0] = SectionPos.of(imm);
            GuardianManager.noteBlockChange(v, imm, state);
            if (Visibility.isHiddenCell(v, r, imm.getX(), imm.getY(), imm.getZ())) {
                changed[0] = true;
                return;
            }
            BlockState view = Visibility.viewState(v, v.reveal, r, imm.getX(), imm.getY(), imm.getZ(), state);
            if (view == state && withholdGrowth(v, level, r, imm, state, cfg)) {
                changed[0] = true;
                return;
            }
            if (view != state) changed[0] = true;
            kept.put(SectionPos.sectionRelativePos(imm), view);
        });
        if (!changed[0]) return p;
        if (kept.isEmpty()) return null;
        return new ClientboundSectionBlocksUpdatePacket(sec[0], kept);
    }

    private static Packet<?> light(PlayerView v, ServerLevel level, BlockReader r, ClientboundLightUpdatePacket p) {
        ClientboundLightUpdatePacketData d = p.getLightData();
        int cx = p.getX(), cz = p.getZ();
        BitSet sky = (BitSet) d.getSkyYMask().clone();
        sky.or(d.getEmptySkyYMask());
        BitSet block = (BitSet) d.getBlockYMask().clone();
        block.or(d.getEmptyBlockYMask());
        BitSet all = (BitSet) sky.clone();
        all.or(block);
        if (!ChunkObfuscator.anyLightHidden(v, level, r, all, cx, cz)) return p;
        ClientboundLightUpdatePacket copy = new ClientboundLightUpdatePacket(new ChunkPos(cx, cz), level.getLightEngine(), sky, block);
        ChunkObfuscator.maskLight(v, level, r, copy.getLightData(), cx, cz);
        return copy;
    }

    private static Packet<?> levelEvent(PlayerView v, BlockReader r, ClientboundLevelEventPacket p) {
        if (p.isGlobalEvent()) return p;
        BlockPos pos = p.getPos();
        if (Visibility.isHiddenCell(v, r, pos.getX(), pos.getY(), pos.getZ())) return null;
        if (p.getType() == LevelEvent.PARTICLES_DESTROY_BLOCK) {
            BlockState broken = Block.stateById(p.getData());
            BlockState shown = Visibility.viewState(v, v.reveal, r, pos.getX(), pos.getY(), pos.getZ(), broken);
            if (shown != broken) {
                if (shown.isAir()) return null;
                return new ClientboundLevelEventPacket(p.getType(), pos, Block.getId(shown), false);
            }
        }
        return p;
    }

    private static Packet<?> sound(PlayerView v, BlockReader r, ClientboundSoundPacket p, GuardianConfig cfg) {
        double x = p.getX(), y = p.getY(), z = p.getZ();
        BlockPos pos = BlockPos.containing(x, y, z);
        if (Visibility.isHiddenCell(v, r, pos.getX(), pos.getY(), pos.getZ())) return null;
        SoundSource cat = p.getSource();
        boolean worldSound = cat == SoundSource.BLOCKS || cat == SoundSource.PLAYERS || cat == SoundSource.HOSTILE || cat == SoundSource.NEUTRAL;
        if (worldSound && cfg.undergroundSeparation && v.mode == dev.guardian.raycastor.paper.engine.WorldMode.SPLIT && !v.deep && cfg.surfaceHiding) {
            int top = r.surfaceTop(pos.getX(), pos.getZ());
            double close = cfg.undergroundCloseDistance;
            if (top != BlockReader.UNKNOWN && v.handle().getEyePosition().distanceToSqr(x, y, z) > close * close) {
                boolean sourceUnder = y < top - cfg.undergroundDepth;
                if (sourceUnder == v.aboveGround) return null;
            }
        }
        if (cfg.occludedSoundFuzz <= 0) return p;
        if (cat != SoundSource.BLOCKS && cat != SoundSource.PLAYERS && cat != SoundSource.HOSTILE && cat != SoundSource.NEUTRAL) return p;
        Vec3 eye = v.handle().getEyePosition();
        double d2 = eye.distanceToSqr(x, y, z);
        if (d2 < 16) return p;
        Vec3 src = new Vec3(x, y, z);
        if (Raycast.isClear(r, eye, src)) return p;
        // deep behind rock (villager halls, mob farms, machines 6+ layers away): not heard at all
        if (Raycast.countOccluders(r, eye, src, cfg.soundOcclusionLayers) >= cfg.soundOcclusionLayers) return null;
        double rad = Math.min(cfg.occludedSoundFuzz, Math.sqrt(d2) * 0.35);
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        return new ClientboundSoundPacket(p.getSound(), cat,
                x + rnd.nextDouble(-rad, rad), y + rnd.nextDouble(-rad * 0.5, rad * 0.5), z + rnd.nextDouble(-rad, rad),
                p.getVolume(), p.getPitch(), p.getSeed());
    }
}
