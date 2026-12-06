package dev.guardian.raycastor.paper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * JSON config stored at plugins/GuardianRaycastor/config.json.
 * Every field has a safe default; unknown/missing fields fall back to defaults.
 * Every feature toggle here is also exposed in /guardian gui.
 */
public final class GuardianConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static Path PATH = Path.of("plugins", "GuardianRaycastor", "config.json");

    /** Called from onEnable with the plugin data folder. */
    public static void init(Path dataFolder, String pluginVersion) {
        PATH = dataFolder.resolve("config.json");
        currentPluginVersion = pluginVersion;
    }

    private static String currentPluginVersion = "dev";
    private static boolean loadedOnce;
    private static final int CURRENT_VERSION = 11;

    /** Bumped when defaults change; older files get the new defaults for the changed fields. */
    public int configVersion = 1;
    /** Plugin version that last wrote this file (a different one = plugin update -> automatic backup). */
    public String pluginVersion = "";

    // ---------------- feature toggles (GUI) ----------------
    public boolean enabled = true;
    /** Overworld: nothing below deepZoneY is sent unless flood-cast visible. */
    public boolean deepZoneHiding = true;
    /** Overworld: everything deeper than surfaceDepth under the surface / sea floor is disguised (caves, structures, strongholds). */
    public boolean surfaceHiding = true;
    /**
     * Open flat terrain (ocean, plains/meadow, desert, beaches): while the player stands in the open there, the real
     * world is sent. The fake-rock ceiling is normally visible from these surfaces and there is nothing to hide under
     * a flat horizon; underground (caves, mines) keeps the normal hiding.
     */
    public boolean openTerrainBypass = true;
    /** Nether: everything that is not flood-cast visible is not sent. */
    public boolean netherHiding = true;
    /** End: anything a player cannot currently see (island interiors, bases, distant chunks) is hidden. */
    public boolean endProtection = true;
    /**
     * End: unseen cells are not sent at all. A base on a distant island or under the surface exists only on the
     * server (farms keep running); the client gets void until the player is close enough to see it.
     */
    public boolean endUnloadUnseen = true;
    /**
     * Inside an enclosed space (a base, a trial chamber, a stronghold, a covered cave), cells past the 3-layer wall
     * shell are sent as void instead of fake rock: an x-ray or freecam client sees nothing behind the walls.
     * Open-sky views keep the natural rock fill.
     */
    public boolean voidBehindShell = true;
    /** Wall layers kept real around an enclosed base before everything becomes void. */
    public int baseShellDepth = 3;
    /** Ores / containers / spawners are disguised unless visible. */
    public boolean hideOres = true;
    /** Hide every ore in the game (any block id ending in `_ore`, raw ore blocks, ancient debris), not just the listed tags. */
    public boolean hideAllOres = true;
    /** Amethyst geodes (budding, clusters, calcite shell) are disguised unless visible. */
    public boolean hideAmethyst = true;
    /** Strip block+sky light from places the player cannot see (light-level debug / light ESP). */
    public boolean hideLight = true;
    /** Drop sounds from hidden places, scramble the position of occluded ones (sound ESP / sound debug). */
    public boolean hideSounds = true;
    /** Drop block events, world events (break particles), breaking progress and particles at hidden positions. */
    public boolean hideBlockEvents = true;
    /** Growth updates (kelp, crops, cane, bamboo, vines, amethyst buds...) are only sent when the block is in line of sight. */
    public boolean hideGrowth = true;
    /** Hidden sections get the surface biome instead of their real one (deep dark / lush cave biome ESP). */
    public boolean hideCaveBiomes = true;
    /** Explosions at hidden places are not sent (bed / TNT / crystal activity ESP). */
    public boolean hideExplosions = true;
    /** Anti-ESP: entities behind strong blocks are not sent. */
    public boolean entityCulling = true;
    /** Deny block/entity interactions confirmed to cross solid cover from the real eye position. */
    public boolean antiFreecamInteract = true;
    /** Spectators get the exact same treatment as survival players (spectator == freecam). */
    public boolean obfuscateSpectators = true;
    /** Reveal ahead: extra wall layers where you dig, velocity look-ahead. */
    public boolean prediction = true;
    /** Load-aware scheduling: fewer/lighter flood-casts when the server lags. */
    public boolean smartScheduling = true;
    /** Future generation: pre-reveal a ball around primed TNT, crystals, beds/anchors that will explode. */
    public boolean explosivePrediction = true;
    /** Alert staff when a player's interactions look like freecam. */
    public boolean freecamDetection = true;
    /** Send a fake hashed seed (breaks SeedCrackerX / biome-based seed cracking). */
    public boolean seedProtection = true;
    /** Self-healing: re-send a player's world after errors or stuck work. */
    public boolean recovery = true;
    /** Ops see the world without protection. */
    public boolean opBypass = false;
    /** LuckPerms groups in bypassGroups see the world without protection. */
    public boolean groupBypass = true;
    /**
     * Surface on/off switching when you go deep (below y -15, or 10+ blocks under the grass with
     * undergroundUnloadSurface). Every switch re-sends your whole view distance (= client render lag), and the
     * "5 layers under the surface is rock" rule already hides every cave and structure, so it is off by default.
     */
    public boolean deepSwitching = false;
    /** Big caves: past floodRadius the same connected cave keeps being followed up to this far (0 = off). */
    public int extendedFloodRadius = 128;
    /** Node cap of the extended flood. */
    public int extendedNodeCap = 400_000;
    /** Pregenerate every world on startup (resumes after restarts, never redoes finished worlds). */
    public boolean autoPregen = true;
    /** Auto pregen radius in blocks around each world's spawn. */
    public int autoPregenRadius = 2000;
    /** World names to auto pregen; empty = all worlds. */
    public List<String> autoPregenWorlds = new ArrayList<>();
    /** Auto pregen only while nobody is online (safe for live SMPs: runs overnight, pauses when someone joins). */
    public boolean autoPregenOnlyWhenEmpty = true;
    /** Auto pregen parallel chunk loads while players are online (only used when autoPregenOnlyWhenEmpty is off). */
    public int autoPregenParallelWithPlayers = 1;
    /** Pregen pauses above this MSPT. */
    public double pregenMaxMspt = 30.0;
    /** Pregen pauses when the heap is fuller than this fraction. */
    public double pregenMaxHeapUsage = 0.80;
    /** Generate chunks just past each moving player's view distance, in the direction they travel. */
    public boolean pregenAhead = true;
    /** How many chunks past the view distance pregen-ahead reaches. */
    public int pregenAheadChunks = 3;
    /** Built-in pregenerator: chunks generated at the same time. */
    public int pregenParallel = 4;
    /** Max section updates sent to one player per tick (nearest first); smooths client chunk rebuilding. */
    public int maxSectionUpdatesPerTick = 40;
    /** Hidden places are sent as solid rock instead of air: no sky through caves, no sunlight leaking into them. */
    public boolean hiddenZoneSolid = true;
    /** Fake rock looks like real terrain (granite / diorite / andesite / dirt / gravel / tuff blobs, deepslate fade). */
    public boolean naturalFill = true;
    /** Flood-cast walks open sky by its skin only (same result, far fewer cells on the surface). */
    public boolean skySkip = true;
    /**
     * Blocks the client already saw are only hidden again within this distance. 0 = never (default: hiding what the
     * client already knows protects nothing, it only makes walls flicker), -1 = always. New changes there are still
     * withheld either way.
     */
    public int rehideDistance = 0;
    /** A ball of this radius around the player is always loaded (smooth mining, no pop-in next to you). */
    public int playerRevealRadius = 5;
    /** Sections you just walked out of stay loaded until you are this far away (less re-hiding = less render lag). */
    public double stickyRevealRadius = 40.0;
    /** Blocks you must climb back before the surface is sent again after going deep. */
    public int deepFlipHysteresis = 5;
    /** Minimum ticks between two surface on/off switches (each one re-sends your chunks). */
    public int deepFlipDwellTicks = 200;
    /** 10+ blocks under the grass: the surface is not sent at all, only your base + 3 layers around what you see. */
    public boolean undergroundUnloadSurface = true;
    /** Piston doors / hatches: exact visibility when a piston starts (main thread) and when the animation ends (async). */
    public boolean pistonInstantUpdate = true;
    /** A piston further than this from a player only gets the async re-check (distant redstone clocks stay cheap). */
    public int pistonInstantRadius = 40;
    /** Minimum ticks between two main-thread piston re-checks for the same player (anti-lag against redstone clocks). */
    public int pistonSyncMinTicks = 6;
    /** Above ground you can't see, hear or ESP anything deeper than undergroundDepth below the surface (and the reverse for sounds). */
    public boolean undergroundSeparation = true;

    // ---------------- underground separation ----------------
    /** Blocks under the grass / sea floor from which a place counts as "underground". */
    public int undergroundDepth = 10;
    /** Max instant piston re-computes per tick (anti-lag against redstone clocks). */
    public int pistonSyncPerTick = 4;
    /** Closer than this you always see / hear across the separation. */
    public double undergroundCloseDistance = 12.0;
    /** Blocks that always count as solid walls (piston doors / hatches never flash a base open while moving). */
    public List<String> solidBlocks = new ArrayList<>(List.of("minecraft:moving_piston", "minecraft:piston_head"));

    // ---------------- staff / permissions ----------------
    public int opBypassLevel = 3;
    /** LuckPerms groups that are never obfuscated (needs LuckPerms). */
    public List<String> bypassGroups = new ArrayList<>(List.of("developer", "owner"));
    /** Ops at or above this level receive alerts. */
    public int alertPermissionLevel = 3;
    /** Players (UUIDs) who are allowed to bypass but switched it off for themselves with /guardian bypass. */
    public List<String> bypassOptOut = new ArrayList<>();
    /** LuckPerms groups that receive alerts. */
    public List<String> alertGroups = new ArrayList<>(List.of("owner", "admin", "operator"));

    // ---------------- seed protection ----------------
    /** Hashed seed sent to clients instead of the real one. 0 = generate a random one on first start. */
    public long fakeSeedHash = 0;
    /**
     * Rotate the fake hashed seed on every login. The same fake hash across joins lets a tool correlate structure seeds
     * between sessions; a fresh one per join removes that. World seed / structure seeds stay server-side either way.
     */
    public boolean rotateSeedHash = true;

    // ---------------- explosives ----------------
    /** Blocks added to the explosion radius when pre-revealing. */
    public int explosiveExtraRadius = 3;
    /** Upper bound of a pre-reveal ball. */
    public int explosiveMaxRadius = 10;

    // ---------------- see-through ----------------
    /** Opaque-looking blocks you can actually see through: the flood passes them and they never hide entities. */
    public List<String> seeThroughBlocks = new ArrayList<>(List.of(
            "minecraft:barrier", "minecraft:light", "minecraft:structure_void", "minecraft:tinted_glass"));

    // ---------------- general ----------------
    /** >= 0: players with the guardian.bypass permission are not obfuscated. -1 = off. */
    public int bypassPermissionLevel = -1;

    // ---------------- flood-cast block visibility ----------------
    /** Half-size of the cube around the player's eyes that the flood-cast explores. */
    public int floodRadius = 64;
    /** Hard cap on flood nodes per computation (protects the CPU in giant open caves). */
    public int floodNodeCap = 2_000_000;
    /** How many solid layers past the last visible air are still sent (the "2-3 layers of wall"). */
    public int shellDepth = 5;
    /** Block entities (chests, spawners...) are only sent if within this many layers of visible air. */
    public int blockEntityShellDepth = 1;
    /** Ores inside the revealed wall layers are only real this many layers deep (1 = only when touching visible space). */
    public int oreShellDepth = 1;
    /**
     * Reachable is not visible: an ore or container on the wall of a cave the flood reached around a corner is only
     * revealed if there is an actual line of sight from the eyes / the vanilla F5 camera. Stops x-ray clients reading
     * the diamond ore 5 blocks away in a cave the strip-miner has not opened yet.
     */
    public boolean lineOfSightOres = true;
    /** Recompute visibility once the player's eye moved this many blocks (or a nearby block changed). */
    public double recomputeDistance = 3.0;
    /** Minimum ticks between two full recomputes for one player (instant local patches are not limited). */
    public int recomputeMinTicks = 2;
    /** Worker threads used for flood-casting. */
    public int workerThreads = 2;
    /** Threads for work the server thread waits on (chunk batches, anti-ESP raycasts). 0 = half the CPU cores. */
    public int parallelThreads = 0;
    /** Max chunk re-sends per player per tick when a zone flips (surface <-> deep). */
    public int resendChunksPerTick = 8;
    /** Max queued chunk re-sends shared by all players per tick, before lag throttling. */
    public int maxResendChunksPerTick = 16;

    // ---------------- collision guard ----------------
    /** Every block your hitbox can touch in the next few ticks is sent real (no bumping into fake rock / falling through fake air). */
    public boolean collisionGuard = true;
    /** How many ticks ahead of your movement (sprint, elytra, falling, boats, horses) the guard looks. */
    public int collisionLookaheadTicks = 10;
    /** Extra blocks around your hitbox that are always real. */
    public double collisionMargin = 1.0;
    /** Pressing a movement key but not moving: re-send the real blocks around you (fixes any leftover desync). */
    public boolean stuckRecovery = true;
    /** Ticks of being stuck before the recovery kicks in. */
    public int stuckTicks = 4;

    // ---------------- instant reveal / prediction ----------------
    /** Radius of the same-tick local flood when you open a wall (mining, explosions). */
    public int instantRevealRadius = 12;
    /** Wall layers revealed in the direction you are digging. */
    public int predictShellDepth = 6;
    /** How far ahead (blocks) the dig prediction cone reaches. */
    public int predictRange = 10;
    /** Velocity look-ahead in ticks (fast falling / flying). */
    public int predictVelocityTicks = 8;

    // ---------------- smart scheduling ----------------
    /** Max full flood-casts started per tick (all players). */
    public int maxSchedulesPerTick = 6;
    /** MSPT above which work is reduced. */
    public double lagMspt = 40.0;
    /** MSPT above which work is reduced hard. */
    public double heavyLagMspt = 50.0;

    // ---------------- overworld zones ----------------
    /** Everything below this Y is "deep": not sent at all unless the flood-cast reveals it. */
    public int deepZoneY = 0;
    /** When the player's eyes go below this Y, everything at/above deepZoneY becomes hidden too. */
    public int surfaceHideBelowY = -15;
    /** Hysteresis: player must come back above this Y before the surface is shown again. */
    public int surfaceShowAboveY = -10;
    /** Layers under the surface / sea floor that stay real; everything deeper is disguised. */
    public int surfaceDepth = 5;
    /** Blocks replaced with stone/deepslate unless visible (ores, containers...). */
    public List<String> hiddenBlocks = new ArrayList<>(List.of(
            "#minecraft:coal_ores", "#minecraft:iron_ores", "#minecraft:copper_ores", "#minecraft:gold_ores",
            "#minecraft:redstone_ores", "#minecraft:lapis_ores", "#minecraft:diamond_ores", "#minecraft:emerald_ores",
            "minecraft:ancient_debris", "minecraft:nether_gold_ore", "minecraft:nether_quartz_ore",
            "minecraft:raw_iron_block", "minecraft:raw_copper_block", "minecraft:raw_gold_block",
            "minecraft:spawner", "minecraft:trial_spawner", "minecraft:vault",
            "minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel", "minecraft:ender_chest",
            "#minecraft:shulker_boxes", "minecraft:hopper", "minecraft:dispenser", "minecraft:dropper",
            "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker", "minecraft:brewing_stand",
            "minecraft:beacon", "minecraft:enchanting_table", "minecraft:sculk_shrieker", "minecraft:sculk_sensor",
            "minecraft:sculk_catalyst", "minecraft:reinforced_deepslate", "minecraft:end_portal_frame",
            "minecraft:suspicious_sand", "minecraft:suspicious_gravel", "minecraft:crafter"
    ));
    public List<String> amethystBlocks = new ArrayList<>(List.of(
            "minecraft:budding_amethyst", "minecraft:amethyst_block", "minecraft:amethyst_cluster",
            "minecraft:large_amethyst_bud", "minecraft:medium_amethyst_bud", "minecraft:small_amethyst_bud",
            "minecraft:calcite", "minecraft:smooth_basalt"
    ));
    /** Growing blocks whose updates are only sent with line of sight. */
    public List<String> growthBlocks = new ArrayList<>(List.of(
            "#minecraft:crops", "#minecraft:saplings", "#minecraft:cave_vines",
            "minecraft:kelp", "minecraft:kelp_plant", "minecraft:sugar_cane", "minecraft:bamboo", "minecraft:bamboo_sapling",
            "minecraft:cactus", "minecraft:sweet_berry_bush", "minecraft:pointed_dripstone", "minecraft:vine",
            "minecraft:twisting_vines", "minecraft:twisting_vines_plant", "minecraft:weeping_vines", "minecraft:weeping_vines_plant",
            "minecraft:chorus_flower", "minecraft:chorus_plant", "minecraft:cocoa", "minecraft:nether_wart",
            "minecraft:sea_pickle", "minecraft:melon", "minecraft:pumpkin", "minecraft:melon_stem", "minecraft:pumpkin_stem",
            "minecraft:attached_melon_stem", "minecraft:attached_pumpkin_stem", "minecraft:budding_amethyst",
            "minecraft:amethyst_cluster", "minecraft:large_amethyst_bud", "minecraft:medium_amethyst_bud",
            "minecraft:small_amethyst_bud", "minecraft:sniffer_egg", "minecraft:turtle_egg", "minecraft:frogspawn",
            "minecraft:big_dripleaf", "minecraft:big_dripleaf_stem", "minecraft:glow_lichen", "minecraft:sculk_vein",
            "minecraft:copper_block", "minecraft:exposed_copper", "minecraft:weathered_copper", "minecraft:oxidized_copper"
    ));
    /** Any block with a block entity is treated as hidden-able as well (chests, signs, beds...). */
    public boolean hideAllBlockEntities = true;

    // ---------------- dimensions ----------------
    public List<String> fullHideDimensions = new ArrayList<>(List.of("minecraft:the_nether"));
    public List<String> splitDimensions = new ArrayList<>(List.of("minecraft:overworld"));
    public List<String> endDimensions = new ArrayList<>(List.of("minecraft:the_end"));
    /** Lava stops the flood: lava lakes/oceans are revealed `shellDepth` deep, then hidden. */
    public boolean lavaBlocksFlood = true;

    // ---------------- sound ----------------
    /** Occluded sounds get their position scrambled by up to this many blocks. 0 = off. */
    public double occludedSoundFuzz = 6.0;
    /** Sounds behind this many solid layers or more are not sent at all (villagers, mobs, machines). */
    public int soundOcclusionLayers = 6;

    // ---------------- anti-ESP ----------------
    /** Cull every entity type (mobs, items, armor stands...), not only players. */
    public boolean cullAllEntities = true;
    /** Non-player entities closer than this are always visible (prevents pop-in in melee range). */
    public double entityAlwaysVisibleDistance = 3.0;
    /** Ticks between entity visibility re-checks. */
    public int entityCheckInterval = 2;
    /** Ticks to keep a non-player entity visible after it was last seen. */
    public int entityLingerTicks = 6;
    /** Extrapolate non-player targets by this many ticks of velocity. */
    public int entityPredictTicks = 3;

    // ------------------------------------------------------------------

    private static GuardianConfig instance = new GuardianConfig();

    public static GuardianConfig get() {
        return instance;
    }

    /**
     * Update-safe loading.
     * <ul>
     *   <li>Every plugin update (version change) first saves a copy of your file to backups/config-&lt;old version&gt;-&lt;date&gt;.json.</li>
     *   <li>Your values are always kept; options added by the new version get their defaults and are listed in the log.</li>
     *   <li>A file that is not valid JSON is never overwritten: a copy is kept and the previous settings stay active.</li>
     *   <li>Saves are atomic (temp file + rename): a crash mid-write cannot corrupt the config.</li>
     * </ul>
     */
    /** @return false when the file was not valid JSON (previous settings kept). */
    static boolean loadForModule(Path dataFolder, String version, boolean trial) {
        init(dataFolder, version);
        return load(!trial);
    }

    public static boolean load() {
        return load(true);
    }

    private static boolean load(boolean persist) {
        Path dir = PATH.getParent();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            GuardianPlugin.LOGGER.error("Cannot create {}", dir, e);
        }
        if (!Files.exists(PATH)) {
            GuardianConfig cfg = new GuardianConfig();
            cfg.configVersion = CURRENT_VERSION;
            cfg.pluginVersion = currentPluginVersion;
            cfg.sanitize();
            instance = cfg;
            if (persist) {
                save();
                GuardianPlugin.LOGGER.info("Created config.json");
            }
            return true;
        }
        String raw;
        com.google.gson.JsonObject json;
        try {
            raw = Files.readString(PATH);
            json = com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
        } catch (IOException | RuntimeException e) {
            Path broken = dir.resolve("config.broken-" + stamp() + ".json");
            try {
                Files.copy(PATH, broken);
            } catch (IOException ignored) {
            }
            GuardianPlugin.LOGGER.error("config.json is not valid JSON ({}). It was NOT overwritten (copy: {}). "
                    + "Running with the previous settings until it is fixed.", e.getMessage(), broken.getFileName());
            if (!loadedOnce) {
                instance = new GuardianConfig();
                instance.configVersion = CURRENT_VERSION;
                instance.sanitize();
            }
            return false;
        }
        GuardianConfig read = GSON.fromJson(json, GuardianConfig.class);
        String oldVersion = read.pluginVersion == null || read.pluginVersion.isEmpty() ? "unknown" : read.pluginVersion;
        boolean updated = !currentPluginVersion.equals(read.pluginVersion) || read.configVersion < CURRENT_VERSION;
        if (persist && updated) backup(raw, oldVersion);

        java.util.List<String> added = new java.util.ArrayList<>();
        for (String key : GSON.toJsonTree(new GuardianConfig()).getAsJsonObject().keySet()) {
            if (!json.has(key)) added.add(key);
        }
        read.sanitize();
        read.pluginVersion = currentPluginVersion;
        instance = read;
        loadedOnce = true;
        if (persist) save();
        if (persist && updated) {
            GuardianPlugin.LOGGER.info("Config updated {} -> {}: kept all your settings{}", oldVersion, currentPluginVersion,
                    added.isEmpty() ? "" : ", added " + added.size() + " new option(s): " + String.join(", ", added));
        }
        return true;
    }

    public static void save() {
        Path tmp = PATH.resolveSibling("config.json.tmp");
        try {
            try (Writer w = Files.newBufferedWriter(tmp)) {
                GSON.toJson(instance, w);
            }
            try {
                Files.move(tmp, PATH, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, PATH, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            GuardianPlugin.LOGGER.error("Failed to save config", e);
        }
    }

    /** /guardian backup: copy the current file into backups/. */
    public static Path backupNow() throws IOException {
        return backup(Files.readString(PATH), "manual");
    }

    private static Path backup(String raw, String label) {
        Path backups = PATH.getParent().resolve("backups");
        Path file = backups.resolve("config-" + label.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + stamp() + ".json");
        try {
            Files.createDirectories(backups);
            Files.writeString(file, raw);
            // keep the 20 newest backups
            try (var stream = Files.list(backups)) {
                java.util.List<Path> all = stream.filter(f -> f.getFileName().toString().startsWith("config-"))
                        .sorted(java.util.Comparator.comparing((Path f) -> f.toFile().lastModified()).reversed()).toList();
                for (int i = 20; i < all.size(); i++) Files.deleteIfExists(all.get(i));
            }
            GuardianPlugin.LOGGER.info("Config backup saved: backups/{}", file.getFileName());
        } catch (IOException e) {
            GuardianPlugin.LOGGER.error("Could not write config backup", e);
        }
        return file;
    }

    private static String stamp() {
        return java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
    }

    private void sanitize() {
        if (configVersion < 2) {
            // v2: bigger flood so long caves do not end in a void wall
            if (floodRadius <= 32) floodRadius = 64;
            if (floodNodeCap <= 220_000) floodNodeCap = 700_000;
        }
        if (configVersion < 9) {
            // v9: never re-hide what the client already saw (walls flickering while moving fast)
            if (rehideDistance == 48) rehideDistance = 0;
        }
        if (configVersion < 11) {
            // v11: line-of-sight gate for ores (x-ray could read ores around a corner in a connected cave)
            lineOfSightOres = true;
        }
        if (configVersion < 10) {
            // v10: End islands are unloaded (not filled with end stone); enclosed bases see void behind the walls
            voidBehindShell = true;
            endUnloadUnseen = true;
        }
        if (configVersion < 8) {
            // v8: safer pregen on live servers
            if (pregenParallel == 8) pregenParallel = 4;
            if (autoPregenParallelWithPlayers == 2) autoPregenParallelWithPlayers = 1;
        }
        if (configVersion < 7) {
            // v7: whole radius-64 cube can be flooded (giant caves no longer end in a flat wall)
            if (floodNodeCap == 700_000) floodNodeCap = 2_000_000;
        }
        if (configVersion < 6) {
            // v6: less client render lag
            if (recomputeDistance == 1.5) recomputeDistance = 3.0;
            if (stickyRevealRadius == 24.0) stickyRevealRadius = 40.0;
        }
        if (configVersion < 5) {
            // v5: 5-layer walls (fewer pop-ins), hidden zones solid instead of air
            if (shellDepth == 3) shellDepth = 5;
        }
        if (configVersion < 3) {
            // v3: faster recompute (instant patches + prediction exist now); amethyst moved to its own list
            if (recomputeMinTicks >= 4) recomputeMinTicks = 2;
            if (hiddenBlocks != null) hiddenBlocks.removeIf(s -> s.contains("amethyst") || s.equals("minecraft:calcite")
                    || s.equals("minecraft:smooth_basalt"));
        }
        if (fakeSeedHash == 0) fakeSeedHash = new java.security.SecureRandom().nextLong();
        configVersion = CURRENT_VERSION;
        floodRadius = clamp(floodRadius, 8, 80);
        floodNodeCap = clamp(floodNodeCap, 10_000, 2_200_000);
        shellDepth = clamp(shellDepth, 1, 8);
        blockEntityShellDepth = clamp(blockEntityShellDepth, 1, shellDepth);
        oreShellDepth = clamp(oreShellDepth, 1, shellDepth);
        recomputeMinTicks = clamp(recomputeMinTicks, 1, 40);
        workerThreads = clamp(workerThreads, 1, 16);
        parallelThreads = clamp(parallelThreads, 0, 64);
        resendChunksPerTick = clamp(resendChunksPerTick, 1, 128);
        maxResendChunksPerTick = clamp(maxResendChunksPerTick, 1, 128);
        instantRevealRadius = clamp(instantRevealRadius, 4, 24);
        collisionLookaheadTicks = clamp(collisionLookaheadTicks, 0, 40);
        collisionMargin = Math.max(0.0, Math.min(3.0, collisionMargin));
        stuckTicks = clamp(stuckTicks, 2, 40);
        rehideDistance = Math.max(-1, rehideDistance);
        predictShellDepth = clamp(predictShellDepth, shellDepth, 12);
        baseShellDepth = clamp(baseShellDepth, 1, shellDepth);
        predictRange = clamp(predictRange, 2, 24);
        predictVelocityTicks = clamp(predictVelocityTicks, 0, 40);
        maxSchedulesPerTick = clamp(maxSchedulesPerTick, 1, 200);
        surfaceDepth = clamp(surfaceDepth, 2, 32);
        entityCheckInterval = clamp(entityCheckInterval, 1, 20);
        entityLingerTicks = clamp(entityLingerTicks, 0, 100);
        entityPredictTicks = clamp(entityPredictTicks, 0, 20);
        if (surfaceShowAboveY < surfaceHideBelowY) surfaceShowAboveY = surfaceHideBelowY;
        if (hiddenBlocks == null) hiddenBlocks = new ArrayList<>();
        if (amethystBlocks == null) amethystBlocks = new ArrayList<>();
        if (growthBlocks == null) growthBlocks = new ArrayList<>();
        if (fullHideDimensions == null) fullHideDimensions = new ArrayList<>();
        if (splitDimensions == null) splitDimensions = new ArrayList<>();
        if (bypassGroups == null) bypassGroups = new ArrayList<>();
        if (bypassOptOut == null) bypassOptOut = new ArrayList<>();
        if (alertGroups == null) alertGroups = new ArrayList<>();
        if (seeThroughBlocks == null) seeThroughBlocks = new ArrayList<>();
        soundOcclusionLayers = clamp(soundOcclusionLayers, 1, 64);
        undergroundDepth = clamp(undergroundDepth, 3, 64);
        playerRevealRadius = clamp(playerRevealRadius, 0, 12);
        deepFlipHysteresis = clamp(deepFlipHysteresis, 1, 32);
        maxSectionUpdatesPerTick = clamp(maxSectionUpdatesPerTick, 4, 1000);
        pregenParallel = clamp(pregenParallel, 1, 64);
        autoPregenRadius = clamp(autoPregenRadius, 16, 100_000);
        autoPregenParallelWithPlayers = clamp(autoPregenParallelWithPlayers, 1, 64);
        pregenAheadChunks = clamp(pregenAheadChunks, 1, 16);
        if (autoPregenWorlds == null) autoPregenWorlds = new ArrayList<>();
        extendedFloodRadius = clamp(extendedFloodRadius, 0, 192);
        extendedNodeCap = clamp(extendedNodeCap, 10_000, 3_000_000);
        deepFlipDwellTicks = clamp(deepFlipDwellTicks, 20, 6000);
        pistonSyncPerTick = clamp(pistonSyncPerTick, 1, 64);
        pistonInstantRadius = clamp(pistonInstantRadius, 8, 192);
        pistonSyncMinTicks = clamp(pistonSyncMinTicks, 1, 100);
        if (solidBlocks == null) solidBlocks = new ArrayList<>();
        explosiveExtraRadius = clamp(explosiveExtraRadius, 0, 8);
        explosiveMaxRadius = clamp(explosiveMaxRadius, 3, 16);
        if (endDimensions == null) endDimensions = new ArrayList<>(List.of("minecraft:the_end"));
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
