package dev.guardian.raycastor.paper.gui;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;
import dev.guardian.raycastor.paper.Pregenerator;
import dev.guardian.raycastor.paper.engine.EntityCuller;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.LoadGovernor;
import dev.guardian.raycastor.paper.engine.Parallel;
import dev.guardian.raycastor.paper.engine.PlayerView;
import dev.guardian.raycastor.paper.staff.Perms;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * /guardian gui: a double-chest control panel. The main page shows the master switch, one button per category
 * and live status; each category opens its own page of toggles framed in its colour, with a lime / red pane under
 * every feature. Changes are saved to config.json and pushed to everyone right away.
 */
public final class GuardianGui implements Listener {

    private static final int SIZE = 54;
    private static final TextColor ACCENT = TextColor.color(0x3FD0E0);

    private record Toggle(Material icon, String name, String description, boolean resend,
                          Function<GuardianConfig, Boolean> get, Consumer<GuardianConfig> flip) {}

    private record Category(String name, Material icon, Material frame, TextColor color, String blurb, List<Toggle> toggles) {}

    private static final Toggle MASTER = new Toggle(Material.BEACON, "Guardian Protection", "Master switch for every protection", true,
            c -> c.enabled, c -> c.enabled = !c.enabled);

    private static final List<Category> CATEGORIES = List.of(
            new Category("World Hiding", Material.DEEPSLATE, Material.CYAN_STAINED_GLASS_PANE, TextColor.color(0x55C8D8),
                    "What the client is allowed to know\nabout the world around it", List.of(
                    new Toggle(Material.DEEPSLATE, "Deep Zone Hiding", "Nothing under Y 0 is sent\nunless you can actually see it", true,
                            c -> c.deepZoneHiding, c -> c.deepZoneHiding = !c.deepZoneHiding),
                    new Toggle(Material.STONE, "Under-Surface Hiding", "5+ layers under the ground or the\nsea floor is plain rock: caves,\nstrongholds, ancient cities", true,
                            c -> c.surfaceHiding, c -> c.surfaceHiding = !c.surfaceHiding),
                    new Toggle(Material.NETHERRACK, "Nether Full Hide", "Only 3 layers behind what you see,\nlava hides 3 deep, roof unloaded", true,
                            c -> c.netherHiding, c -> c.netherHiding = !c.netherHiding),
                    new Toggle(Material.END_STONE, "End Island Protection", "The inside of End islands is\nsolid end stone", true,
                            c -> c.endProtection, c -> c.endProtection = !c.endProtection),
                    new Toggle(Material.END_PORTAL_FRAME, "End Unload Unseen", "End bases, cities and containers\nfar from you are void (server only)", true,
                            c -> c.endUnloadUnseen, c -> c.endUnloadUnseen = !c.endUnloadUnseen),
                    new Toggle(Material.BLACK_STAINED_GLASS, "Void Behind Walls", "Inside a base, past the 3-layer wall shell\nis void: nothing to x-ray", true,
                            c -> c.voidBehindShell, c -> c.voidBehindShell = !c.voidBehindShell),
                    new Toggle(Material.COBBLED_DEEPSLATE, "Solid Unloaded Zone", "Hidden places are rock, not air:\nno sky through caves, no light patches", true,
                            c -> c.hiddenZoneSolid, c -> c.hiddenZoneSolid = !c.hiddenZoneSolid),
                    new Toggle(Material.GRANITE, "Natural Fake Rock", "Fake rock has granite, diorite, andesite,\ndirt, gravel & tuff blobs like real terrain", true,
                            c -> c.naturalFill, c -> c.naturalFill = !c.naturalFill),
                    new Toggle(Material.GRASS_BLOCK, "Underground Separation", "From the surface, nothing 10+ blocks\nunder the grass is seen, heard or ESP'd", true,
                            c -> c.undergroundSeparation, c -> c.undergroundSeparation = !c.undergroundSeparation),
                    new Toggle(Material.LODESTONE, "Deep Switching", "Below Y -15 the surface is dropped.\nCosts a full chunk re-send per switch\n(render lag). Off: surface rule covers it", true,
                            c -> c.deepSwitching, c -> c.deepSwitching = !c.deepSwitching),
                    new Toggle(Material.MOSSY_COBBLESTONE, "Unload Surface Underground", "Needs Deep Switching. 10+ blocks under\nthe grass only your base + walls are sent", true,
                            c -> c.undergroundUnloadSurface, c -> c.undergroundUnloadSurface = !c.undergroundUnloadSurface))),
            new Category("Block Patches", Material.DIAMOND_ORE, Material.LIGHT_BLUE_STAINED_GLASS_PANE, TextColor.color(0x7FB8FF),
                    "Ores, debug screens and every\nlittle leak a client can read", List.of(
                    new Toggle(Material.DIAMOND_ORE, "Ores & Containers", "Ores, chests, spawners... are\ndisguised unless visible", true,
                            c -> c.hideOres, c -> c.hideOres = !c.hideOres),
                    new Toggle(Material.RAW_GOLD_BLOCK, "Hide Every Ore", "Every _ore block, raw ore block and\nancient debris, in every dimension", true,
                            c -> c.hideAllOres, c -> c.hideAllOres = !c.hideAllOres),
                    new Toggle(Material.SPYGLASS, "Ores Need Line of Sight", "An ore in a cave you can reach but\nnot see (around a corner) stays stone", true,
                            c -> c.lineOfSightOres, c -> c.lineOfSightOres = !c.lineOfSightOres),
                    new Toggle(Material.AMETHYST_CLUSTER, "Amethyst Patch", "Geodes (budding, clusters and the\ncalcite shell) stay hidden", true,
                            c -> c.hideAmethyst, c -> c.hideAmethyst = !c.hideAmethyst),
                    new Toggle(Material.GLOWSTONE, "Light Debug Patch", "No light data for hidden places\n(F3 light level / light ESP)", true,
                            c -> c.hideLight, c -> c.hideLight = !c.hideLight),
                    new Toggle(Material.NOTE_BLOCK, "Sound Debug Patch", "Hidden sounds are dropped,\noccluded sounds are scrambled", false,
                            c -> c.hideSounds, c -> c.hideSounds = !c.hideSounds),
                    new Toggle(Material.STICKY_PISTON, "Block Events & Particles", "Chest lids, pistons, mining cracks\nand particles in hidden places", false,
                            c -> c.hideBlockEvents, c -> c.hideBlockEvents = !c.hideBlockEvents),
                    new Toggle(Material.KELP, "Growth Patch", "Kelp, crops, vines... only update\nwith line of sight", false,
                            c -> c.hideGrowth, c -> c.hideGrowth = !c.hideGrowth),
                    new Toggle(Material.MOSS_BLOCK, "Cave Biome Patch", "Hidden sections report the\nsurface biome (F3 / lush caves)", true,
                            c -> c.hideCaveBiomes, c -> c.hideCaveBiomes = !c.hideCaveBiomes),
                    new Toggle(Material.TNT, "Explosion Patch", "Hidden explosions (beds, TNT,\ncrystals) are not sent", false,
                            c -> c.hideExplosions, c -> c.hideExplosions = !c.hideExplosions))),
            new Category("Anti-ESP & Freecam", Material.ENDER_EYE, Material.PURPLE_STAINED_GLASS_PANE, TextColor.color(0xC77DFF),
                    "Players, mobs and cameras that\nshould not see through walls", List.of(
                    new Toggle(Material.ENDER_EYE, "Entity Anti-ESP", "Players & mobs behind solid walls\nare not sent (farms keep working)", false,
                            c -> c.entityCulling, c -> c.entityCulling = !c.entityCulling),
                    new Toggle(Material.SPYGLASS, "Anti-Freecam Interact", "No clicking things your real\neyes can't see", false,
                            c -> c.antiFreecamInteract, c -> c.antiFreecamInteract = !c.antiFreecamInteract),
                    new Toggle(Material.ENDER_PEARL, "Freecam Detection", "Alerts staff with\n\"Guardian: Detected Freecam\"", false,
                            c -> c.freecamDetection, c -> c.freecamDetection = !c.freecamDetection),
                    new Toggle(Material.GLASS, "Obfuscate Spectators", "Spectator = freecam:\nsame limits as everyone", true,
                            c -> c.obfuscateSpectators, c -> c.obfuscateSpectators = !c.obfuscateSpectators),
                    new Toggle(Material.WHEAT_SEEDS, "Seed Protection", "Fake hashed seed + no biome data for\nhidden chunks (breaks seed crackers)", false,
                            c -> c.seedProtection, c -> c.seedProtection = !c.seedProtection),
                    new Toggle(Material.ENDER_EYE, "Rotate Seed Each Join", "A fresh fake hashed seed per login\nso sessions can't be correlated", false,
                            c -> c.rotateSeedHash, c -> c.rotateSeedHash = !c.rotateSeedHash))),
            new Category("Performance", Material.CLOCK, Material.LIME_STAINED_GLASS_PANE, TextColor.color(0x7CE07C),
                    "Prediction, scheduling and the\nsystems that keep it smooth", List.of(
                    new Toggle(Material.COMPASS, "Movement Prediction", "Reveals ahead of where you\ndig, walk and fly", false,
                            c -> c.prediction, c -> c.prediction = !c.prediction),
                    new Toggle(Material.CLOCK, "Smart Scheduling", "Does less work when the\nserver is lagging", false,
                            c -> c.smartScheduling, c -> c.smartScheduling = !c.smartScheduling),
                    new Toggle(Material.FIRE_CHARGE, "Explosive Prediction", "Pre-reveals a ball around TNT, crystals,\nbeds & anchors before they blow", false,
                            c -> c.explosivePrediction, c -> c.explosivePrediction = !c.explosivePrediction),
                    new Toggle(Material.PISTON, "Instant Piston Doors", "Hides / reveals the moment a piston\ndoor starts and finishes moving", false,
                            c -> c.pistonInstantUpdate, c -> c.pistonInstantUpdate = !c.pistonInstantUpdate),
                    new Toggle(Material.SLIME_BLOCK, "Collision Guard", "Blocks you can touch are always real:\nno bumping into fake rock + stuck recovery", false,
                            c -> c.collisionGuard, c -> c.collisionGuard = !c.collisionGuard),
                    new Toggle(Material.TOTEM_OF_UNDYING, "Recovery System", "Rebuilds a player's view\nautomatically after an error", false,
                            c -> c.recovery, c -> c.recovery = !c.recovery))),
            new Category("World Pregen", Material.FILLED_MAP, Material.YELLOW_STAINED_GLASS_PANE, TextColor.color(0xF2D45C),
                    "Built-in chunk pregenerator\n(no Chunky needed)", List.of(
                    new Toggle(Material.MAP, "Auto Pregen", "Pregenerates every world out to\nautoPregenRadius while the server\nis empty (resumes after restarts)", false,
                            c -> c.autoPregen, c -> c.autoPregen = !c.autoPregen),
                    new Toggle(Material.FILLED_MAP, "Pregen Ahead", "Generates chunks just past players'\nview distance where they're heading", false,
                            c -> c.pregenAhead, c -> c.pregenAhead = !c.pregenAhead))),
            new Category("Staff & Bypass", Material.NAME_TAG, Material.ORANGE_STAINED_GLASS_PANE, TextColor.color(0xFFA040),
                    "Who sees the real world", List.of(
                    new Toggle(Material.COMMAND_BLOCK, "Op Bypass", "Ops see the world without protection\n(each can still switch theirs off)", true,
                            c -> c.opBypass, c -> c.opBypass = !c.opBypass),
                    new Toggle(Material.NAME_TAG, "Rank Bypass (LuckPerms)", "Groups: developer, owner (bypassGroups)\nOff = anti-xray applies to them too", true,
                            c -> c.groupBypass, c -> c.groupBypass = !c.groupBypass))));

    /** Main page: category buttons, centred on row 3. */
    private static final int[] CATEGORY_SLOTS = {19, 20, 21, 23, 24, 25};

    private static final class Holder implements InventoryHolder {
        Inventory inv;
        int page = -1; // -1 = main
        final Map<Integer, Consumer<Player>> actions = new HashMap<>();
        BukkitTask refresher;

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    // ------------------------------------------------------------------ opening

    public static void open(Player p) {
        openPage(p, -1);
        p.playSound(p.getLocation(), Sound.BLOCK_ENDER_CHEST_OPEN, 0.5f, 1.2f);
    }

    private static void openPage(Player p, int page) {
        Holder h = new Holder();
        h.page = page;
        Component title = page < 0
                ? Component.text("Guardian ", ACCENT, TextDecoration.BOLD).append(Component.text("» Control Panel", NamedTextColor.DARK_GRAY).decoration(TextDecoration.BOLD, false))
                : Component.text("Guardian ", ACCENT, TextDecoration.BOLD).append(Component.text("» " + CATEGORIES.get(page).name, NamedTextColor.DARK_GRAY).decoration(TextDecoration.BOLD, false));
        h.inv = Bukkit.createInventory(h, SIZE, title);
        render(h, p);
        p.openInventory(h.inv);
        // live status while the panel is open
        h.refresher = Bukkit.getScheduler().runTaskTimer(GuardianPlugin.instance(), () -> {
            if (!p.isOnline() || p.getOpenInventory().getTopInventory().getHolder() != h) {
                h.refresher.cancel();
                return;
            }
            render(h, p);
        }, 20L, 20L);
    }

    // ------------------------------------------------------------------ rendering

    private static void render(Holder h, Player viewer) {
        h.actions.clear();
        if (h.page < 0) renderMain(h, viewer);
        else renderCategory(h, viewer, CATEGORIES.get(h.page));
    }

    private static void renderMain(Holder h, Player viewer) {
        Inventory inv = h.inv;
        GuardianConfig cfg = GuardianConfig.get();
        frame(inv, Material.BLACK_STAINED_GLASS_PANE, Material.CYAN_STAINED_GLASS_PANE);

        // header: master switch
        boolean on = cfg.enabled;
        List<Component> masterLore = new ArrayList<>();
        masterLore.add(gray("Turns every protection on or off"));
        masterLore.add(Component.empty());
        masterLore.add(state(on));
        masterLore.add(hint(viewer, on ? "Click to disable" : "Click to enable"));
        inv.setItem(4, item(on ? Material.BEACON : Material.BARRIER,
                Component.text("Guardian Protection", on ? NamedTextColor.GREEN : NamedTextColor.RED, TextDecoration.BOLD), masterLore, on));
        h.actions.put(4, p -> toggle(p, h, MASTER));

        // categories
        for (int i = 0; i < CATEGORIES.size(); i++) {
            Category c = CATEGORIES.get(i);
            int enabled = 0;
            List<Component> lore = new ArrayList<>();
            for (String l : c.blurb.split("\n")) lore.add(gray(l));
            lore.add(Component.empty());
            for (Toggle t : c.toggles) {
                boolean tOn = t.get.apply(cfg);
                if (tOn) enabled++;
                lore.add(Component.text(tOn ? " ✔ " : " ✘ ", tOn ? NamedTextColor.GREEN : NamedTextColor.RED)
                        .append(Component.text(t.name, NamedTextColor.GRAY)).decoration(TextDecoration.ITALIC, false));
            }
            lore.add(Component.empty());
            lore.add(Component.text(enabled + "/" + c.toggles.size() + " enabled", NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false));
            lore.add(Component.text("» Click to open", ACCENT).decoration(TextDecoration.ITALIC, false));
            int slot = CATEGORY_SLOTS[i];
            inv.setItem(slot, item(c.icon, Component.text(c.name, c.color, TextDecoration.BOLD), lore, false));
            final int page = i;
            h.actions.put(slot, p -> {
                p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 0.7f, 1.0f);
                openPage(p, page);
            });
        }

        // footer
        inv.setItem(39, statusItem(viewer, cfg));
        inv.setItem(40, pregenItem());
        bypassItem(h, viewer, 41);
        closeButton(h, 49);
    }

    private static void renderCategory(Holder h, Player viewer, Category c) {
        Inventory inv = h.inv;
        GuardianConfig cfg = GuardianConfig.get();
        frame(inv, Material.BLACK_STAINED_GLASS_PANE, c.frame);

        List<Component> headLore = new ArrayList<>();
        for (String l : c.blurb.split("\n")) headLore.add(gray(l));
        inv.setItem(4, item(c.icon, Component.text(c.name, c.color, TextDecoration.BOLD), headLore, true));

        // spread the toggles across the row(s) so a short category still looks centred
        int n = c.toggles.size();
        int firstRow = Math.min(n, 7), secondRow = n - firstRow;
        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < firstRow; i++) slots.add(centred(10, firstRow, i));
        for (int i = 0; i < secondRow; i++) slots.add(centred(28, secondRow, i));

        for (int i = 0; i < n; i++) {
            Toggle t = c.toggles.get(i);
            boolean on = t.get.apply(cfg);
            int slot = slots.get(i);
            List<Component> lore = new ArrayList<>();
            for (String l : t.description.split("\n")) lore.add(gray(l));
            lore.add(Component.empty());
            lore.add(state(on));
            lore.add(hint(viewer, on ? "Click to disable" : "Click to enable"));
            inv.setItem(slot, item(t.icon, Component.text(t.name, on ? NamedTextColor.GREEN : NamedTextColor.RED, TextDecoration.BOLD), lore, on));
            inv.setItem(slot + 9, item(on ? Material.LIME_STAINED_GLASS_PANE : Material.RED_STAINED_GLASS_PANE,
                    Component.text(on ? "● Enabled" : "● Disabled", on ? NamedTextColor.GREEN : NamedTextColor.RED, TextDecoration.BOLD),
                    List.of(hint(viewer, "Click to toggle " + t.name)), false));
            h.actions.put(slot, p -> toggle(p, h, t));
            h.actions.put(slot + 9, p -> toggle(p, h, t));
        }

        if (c.name.equals("World Pregen")) inv.setItem(49 - 9, pregenItem());
        if (c.name.equals("Staff & Bypass")) bypassItem(h, viewer, 49 - 9);

        inv.setItem(45, item(Material.ARROW, Component.text("« Back", NamedTextColor.YELLOW, TextDecoration.BOLD),
                List.of(gray("Return to the control panel")), false));
        h.actions.put(45, p -> {
            p.playSound(p.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 0.7f, 0.8f);
            openPage(p, -1);
        });
        inv.setItem(48, statusItem(viewer, cfg));
        closeButton(h, 49);
        int enabled = 0;
        for (Toggle t : c.toggles) if (t.get.apply(cfg)) enabled++;
        inv.setItem(50, item(Material.PAPER, Component.text(enabled + "/" + n + " enabled", NamedTextColor.WHITE, TextDecoration.BOLD),
                List.of(gray("Changes are saved to config.json"), gray("and applied to everyone instantly")), false));
    }

    /** Slot of the i-th of `count` items centred in the 7-wide row starting at rowStart. */
    private static int centred(int rowStart, int count, int i) {
        if (count >= 7) return rowStart + i;
        // gaps between items when there is room (looks less cramped), otherwise packed and centred
        if (count <= 4) {
            int width = count * 2 - 1;
            return rowStart + (7 - width) / 2 + i * 2;
        }
        return rowStart + (7 - count) / 2 + i;
    }

    /** Dark background, coloured border, accent corners. */
    private static void frame(Inventory inv, Material background, Material border) {
        ItemStack bg = filler(background);
        ItemStack edge = filler(border);
        for (int i = 0; i < SIZE; i++) {
            int row = i / 9, col = i % 9;
            boolean onEdge = row == 0 || row == 5 || col == 0 || col == 8;
            inv.setItem(i, onEdge ? edge : bg);
        }
        ItemStack corner = filler(Material.WHITE_STAINED_GLASS_PANE);
        for (int s : new int[]{0, 8, 45, 53}) inv.setItem(s, corner);
    }

    private static ItemStack filler(Material m) {
        ItemStack s = new ItemStack(m);
        ItemMeta meta = s.getItemMeta();
        meta.displayName(Component.text(" "));
        meta.setHideTooltip(true);
        s.setItemMeta(meta);
        return s;
    }

    private static ItemStack statusItem(Player viewer, GuardianConfig cfg) {
        PlayerView v = GuardianManager.get(viewer);
        double mspt = LoadGovernor.mspt();
        NamedTextColor msptColor = mspt < 30 ? NamedTextColor.GREEN : mspt < 45 ? NamedTextColor.YELLOW : NamedTextColor.RED;
        List<Component> info = new ArrayList<>();
        info.add(line("MSPT", Component.text(String.format("%.1f", mspt), msptColor)
                .append(Component.text(" (" + LoadGovernor.describe() + ")", NamedTextColor.DARK_GRAY))));
        info.add(line("Flood radius", value(LoadGovernor.floodRadius() + " / " + cfg.floodRadius)));
        info.add(line("Last flood", value(String.format("%.2f ms", GuardianManager.lastComputeNanos / 1_000_000.0))));
        info.add(line("Threads", value(cfg.workerThreads + " flood + " + Parallel.threads() + " parallel")));
        info.add(Component.empty());
        info.add(line("Flood-casts", value(String.valueOf(GuardianManager.computeCount))));
        info.add(line("Instant reveals", value(String.valueOf(GuardianManager.instantPatches))));
        info.add(line("Collision reveals", value(String.valueOf(GuardianManager.collisionReveals))));
        info.add(line("Stuck fixes", value(String.valueOf(GuardianManager.stuckFixes))));
        info.add(line("Piston syncs", value(String.valueOf(GuardianManager.pistonSyncs))));
        info.add(line("Explosions predicted", value(String.valueOf(GuardianManager.explosionPredictions))));
        info.add(line("Recoveries", value(String.valueOf(GuardianManager.recoveries))));
        info.add(Component.empty());
        info.add(line("You", value(v == null ? "-" : v.mode + (v.deep ? " (deep)" : "") + ", " + v.sentChunks.size() + " chunks")));
        info.add(Component.text("Updates every second", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        return item(Material.KNOWLEDGE_BOOK, Component.text("Live Status", ACCENT, TextDecoration.BOLD), info, false);
    }

    private static ItemStack pregenItem() {
        List<Component> lore = new ArrayList<>();
        for (String l : Pregenerator.status().split("\n")) lore.add(gray(l));
        lore.add(Component.empty());
        lore.add(Component.text("/guardian pregen <radius> [world]", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        return item(Material.GRASS_BLOCK, Component.text("Pregenerator", TextColor.color(0xF2D45C), TextDecoration.BOLD), lore, false);
    }

    private static void bypassItem(Holder h, Player viewer, int slot) {
        if (!Perms.canBypass(viewer)) return;
        boolean on = Perms.bypasses(viewer);
        h.inv.setItem(slot, item(on ? Material.LIME_DYE : Material.GRAY_DYE,
                Component.text("Your Bypass: " + (on ? "ON" : "OFF"), on ? NamedTextColor.GREEN : NamedTextColor.RED, TextDecoration.BOLD),
                List.of(gray(on ? "You see the world without protection" : "Anti-xray applies to you like everyone"),
                        gray("Only affects you (owner / developer / op)"),
                        Component.empty(),
                        Component.text("» Click to toggle", ACCENT).decoration(TextDecoration.ITALIC, false)), on));
        h.actions.put(slot, p -> {
            boolean now = Perms.toggleOwn(p);
            GuardianManager.resync(p);
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, now ? 1.6f : 0.7f);
            render(h, p);
        });
    }

    private static void closeButton(Holder h, int slot) {
        h.inv.setItem(slot, item(Material.BARRIER, Component.text("Close", NamedTextColor.RED, TextDecoration.BOLD), List.of(), false));
        h.actions.put(slot, p -> {
            p.playSound(p.getLocation(), Sound.BLOCK_ENDER_CHEST_CLOSE, 0.5f, 1.2f);
            p.closeInventory();
        });
    }

    // ------------------------------------------------------------------ actions

    private static void toggle(Player p, Holder h, Toggle t) {
        if (!p.hasPermission("guardian.admin")) {
            p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.6f, 1.0f);
            return;
        }
        t.flip.accept(GuardianConfig.get());
        GuardianConfig.save();
        Perms.invalidate();
        if (t.resend) GuardianManager.requestResendEveryone();
        if (!GuardianConfig.get().entityCulling) EntityCuller.showAll();
        boolean on = t.get.apply(GuardianConfig.get());
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, on ? 1.6f : 0.7f);
        render(h, p);
    }

    // ------------------------------------------------------------------ item helpers

    private static Component state(boolean on) {
        return Component.text(on ? "● ENABLED" : "● DISABLED", on ? NamedTextColor.GREEN : NamedTextColor.RED, TextDecoration.BOLD)
                .decoration(TextDecoration.ITALIC, false);
    }

    private static Component hint(Player viewer, String text) {
        if (!viewer.hasPermission("guardian.admin")) {
            return Component.text("✘ You need guardian.admin to change this", NamedTextColor.DARK_RED).decoration(TextDecoration.ITALIC, false);
        }
        return Component.text("» " + text, ACCENT).decoration(TextDecoration.ITALIC, false);
    }

    private static Component line(String key, Component value) {
        return Component.text(key + ": ", NamedTextColor.GRAY).append(value).decoration(TextDecoration.ITALIC, false);
    }

    private static Component value(String s) {
        return Component.text(s, NamedTextColor.WHITE);
    }

    private static Component gray(String s) {
        return Component.text(s, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack item(Material m, Component name, List<Component> lore, boolean glint) {
        ItemStack s = new ItemStack(m);
        ItemMeta meta = s.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        meta.setEnchantmentGlintOverride(glint);
        meta.addItemFlags(ItemFlag.values());
        s.setItemMeta(meta);
        return s;
    }

    // ------------------------------------------------------------------ events

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() != e.getView().getTopInventory()) return;
        Consumer<Player> action = h.actions.get(e.getSlot());
        if (action != null) action.accept(p);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder) e.setCancelled(true);
    }
}
