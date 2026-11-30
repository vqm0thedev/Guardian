package dev.guardian.raycastor.paper.engine;

public enum WorldMode {
    /** No obfuscation (bypass, or disabled). */
    NONE,
    /** Overworld style: deep zone not sent unless visible, surface/sea-floor depth disguised, flips when the player goes deep. */
    SPLIT,
    /** Nether style: everything that is not flood-cast visible is not sent. */
    FULL_HIDE,
    /** The End: island interiors disguised as end stone, hideable blocks hidden. */
    END,
    /** Any other dimension: only hideable blocks (chests, spawners...) are hidden. */
    GENERIC
}
