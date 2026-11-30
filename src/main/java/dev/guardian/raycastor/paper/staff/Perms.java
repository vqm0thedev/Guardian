package dev.guardian.raycastor.paper.staff;

import dev.guardian.raycastor.paper.GuardianConfig;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bypass & alert rights. LuckPerms is detected through the group.&lt;name&gt; permission nodes it gives every member
 * of a group, so it works with LuckPerms (or any permission plugin that does the same) without a hard dependency.
 */
public final class Perms {
    private static final Map<UUID, long[]> CACHE = new ConcurrentHashMap<>(); // {expiresAtMillis, bypass, alerts}

    private Perms() {}

    public static boolean inAnyGroup(Player p, List<String> groups) {
        for (String g : groups) if (p.hasPermission("group." + g.toLowerCase())) return true;
        return false;
    }

    private static long[] entry(Player p) {
        long now = System.currentTimeMillis();
        long[] e = CACHE.get(p.getUniqueId());
        if (e != null && e[0] > now) return e;
        GuardianConfig cfg = GuardianConfig.get();
        boolean bypass = canBypass(p) && !cfg.bypassOptOut.contains(p.getUniqueId().toString());
        boolean alerts = p.isOp() || p.hasPermission("guardian.alerts") || inAnyGroup(p, cfg.alertGroups);
        e = new long[]{now + 2000, bypass ? 1 : 0, alerts ? 1 : 0};
        CACHE.put(p.getUniqueId(), e);
        return e;
    }

    /** Allowed to bypass (owner / developer rank, op with op bypass on, guardian.bypass), switch on or off. */
    public static boolean canBypass(Player p) {
        GuardianConfig cfg = GuardianConfig.get();
        return (cfg.opBypass && p.isOp())
                || (cfg.groupBypass && inAnyGroup(p, cfg.bypassGroups))
                || (cfg.bypassPermissionLevel >= 0 && p.hasPermission("guardian.bypass"));
    }

    /** Flip this player's personal bypass. @return the new state (true = sees the world without protection). */
    public static boolean toggleOwn(Player p) {
        GuardianConfig cfg = GuardianConfig.get();
        String id = p.getUniqueId().toString();
        if (!cfg.bypassOptOut.remove(id)) cfg.bypassOptOut.add(id);
        GuardianConfig.save();
        forget(p.getUniqueId());
        return bypasses(p);
    }

    public static boolean bypasses(Player p) {
        return entry(p)[1] == 1;
    }

    public static boolean receivesAlerts(Player p) {
        return entry(p)[2] == 1;
    }

    public static void invalidate() {
        CACHE.clear();
    }

    public static void forget(UUID id) {
        CACHE.remove(id);
    }
}
