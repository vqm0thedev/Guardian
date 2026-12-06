package dev.guardian.raycastor.paper.engine;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Everything Guardian remembers about what one player's client has been told.
 * Fields read by the Netty packet handler are volatile / synchronized; everything else is server thread only.
 */
public final class PlayerView {
    public final UUID uuid;
    public volatile Player player;

    /** World the view was built for (Bukkit world UID). */
    public volatile UUID worldId;
    public volatile WorldMode mode = WorldMode.NONE;
    /** Set by the Netty thread after it switched worlds early; the server thread finishes the reset. */
    public volatile boolean needsMainReset;
    public volatile boolean deep;
    /** Last tick `deep` flipped (dwell time against re-send storms). */
    public long lastDeepFlipTick = Long.MIN_VALUE / 2;

    public volatile RevealMap reveal;

    // ---- /guardian debug counters
    public volatile long statNearRehideCells, statRevealCells, statAboveFlips, statResendAll, statDiffs;

    // ---- /guardian spectate
    /** Staff in a Guardian spectate session. */
    public volatile boolean spectating;
    /** Spectate: true = see the real world (bypass), false = see exactly what the target's client gets. */
    public volatile boolean spectateRealView;
    /** Spectate: the target whose client view this staff member mirrors. */
    public volatile PlayerView mirror;
    /** Fake base (honeypot) only this player's client gets: BlockPos long -> state. Replaced whole, never mutated. */
    public volatile it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.world.level.block.state.BlockState> honeypot;

    /** Whose view rules apply: the mirrored target while spectating in POV mode, else this player. */
    public PlayerView effective() {
        PlayerView m = mirror;
        return spectating && !spectateRealView && m != null ? m : this;
    }
    public RevealMap overlay;
    /** Guards the synchronous first compute (Netty thread vs server thread). */
    public final Object computeLock = new Object();

    public long lastComputeTick = Long.MIN_VALUE / 2;
    public volatile boolean dirty = true;
    public boolean inFlight;
    public volatile int generation;
    public volatile long blockEpoch;
    /** Underground separation: eyes are less than undergroundDepth below the surface here. */
    public volatile boolean aboveGround;
    /** Open flat terrain (ocean/plains/desert) above the surface: this client gets the real world, no hiding. */
    public volatile boolean openTerrain;
    /** Piston sync: server tick at which visibility must be recomputed synchronously (animation start). */
    public long pistonSyncA = -1;
    /** Last tick this player got a main-thread piston re-check (rate limit for redstone clocks). */
    public long lastPistonSyncTick = -1;
    /** Throttled block updates waiting to go out, per section key (nearest first). Server thread only. */
    public final java.util.LinkedHashMap<Long, java.util.List<net.minecraft.network.protocol.Packet<?>>> updateQueue = new java.util.LinkedHashMap<>();
    /** Recovery system: rebuild this player's world on the next tick. */
    public volatile boolean recoveryPending;

    /** Cells that just opened next to visible space (BlockPos longs), filled by the packet handler. */
    public final ConcurrentLinkedQueue<Long> pendingOpen = new ConcurrentLinkedQueue<>();
    public volatile long lastMiningTick = Long.MIN_VALUE / 2;
    /** Collision guard: ticks the player has pushed a movement key without moving. */
    public int stuckTicks;
    /** Last tick the stuck recovery re-synced the blocks around this player. */
    public long lastStuckFix = Long.MIN_VALUE / 2;

    public final LongSet sentChunks = LongSets.synchronize(new LongOpenHashSet());
    public final LongArrayList resendQueue = new LongArrayList();
    public final LongSet resendPending = LongSets.synchronize(new LongOpenHashSet());
    /** Growth updates withheld while out of sight. Synchronize on it when iterating. */
    public final LongLinkedOpenHashSet staleGrowth = new LongLinkedOpenHashSet();

    public final Int2LongOpenHashMap entityLastSeen = new Int2LongOpenHashMap();
    public final Int2LongOpenHashMap entityState = new Int2LongOpenHashMap();
    public final Int2LongOpenHashMap entityCheckKey = new Int2LongOpenHashMap();
    /**
     * Entity ids culled for this player at packet level (read by the Netty handler). The server keeps treating
     * these entities completely normally: arrows hit them, farms run, mobs path - only this client isn't told.
     */
    public final Set<Integer> culledIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Players hidden by anti-ESP: their tab-list removal is swallowed by the packet handler. */
    public final Set<UUID> culledPlayers = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public double lastX, lastY, lastZ;
    public volatile double velX, velY, velZ;

    public PlayerView(Player player) {
        this.uuid = player.getUniqueId();
        this.player = player;
        this.lastX = player.getX();
        this.lastY = player.getY();
        this.lastZ = player.getZ();
        entityLastSeen.defaultReturnValue(Long.MIN_VALUE);
        entityState.defaultReturnValue(-1);
        entityCheckKey.defaultReturnValue(Long.MIN_VALUE);
    }

    /** Virtual viewer for /guardian selftest: no player, no connection, never registered. */
    public PlayerView(UUID id, WorldMode mode) {
        this.uuid = id;
        this.player = null;
        this.mode = mode;
        entityLastSeen.defaultReturnValue(Long.MIN_VALUE);
        entityState.defaultReturnValue(-1);
        entityCheckKey.defaultReturnValue(Long.MIN_VALUE);
    }

    public ServerPlayer handle() {
        return ((CraftPlayer) player).getHandle();
    }

    public boolean active() {
        return mode != WorldMode.NONE;
    }

    public boolean isMining(long tick) {
        return tick - lastMiningTick < 40;
    }

    public void resetForWorld() {
        generation++;
        reveal = null;
        overlay = null;
        inFlight = false;
        dirty = true;
        openTerrain = false;
        pendingOpen.clear();
        resendQueue.clear();
        resendPending.clear();
        synchronized (staleGrowth) {
            staleGrowth.clear();
        }
        entityLastSeen.clear();
        entityState.clear();
        entityCheckKey.clear();
    }
}
