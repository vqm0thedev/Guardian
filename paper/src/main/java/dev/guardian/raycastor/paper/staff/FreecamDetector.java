package dev.guardian.raycastor.paper.staff;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Freecam detection (see the Fabric version for the reasoning): evidence from actions, decaying score, staff alerts. */
public final class FreecamDetector {
    private static final class State {
        double score;
        int lastLevel;
        long lastAlert;
        float lastYaw, lastPitch;
        int frozenActions;
        // passive: the body has not moved or turned since bodyChangedAt, yet the player keeps doing things
        long bodyChangedAt = System.currentTimeMillis();
        final java.util.ArrayDeque<Long> frozenActivity = new java.util.ArrayDeque<>();
        long lastPassiveEvent;
    }

    private static final Map<UUID, State> STATES = new HashMap<>();
    /** Last alerts (newest last), for the spectate HUD. */
    private static final java.util.ArrayDeque<String> RECENT = new java.util.ArrayDeque<>();

    public static synchronized java.util.List<String> recentAlerts() {
        return new java.util.ArrayList<>(RECENT);
    }

    public static synchronized void remember(String line) {
        RECENT.addLast(java.time.LocalTime.now().withNano(0) + " " + line);
        while (RECENT.size() > 20) RECENT.pollFirst();
    }

    /** Current freecam evidence score (0-20). */
    public static double score(UUID id) {
        State s = STATES.get(id);
        return s == null ? 0 : s.score;
    }
    private static final String[] LEVELS = {"NONE", "LOW", "MEDIUM", "HIGH"};

    private FreecamDetector() {}

    public static void forget(UUID id) {
        STATES.remove(id);
    }

    public static void onAction(Player p, Vector target, boolean throughWall, boolean unseenBlock) {
        if (!GuardianConfig.get().freecamDetection) return;
        State s = STATES.computeIfAbsent(p.getUniqueId(), k -> new State());
        Location eye = p.getEyeLocation();
        Vector to = target.clone().subtract(eye.toVector());
        double dist = to.length();
        if (dist > 1.5 && eye.getDirection().dot(to.multiply(1.0 / dist)) < 0.5) {
            add(p, s, 2, "acted 60+ degrees away from where the body looks");
        }
        if (throughWall) add(p, s, 3, "acted through a wall");
        if (unseenBlock) add(p, s, 4, "touched a block that was never sent to the client");
        if (eye.getYaw() == s.lastYaw && eye.getPitch() == s.lastPitch) {
            if (++s.frozenActions >= 4) {
                add(p, s, 1, "rotation frozen while acting");
                s.frozenActions = 0;
            }
        } else {
            s.frozenActions = 0;
        }
        s.lastYaw = eye.getYaw();
        s.lastPitch = eye.getPitch();
    }

    /** PlayerMoveEvent: any real change of position or rotation. */
    public static void onBodyMoved(Player p) {
        State s = STATES.get(p.getUniqueId());
        if (s == null) return;
        s.bodyChangedAt = System.currentTimeMillis();
        s.frozenActivity.clear();
    }

    /**
     * Passive check. Freecam moves only the camera: the server sees a body that never moves or turns, exactly like an
     * AFK player. But an AFK player doesn't scroll the hotbar, swing at the air or swap hands. Several of those over
     * a while, with the body frozen to the exact same rotation the whole time, is what a freecam user looks like.
     * Chat, commands and inventory clicks don't count (people do those without touching the mouse).
     */
    public static void onPassiveActivity(Player p, String what) {
        GuardianConfig cfg = GuardianConfig.get();
        if (!cfg.freecamDetection || !cfg.passiveFreecamDetection) return;
        if (p.getGameMode() == org.bukkit.GameMode.SPECTATOR || p.isInsideVehicle() || p.isDead()) return;
        long now = System.currentTimeMillis();
        State s = STATES.computeIfAbsent(p.getUniqueId(), k -> new State());
        long frozenFor = now - s.bodyChangedAt;
        if (frozenFor < cfg.passiveFrozenSeconds * 1000L) return;
        if (now - s.lastPassiveEvent < 700) return; // one per click burst
        s.lastPassiveEvent = now;
        s.frozenActivity.addLast(now);
        while (!s.frozenActivity.isEmpty() && now - s.frozenActivity.peekFirst() > 90_000) s.frozenActivity.pollFirst();
        int n = s.frozenActivity.size();
        if (n >= cfg.passiveActions && (n - cfg.passiveActions) % 3 == 0) {
            add(p, s, 3, what + " " + n + "x while the body has not moved or turned for " + (frozenFor / 1000) + "s");
        }
    }

    private static void add(Player p, State s, double w, String reason) {
        s.score = Math.min(20, s.score + w);
        int level = s.score >= 10 ? 3 : s.score >= 6 ? 2 : s.score >= 3 ? 1 : 0;
        long now = System.currentTimeMillis();
        if (level > 0 && (level > s.lastLevel || now - s.lastAlert > 30_000)) {
            s.lastLevel = level;
            s.lastAlert = now;
            alert(p, LEVELS[level], (int) Math.min(99, 35 + s.score * 6), reason);
        }
    }

    public static void decay() {
        STATES.values().removeIf(s -> {
            s.score = Math.max(0, s.score - 0.5);
            if (s.score < 3) s.lastLevel = 0;
            return s.score == 0 && s.frozenActions == 0 && s.frozenActivity.isEmpty() && System.currentTimeMillis() - s.bodyChangedAt > 600_000;
        });
    }

    private static void alert(Player suspect, String level, int accuracy, String reason) {
        NamedTextColor color = level.equals("HIGH") ? NamedTextColor.RED : level.equals("MEDIUM") ? NamedTextColor.GOLD : NamedTextColor.YELLOW;
        Component msg = Component.text("Guardian: ", NamedTextColor.DARK_AQUA, TextDecoration.BOLD)
                .append(Component.text("Detected Freecam ", NamedTextColor.WHITE).decoration(TextDecoration.BOLD, false))
                .append(Component.text("(level: " + level + ", accuracy: " + accuracy + "%) ", color).decoration(TextDecoration.BOLD, false))
                .append(Component.text(suspect.getName(), NamedTextColor.AQUA).decoration(TextDecoration.BOLD, false))
                .append(Component.text(" - " + reason, NamedTextColor.GRAY).decoration(TextDecoration.BOLD, false));
        GuardianPlugin.LOGGER.warn("Guardian: Detected Freecam (level: {}, accuracy: {}%) {} - {}", level, accuracy, suspect.getName(), reason);
        remember("Freecam " + level + " " + accuracy + "% " + suspect.getName() + " - " + reason);
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (Perms.receivesAlerts(staff)) staff.sendMessage(msg);
        }
    }
}
