package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import org.bukkit.Bukkit;

/**
 * Smart scheduling: watches MSPT and scales Guardian's own work down before it can make lag worse.
 * Normal: full radius. Lagging: 75% radius, half as many recomputes, anti-ESP checked half as often.
 * Heavy lag: 50% radius, quarter recomputes, anti-ESP a third as often. Visibility never gets weaker
 * than "less is revealed" — a smaller radius only hides more.
 */
public final class LoadGovernor {
    private static double mspt;
    private static double radiusScale = 1.0;
    private static int intervalScale = 1;

    private LoadGovernor() {}

    public static void tick() {
        GuardianConfig cfg = GuardianConfig.get();
        double now = Bukkit.getAverageTickTime();
        mspt = mspt == 0 ? now : mspt * 0.9 + now * 0.1;
        if (!cfg.smartScheduling) {
            radiusScale = 1.0;
            intervalScale = 1;
        } else if (mspt > cfg.heavyLagMspt) {
            radiusScale = 0.5;
            intervalScale = 4;
        } else if (mspt > cfg.lagMspt) {
            radiusScale = 0.75;
            intervalScale = 2;
        } else {
            radiusScale = 1.0;
            intervalScale = 1;
        }
    }

    public static double mspt() {
        return mspt;
    }

    public static int floodRadius() {
        return Math.max(16, (int) Math.round(GuardianConfig.get().floodRadius * radiusScale));
    }

    public static int nodeCap() {
        return Math.max(20_000, (int) Math.round(GuardianConfig.get().floodNodeCap * radiusScale * radiusScale));
    }

    public static int recomputeMinTicks() {
        return GuardianConfig.get().recomputeMinTicks * intervalScale;
    }

    public static int entityInterval() {
        return GuardianConfig.get().entityCheckInterval * (intervalScale == 4 ? 3 : intervalScale);
    }

    public static int chunkResendBudget() {
        return Math.max(1, GuardianConfig.get().maxResendChunksPerTick / intervalScale);
    }

    public static String describe() {
        return intervalScale == 1 ? "normal" : intervalScale == 2 ? "lagging (reduced)" : "heavy lag (minimal)";
    }
}
