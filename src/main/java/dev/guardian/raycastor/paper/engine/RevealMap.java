package dev.guardian.raycastor.paper.engine;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;

/**
 * Result of one flood-cast: for every revealed block, how deep it is.
 * depth 0 = air/transparent cell the player can see into; 1..shell = solid layers of wall behind it.
 * Stored per 16^3 section as byte[4096] holding depth+1 (0 = not revealed).
 */
public final class RevealMap {
    public static final RevealMap EMPTY = new RevealMap();

    final Long2ObjectOpenHashMap<byte[]> sections = new Long2ObjectOpenHashMap<>();
    /** Eye position (block) the map was computed from. */
    public double originX, originY, originZ;
    /** Look vector at compute time (F5 camera seeds depend on it). */
    public double lookX, lookY, lookZ;
    /**
     * True when the player's eyes are inside a player build (a base, a house): enough crafted blocks or block
     * entities around the eye. Everything behind the wall shell is then sent as void instead of fake rock.
     */
    public boolean base;

    public static int localIndex(int x, int y, int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    void put(int x, int y, int z, int depth) {
        long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
        byte[] arr = sections.get(key);
        if (arr == null) {
            arr = new byte[4096];
            sections.put(key, arr);
        }
        int idx = localIndex(x, y, z);
        int cur = arr[idx];
        if (cur == 0 || cur > depth + 1) arr[idx] = (byte) (depth + 1);
    }

    /** @return depth, or -1 when the block is not revealed. */
    public int depth(int x, int y, int z) {
        byte[] arr = sections.get(SectionPos.asLong(x >> 4, y >> 4, z >> 4));
        if (arr == null) return -1;
        return arr[localIndex(x, y, z)] - 1;
    }

    public byte[] section(long sectionKey) {
        return sections.get(sectionKey);
    }

    public boolean hasSection(int sx, int sy, int sz) {
        return sections.containsKey(SectionPos.asLong(sx, sy, sz));
    }

    public Iterable<Long2ObjectMap.Entry<byte[]>> entries() {
        return sections.long2ObjectEntrySet();
    }

    /**
     * Copy-on-write union: a new map with every cell of `base`, plus `patch` cells (lower depth wins).
     * Sections untouched by the patch are shared, never mutated (workers may still be reading `base`).
     */
    public static RevealMap merge(RevealMap base, RevealMap patch) {
        RevealMap out = new RevealMap();
        out.sections.putAll(base.sections);
        out.originX = base.originX;
        out.originY = base.originY;
        out.originZ = base.originZ;
        out.lookX = base.lookX;
        out.lookY = base.lookY;
        out.lookZ = base.lookZ;
        out.base = base.base;
        for (Long2ObjectMap.Entry<byte[]> e : patch.sections.long2ObjectEntrySet()) {
            byte[] p = e.getValue();
            byte[] b = base.sections.get(e.getLongKey());
            byte[] merged = b == null ? p.clone() : b.clone();
            if (b != null) {
                for (int i = 0; i < 4096; i++) {
                    if (p[i] != 0 && (merged[i] == 0 || p[i] < merged[i])) merged[i] = p[i];
                }
            }
            out.sections.put(e.getLongKey(), merged);
        }
        return out;
    }

    public it.unimi.dsi.fastutil.longs.LongSet sectionKeys() {
        return sections.keySet();
    }

    /** Sections of this map whose centre is within `radius` of a point (shared, not copied). */
    public RevealMap sectionsWithin(double x, double y, double z, double radius) {
        RevealMap out = new RevealMap();
        double r2 = (radius + 14) * (radius + 14);
        for (Long2ObjectMap.Entry<byte[]> e : sections.long2ObjectEntrySet()) {
            long k = e.getLongKey();
            double dx = (SectionPos.x(k) << 4) + 8 - x, dy = (SectionPos.y(k) << 4) + 8 - y, dz = (SectionPos.z(k) << 4) + 8 - z;
            if (dx * dx + dy * dy + dz * dz <= r2) out.sections.put(k, e.getValue());
        }
        return out;
    }

    public int sectionCount() {
        return sections.size();
    }
}
