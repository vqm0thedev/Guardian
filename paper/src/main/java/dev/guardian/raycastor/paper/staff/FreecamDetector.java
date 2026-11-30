package dev.guardian.raycastor.paper.staff;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Freecam detection (see the Fabric version for the reasoning): evidence from actions, decaying score, staff alerts. */
public final class FreecamDetector {
    private static final class State {
        double score;
        int lastLevel;
        long lastAlert;
        long lastEvidence = Long.MIN_VALUE / 2;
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

    public static void onBlockedAction(Player p) {
        if (!GuardianConfig.get().freecamDetection) return;
        long now = System.currentTimeMillis();
        State s = STATES.computeIfAbsent(p.getUniqueId(), k -> new State());
        if (now - s.lastEvidence < 350) return;
        s.lastEvidence = now;
        add(p, s, 2, "repeated interactions through solid cover");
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
            return s.score == 0 && System.currentTimeMillis() - s.lastEvidence > 600_000;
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
