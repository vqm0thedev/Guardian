package dev.guardian.raycastor.paper.staff;

import dev.guardian.raycastor.paper.GuardianPlugin;
import dev.guardian.raycastor.paper.engine.BlockReader;
import dev.guardian.raycastor.paper.engine.BlockRules;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.PlayerView;
import dev.guardian.raycastor.paper.engine.RevealMap;
import dev.guardian.raycastor.paper.engine.Visibility;
import dev.guardian.raycastor.paper.net.PacketInterceptor;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * /guardian spectate &lt;player&gt;: staff become an invisible no-clip watcher (vanilla spectator mode: no hitting, no
 * interacting, no item pickup), hidden from every non-op. Ops see a floating "Guardian Spectator" tag where they are.
 * The view switches between the real world and the target's exact point of view (the world exactly as Guardian sends
 * it to the target's client, so you see what their freecam / x-ray could see). A fake base (honeypot) can be sent to
 * the target's client only, deep in rock they can't see: if they head for it, they are cheating. /guardian unspectate
 * puts everything back: position, inventory, game mode, health, effects. The saved state is also on disk, so a crash
 * or disconnect mid-session never loses anyone's inventory.
 */
public final class Spectate {
    private Spectate() {}

    public static final String TAG = "guardian_spectate_tag";

    private static final class FakeBase {
        UUID target;
        String world;
        int cx, cy, cz;
        Long2ObjectOpenHashMap<BlockState> blocks;
        int[] entityIds;
        boolean alerted;
    }

    private static final class Session {
        UUID staff;
        UUID target;
        String targetName;
        TextDisplay tag;
        BossBar bar;
        FakeBase base;
        long started = System.currentTimeMillis();
    }

    private static final Map<UUID, Session> SESSIONS = new HashMap<>();
    private static BukkitTask task;

    // ------------------------------------------------------------------ lifecycle

    public static void enable() {
        task = Bukkit.getScheduler().runTaskTimer(GuardianPlugin.instance(), Spectate::tick, 1L, 1L);
        for (Player p : Bukkit.getOnlinePlayers()) restoreLeftover(p);
    }

    public static void disable() {
        for (UUID id : new ArrayList<>(SESSIONS.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) stop(p, false);
        }
        SESSIONS.clear();
        if (task != null) task.cancel();
        task = null;
    }

    public static boolean isSpectating(Player p) {
        return SESSIONS.containsKey(p.getUniqueId());
    }

    // ------------------------------------------------------------------ commands

    public static void command(CommandSender sender, String[] args) {
        if (!(sender instanceof Player staff)) {
            sender.sendMessage("Players only.");
            return;
        }
        String a = args.length > 1 ? args[1] : "";
        Session s = SESSIONS.get(staff.getUniqueId());
        switch (a.toLowerCase()) {
            case "" -> {
                if (s != null) menu(staff, s);
                else staff.sendMessage(Component.text("Usage: /guardian spectate <player>", NamedTextColor.RED));
            }
            case "menu" -> { if (need(staff, s)) menu(staff, s); }
            case "view" -> { if (need(staff, s)) toggleView(staff, s); }
            case "fakebase" -> { if (need(staff, s)) toggleFakeBase(staff, s); }
            case "alerts" -> { if (need(staff, s)) alerts(staff); }
            case "tp" -> { if (need(staff, s)) teleportToTarget(staff, s); }
            case "camera" -> {
                if (!need(staff, s)) return;
                Player t = Bukkit.getPlayer(s.target);
                if (t == null) staff.sendMessage(Component.text("Target is offline", NamedTextColor.RED));
                else {
                    if (!t.getWorld().equals(staff.getWorld())) staff.teleport(t.getLocation());
                    staff.setSpectatorTarget(t);
                    staff.sendMessage(Component.text("Looking through " + t.getName() + "'s eyes - sneak (shift) to leave the camera", NamedTextColor.AQUA));
                }
            }
            default -> {
                Player t = Bukkit.getPlayerExact(a);
                if (t == null) {
                    staff.sendMessage(Component.text("Player " + a + " is not online", NamedTextColor.RED));
                } else if (t == staff) {
                    staff.sendMessage(Component.text("You can't spectate yourself", NamedTextColor.RED));
                } else {
                    start(staff, t);
                }
            }
        }
    }

    private static boolean need(Player staff, Session s) {
        if (s != null) return true;
        staff.sendMessage(Component.text("You are not spectating anyone. /guardian spectate <player>", NamedTextColor.RED));
        return false;
    }

    // ------------------------------------------------------------------ start / stop

    private static void start(Player staff, Player target) {
        Session s = SESSIONS.get(staff.getUniqueId());
        if (s != null) {
            // switch target, keep the saved state
            removeFakeBase(s);
            s.target = target.getUniqueId();
            s.targetName = target.getName();
        } else {
            saveState(staff);
            s = new Session();
            s.staff = staff.getUniqueId();
            s.target = target.getUniqueId();
            s.targetName = target.getName();
            SESSIONS.put(staff.getUniqueId(), s);
            staff.getInventory().clear();
            for (PotionEffect e : staff.getActivePotionEffects()) staff.removePotionEffect(e.getType());
            staff.setGameMode(GameMode.SPECTATOR);
            for (Player o : Bukkit.getOnlinePlayers()) {
                if (o != staff && !isStaffViewer(o)) o.hidePlayer(GuardianPlugin.instance(), staff);
            }
            s.bar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS);
            staff.showBossBar(s.bar);
        }
        PlayerView sv = GuardianManager.ensure(staff);
        PlayerView tv = GuardianManager.ensure(target);
        sv.spectating = true;
        sv.spectateRealView = false;
        sv.mirror = tv;
        resetView(sv);

        Location behind = target.getLocation().clone().add(target.getLocation().getDirection().multiply(-3)).add(0, 1.5, 0);
        behind.setDirection(target.getLocation().toVector().subtract(behind.toVector()));
        staff.teleport(behind);
        spawnTag(staff, s);
        staff.sendMessage(Component.text("Now spectating " + target.getName() + " - you see their point of view", NamedTextColor.LIGHT_PURPLE));
        menu(staff, s);
    }

    /** End the session and put the staff member back exactly as they were. */
    public static void stop(Player staff, boolean message) {
        Session s = SESSIONS.remove(staff.getUniqueId());
        if (s == null) {
            if (message) staff.sendMessage(Component.text("You are not spectating anyone", NamedTextColor.RED));
            return;
        }
        removeFakeBase(s);
        if (s.tag != null) s.tag.remove();
        if (s.bar != null) staff.hideBossBar(s.bar);
        staff.setSpectatorTarget(null);
        PlayerView sv = GuardianManager.get(staff);
        if (sv != null) {
            sv.spectating = false;
            sv.mirror = null;
            sv.spectateRealView = false;
            resetView(sv);
        }
        for (Player o : Bukkit.getOnlinePlayers()) o.showPlayer(GuardianPlugin.instance(), staff);
        restoreState(staff);
        if (message) staff.sendMessage(Component.text("Stopped spectating - you're back where you were", NamedTextColor.GREEN));
    }

    /** Throw away the view and rebuild every chunk for this player (mode / mirror changed). */
    private static void resetView(PlayerView v) {
        GuardianManager.rebuild(v);
    }

    // ------------------------------------------------------------------ HUD

    private static void menu(Player staff, Session s) {
        PlayerView sv = GuardianManager.get(staff);
        boolean pov = sv != null && !sv.spectateRealView;
        Component line = Component.text("━━━━━━━━ Guardian Spectator ━━━━━━━━", NamedTextColor.DARK_PURPLE, TextDecoration.BOLD);
        staff.sendMessage(line);
        staff.sendMessage(Component.text(" Watching: ", NamedTextColor.GRAY).append(Component.text(s.targetName, NamedTextColor.AQUA, TextDecoration.BOLD)));
        staff.sendMessage(Component.text(" ")
                .append(button("[Leave]", NamedTextColor.RED, "/guardian unspectate", "Back to your position and inventory"))
                .append(Component.text(" "))
                .append(button(pov ? "[View: Their POV]" : "[View: Real world]", pov ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GREEN,
                        "/guardian spectate view", "Switch between the real world (bypass)\nand exactly what their client sees"))
                .append(Component.text(" "))
                .append(button(s.base == null ? "[Spawn fake base]" : "[Remove fake base]", NamedTextColor.GOLD,
                        "/guardian spectate fakebase", "A fake base only THEY can get, hidden in rock\nthey can't see. Going for it = x-ray / freecam")));
        staff.sendMessage(Component.text(" ")
                .append(button("[Alerts]", NamedTextColor.YELLOW, "/guardian spectate alerts", "Latest freecam / fake base alerts"))
                .append(Component.text(" "))
                .append(button("[Teleport to them]", NamedTextColor.AQUA, "/guardian spectate tp", "Fly to their position"))
                .append(Component.text(" "))
                .append(button("[Their camera]", NamedTextColor.AQUA, "/guardian spectate camera", "Look through their eyes (shift to leave)")));
        staff.sendMessage(line);
    }

    private static Component button(String text, NamedTextColor color, String cmd, String hover) {
        return Component.text(text, color, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand(cmd))
                .hoverEvent(HoverEvent.showText(Component.text(hover, NamedTextColor.GRAY)));
    }

    private static void toggleView(Player staff, Session s) {
        PlayerView sv = GuardianManager.ensure(staff);
        sv.spectateRealView = !sv.spectateRealView;
        resetView(sv);
        staff.sendMessage(sv.spectateRealView
                ? Component.text("View: REAL WORLD (no protection)", NamedTextColor.GREEN)
                : Component.text("View: " + s.targetName + "'s POV (exactly what their client gets)", NamedTextColor.LIGHT_PURPLE));
        menu(staff, s);
    }

    private static void alerts(Player staff) {
        List<String> list = FreecamDetector.recentAlerts();
        staff.sendMessage(Component.text("━━━ Guardian alerts (" + list.size() + ") ━━━", NamedTextColor.YELLOW, TextDecoration.BOLD));
        if (list.isEmpty()) staff.sendMessage(Component.text(" none yet", NamedTextColor.GRAY));
        for (String l : list) staff.sendMessage(Component.text(" " + l, NamedTextColor.GRAY));
    }

    private static void teleportToTarget(Player staff, Session s) {
        Player t = Bukkit.getPlayer(s.target);
        if (t == null) {
            staff.sendMessage(Component.text("Target is offline", NamedTextColor.RED));
            return;
        }
        staff.setSpectatorTarget(null);
        staff.teleport(t.getLocation().clone().add(0, 1.5, 0));
    }

    private static boolean isStaffViewer(Player p) {
        return p.isOp() || p.hasPermission("guardian.admin");
    }

    // ------------------------------------------------------------------ tick

    private static int ticks;

    private static void tick() {
        ticks++;
        if (SESSIONS.isEmpty()) return;
        for (Session s : new ArrayList<>(SESSIONS.values())) {
            Player staff = Bukkit.getPlayer(s.staff);
            if (staff == null) continue;
            if (staff.getGameMode() != GameMode.SPECTATOR) staff.setGameMode(GameMode.SPECTATOR);
            Player target = Bukkit.getPlayer(s.target);
            if (s.tag != null) {
                if (!s.tag.isValid() || !s.tag.getWorld().equals(staff.getWorld())) {
                    if (s.tag.isValid()) s.tag.remove();
                    spawnTag(staff, s);
                } else {
                    s.tag.teleport(staff.getLocation().add(0, 2.3, 0));
                }
            }
            if (ticks % 10 == 0) {
                PlayerView sv = GuardianManager.get(staff);
                boolean pov = sv != null && !sv.spectateRealView;
                String state;
                if (target == null) state = "OFFLINE";
                else if (!target.getWorld().equals(staff.getWorld())) state = "other world";
                else state = String.format("%.0f blocks away, Y %d", target.getLocation().distance(staff.getLocation()), target.getLocation().getBlockY());
                double score = target == null ? 0 : FreecamDetector.score(target.getUniqueId());
                s.bar.name(Component.text("👁 Watching ", NamedTextColor.GRAY)
                        .append(Component.text(s.targetName, NamedTextColor.AQUA, TextDecoration.BOLD))
                        .append(Component.text("  •  " + (pov ? "Their POV" : "Real world"), pov ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GREEN))
                        .append(Component.text("  •  " + state, NamedTextColor.GRAY))
                        .append(Component.text("  •  Fake base: " + (s.base == null ? "off" : "ON"), s.base == null ? NamedTextColor.DARK_GRAY : NamedTextColor.GOLD)));
                s.bar.progress((float) Math.max(0.02, Math.min(1.0, 1.0 - score / 20.0)));
                s.bar.color(score >= 10 ? BossBar.Color.RED : score >= 3 ? BossBar.Color.YELLOW : BossBar.Color.PURPLE);
                staff.sendActionBar(Component.text("Freecam evidence on " + s.targetName + ": ", NamedTextColor.GRAY)
                        .append(Component.text(String.format("%.1f/20", score), score >= 6 ? NamedTextColor.RED : score >= 3 ? NamedTextColor.YELLOW : NamedTextColor.GREEN))
                        .append(Component.text("   •   /guardian spectate menu", NamedTextColor.DARK_GRAY)));
                checkFakeBase(s, target);
            }
        }
    }

    // ------------------------------------------------------------------ "Guardian Spectator" tag for ops

    private static void spawnTag(Player staff, Session s) {
        if (s.tag != null && s.tag.isValid()) {
            s.tag.text(tagText(staff, s));
            return;
        }
        s.tag = staff.getWorld().spawn(staff.getLocation().add(0, 2.3, 0), TextDisplay.class, d -> {
            d.setPersistent(false);
            d.setVisibleByDefault(false);
            d.addScoreboardTag(TAG);
            d.setBillboard(Display.Billboard.CENTER);
            d.setSeeThrough(true);
            d.setShadowed(true);
            d.setBackgroundColor(Color.fromARGB(140, 40, 0, 60));
            d.setTeleportDuration(1);
            d.text(tagText(staff, s));
        });
        for (Player o : Bukkit.getOnlinePlayers()) {
            if (o != staff && isStaffViewer(o)) o.showEntity(GuardianPlugin.instance(), s.tag);
        }
    }

    private static Component tagText(Player staff, Session s) {
        return Component.text("Guardian Spectator", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD)
                .append(Component.newline())
                .append(Component.text(staff.getName(), NamedTextColor.WHITE))
                .append(Component.text(" (Watching: " + s.targetName + ")", NamedTextColor.GRAY));
    }

    // ------------------------------------------------------------------ join / quit

    public static void onJoin(Player p) {
        restoreLeftover(p);
        for (Session s : SESSIONS.values()) {
            Player staff = Bukkit.getPlayer(s.staff);
            if (staff == null || staff == p) continue;
            if (isStaffViewer(p)) {
                if (s.tag != null && s.tag.isValid()) p.showEntity(GuardianPlugin.instance(), s.tag);
            } else {
                p.hidePlayer(GuardianPlugin.instance(), staff);
            }
        }
    }

    public static void onQuit(Player p) {
        if (SESSIONS.containsKey(p.getUniqueId())) stop(p, false);
        for (Session s : SESSIONS.values()) {
            if (p.getUniqueId().equals(s.target)) {
                if (s.base != null) s.base = null; // their view (and the fake base with it) is gone
                Player staff = Bukkit.getPlayer(s.staff);
                if (staff != null) staff.sendMessage(Component.text(s.targetName + " left the game", NamedTextColor.YELLOW));
            }
        }
    }

    // ------------------------------------------------------------------ saved state (on disk until restored)

    private static File stateFile(UUID id) {
        return new File(GuardianPlugin.instance().getDataFolder(), "spectate/" + id + ".yml");
    }

    private static void saveState(Player p) {
        YamlConfiguration y = new YamlConfiguration();
        y.set("location", p.getLocation());
        y.set("gamemode", p.getGameMode().name());
        y.set("inventory", java.util.Arrays.asList(p.getInventory().getContents()));
        y.set("enderchest-untouched", true);
        y.set("health", p.getHealth());
        y.set("food", p.getFoodLevel());
        y.set("saturation", p.getSaturation());
        y.set("exp", p.getExp());
        y.set("level", p.getLevel());
        y.set("allow-flight", p.getAllowFlight());
        y.set("flying", p.isFlying());
        y.set("fire", p.getFireTicks());
        y.set("fall", p.getFallDistance());
        y.set("effects", new ArrayList<>(p.getActivePotionEffects()));
        try {
            File f = stateFile(p.getUniqueId());
            f.getParentFile().mkdirs();
            y.save(f);
        } catch (Exception e) {
            GuardianPlugin.LOGGER.error("Could not save spectate state for {}", p.getName(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void restoreState(Player p) {
        File f = stateFile(p.getUniqueId());
        if (!f.exists()) {
            p.setGameMode(Bukkit.getDefaultGameMode());
            return;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        try {
            p.setSpectatorTarget(null);
            GameMode gm = GameMode.valueOf(y.getString("gamemode", "SURVIVAL"));
            p.setGameMode(gm);
            Location loc = y.getLocation("location");
            if (loc != null) p.teleport(loc);
            List<?> inv = y.getList("inventory");
            if (inv != null) {
                ItemStack[] items = new ItemStack[p.getInventory().getSize()];
                for (int i = 0; i < items.length && i < inv.size(); i++) items[i] = inv.get(i) instanceof ItemStack is ? is : null;
                p.getInventory().setContents(items);
            }
            p.setHealth(Math.min(y.getDouble("health", 20), p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue()));
            p.setFoodLevel(y.getInt("food", 20));
            p.setSaturation((float) y.getDouble("saturation", 5));
            p.setExp((float) y.getDouble("exp", 0));
            p.setLevel(y.getInt("level", 0));
            p.setAllowFlight(y.getBoolean("allow-flight", gm == GameMode.CREATIVE));
            if (p.getAllowFlight()) p.setFlying(y.getBoolean("flying", false));
            p.setFireTicks(y.getInt("fire", 0));
            p.setFallDistance((float) y.getDouble("fall", 0));
            for (PotionEffect e : p.getActivePotionEffects()) p.removePotionEffect(e.getType());
            List<?> effects = y.getList("effects");
            if (effects != null) for (Object o : effects) if (o instanceof PotionEffect e) p.addPotionEffect(e);
            p.updateInventory();
            if (!f.delete()) f.deleteOnExit();
        } catch (Exception e) {
            GuardianPlugin.LOGGER.error("Could not restore spectate state for {} (kept in {})", p.getName(), f, e);
        }
    }

    /** Crash or plugin reload mid-session: the state file is still there, give it back on join. */
    private static void restoreLeftover(Player p) {
        if (SESSIONS.containsKey(p.getUniqueId())) return;
        if (!stateFile(p.getUniqueId()).exists()) return;
        for (Player o : Bukkit.getOnlinePlayers()) o.showPlayer(GuardianPlugin.instance(), p);
        restoreState(p);
        p.sendMessage(Component.text("[Guardian] your last spectate session was interrupted - position and inventory restored", NamedTextColor.YELLOW));
    }

    // ------------------------------------------------------------------ fake base (honeypot)

    private static void toggleFakeBase(Player staff, Session s) {
        if (s.base != null) {
            removeFakeBase(s);
            staff.sendMessage(Component.text("Fake base removed", NamedTextColor.GOLD));
            menu(staff, s);
            return;
        }
        Player target = Bukkit.getPlayer(s.target);
        PlayerView tv = target == null ? null : GuardianManager.get(target);
        if (tv == null || !tv.active() || tv.reveal == null) {
            staff.sendMessage(Component.text("Can't place a fake base: target is offline or not protected (bypass?)", NamedTextColor.RED));
            return;
        }
        ServerLevel level = GuardianManager.level(target.getWorld());
        int[] spot = findSpot(tv, level, target.getLocation());
        if (spot == null) {
            staff.sendMessage(Component.text("No hidden solid rock found near them for a fake base - try again elsewhere", NamedTextColor.RED));
            return;
        }
        FakeBase b = new FakeBase();
        b.target = target.getUniqueId();
        b.world = target.getWorld().getName();
        b.cx = spot[0];
        b.cy = spot[1];
        b.cz = spot[2];
        b.blocks = baseBlocks(b.cx, b.cy, b.cz);
        tv.honeypot = b.blocks;
        GuardianManager.resendCells(tv, level, b.blocks.keySet());
        PlayerView sv = GuardianManager.get(staff);
        if (sv != null && sv.effective() == tv) GuardianManager.resendCells(sv, level, b.blocks.keySet());

        // decoration entities: an elytra in an item frame and an armor stand, sent to the target's client only
        List<Packet<?>> spawn = new ArrayList<>();
        ItemFrame frame = new ItemFrame(level, new BlockPos(b.cx + 2, b.cy, b.cz), Direction.WEST);
        frame.setItem(CraftItemStack.asNMSCopy(new ItemStack(Material.ELYTRA)), false, false);
        spawn.add(new ClientboundAddEntityPacket(frame, Direction.WEST.get3DDataValue(), new BlockPos(b.cx + 2, b.cy, b.cz)));
        var frameData = frame.getEntityData().getNonDefaultValues();
        if (frameData != null) spawn.add(new ClientboundSetEntityDataPacket(frame.getId(), frameData));
        ArmorStand stand = new ArmorStand(level, b.cx + 1.5, b.cy - 2, b.cz + 1.5);
        spawn.add(new ClientboundAddEntityPacket(stand.getId(), stand.getUUID(), b.cx + 1.5, b.cy - 2, b.cz + 1.5,
                0f, 135f, EntityType.ARMOR_STAND, 0, Vec3.ZERO, 135f));
        var standData = stand.getEntityData().getNonDefaultValues();
        if (standData != null) spawn.add(new ClientboundSetEntityDataPacket(stand.getId(), standData));
        b.entityIds = new int[]{frame.getId(), stand.getId()};
        for (Packet<?> p : spawn) PacketInterceptor.sendTrusted(tv, p);
        if (sv != null) for (Packet<?> p : spawn) PacketInterceptor.sendTrusted(sv, p);

        s.base = b;
        staff.sendMessage(Component.text("Fake base sent to " + s.targetName + "'s client only at " + b.cx + " " + b.cy + " " + b.cz
                + " - it's buried in rock they can't see. If they go for it, they're cheating.", NamedTextColor.GOLD));
        menu(staff, s);
    }

    private static void removeFakeBase(Session s) {
        FakeBase b = s.base;
        if (b == null) return;
        s.base = null;
        Player target = Bukkit.getPlayer(b.target);
        Player staff = Bukkit.getPlayer(s.staff);
        org.bukkit.World w = Bukkit.getWorld(b.world);
        if (w == null) return;
        ServerLevel level = GuardianManager.level(w);
        Packet<?> remove = new ClientboundRemoveEntitiesPacket(b.entityIds);
        PlayerView tv = target == null ? null : GuardianManager.get(target);
        if (tv != null && tv.honeypot == b.blocks) {
            tv.honeypot = null;
            GuardianManager.resendCells(tv, level, b.blocks.keySet());
            PacketInterceptor.sendTrusted(tv, remove);
        }
        PlayerView sv = staff == null ? null : GuardianManager.get(staff);
        if (sv != null) {
            GuardianManager.resendCells(sv, level, b.blocks.keySet());
            PacketInterceptor.sendTrusted(sv, remove);
        }
    }

    /** The target walks / digs / flies towards a base they never could have seen. */
    private static void checkFakeBase(Session s, Player target) {
        FakeBase b = s.base;
        if (b == null || b.alerted || target == null || !target.getWorld().getName().equals(b.world)) return;
        Location l = target.getLocation();
        double dx = l.getX() - (b.cx + 0.5), dy = l.getY() - b.cy, dz = l.getZ() - (b.cz + 0.5);
        if (dx * dx + dy * dy + dz * dz > 7 * 7) return;
        b.alerted = true;
        String msg = target.getName() + " reached the fake base at " + b.cx + " " + b.cy + " " + b.cz
                + " (it was never visible to them: x-ray / freecam)";
        FreecamDetector.remember("FAKE BASE " + msg);
        GuardianPlugin.LOGGER.warn("Guardian: {}", msg);
        Component c = Component.text("Guardian: ", NamedTextColor.DARK_AQUA, TextDecoration.BOLD)
                .append(Component.text(msg, NamedTextColor.RED).decoration(TextDecoration.BOLD, false));
        for (Player p : Bukkit.getOnlinePlayers()) if (Perms.receivesAlerts(p)) p.sendMessage(c);
    }

    /**
     * A 9x9x9 block of solid rock 16-32 blocks from the target, completely hidden from them (not revealed by their
     * flood-cast, under the surface / in the hidden zone), so the only way to know the base is there is to cheat.
     */
    private static int[] findSpot(PlayerView tv, ServerLevel level, Location at) {
        BlockReader r = BlockReader.live(level);
        RevealMap map = tv.reveal;
        int px = at.getBlockX(), py = at.getBlockY(), pz = at.getBlockZ();
        int[] ys = {py - 16, py - 22, py - 12, py - 28, py};
        for (int dist = 16; dist <= 32; dist += 4) {
            for (int a = 0; a < 8; a++) {
                double ang = a * Math.PI / 4;
                int cx = px + (int) Math.round(Math.cos(ang) * dist), cz = pz + (int) Math.round(Math.sin(ang) * dist);
                for (int cy : ys) {
                    if (cy - 4 < level.getMinY() + 2 || cy + 4 > level.getMaxY()) continue;
                    if (hiddenSolidBox(tv, map, r, cx, cy, cz)) return new int[]{cx, cy, cz};
                }
            }
        }
        return null;
    }

    private static boolean hiddenSolidBox(PlayerView tv, RevealMap map, BlockReader r, int cx, int cy, int cz) {
        for (int x = cx - 4; x <= cx + 4; x++)
            for (int y = cy - 4; y <= cy + 4; y++)
                for (int z = cz - 4; z <= cz + 4; z++) {
                    BlockState s = r.get(x, y, z);
                    if (s == null || BlockRules.isPassable(s)) return false;
                    if (map.depth(x, y, z) >= 0) return false;
                    if (!Visibility.isHiddenCell(tv, r, x, y, z)) return false;
                }
        return true;
    }

    /** 7x7x7 oak cabin (logs on the edges, planks on the faces), 5 double chests stacked against the north wall. */
    private static Long2ObjectOpenHashMap<BlockState> baseBlocks(int cx, int cy, int cz) {
        Long2ObjectOpenHashMap<BlockState> m = new Long2ObjectOpenHashMap<>();
        BlockState planks = Blocks.OAK_PLANKS.defaultBlockState();
        BlockState air = Blocks.CAVE_AIR.defaultBlockState();
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    boolean ex = Math.abs(dx) == 3, ey = Math.abs(dy) == 3, ez = Math.abs(dz) == 3;
                    int edges = (ex ? 1 : 0) + (ey ? 1 : 0) + (ez ? 1 : 0);
                    BlockState st;
                    if (edges >= 2) {
                        Direction.Axis axis = !ex ? Direction.Axis.X : !ey ? Direction.Axis.Y : Direction.Axis.Z;
                        if (edges == 3) axis = Direction.Axis.Y;
                        st = Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, axis);
                    } else if (edges == 1) {
                        st = planks;
                    } else {
                        st = air;
                    }
                    m.put(BlockPos.asLong(cx + dx, cy + dy, cz + dz), st);
                }
            }
        }
        // 5 double chests stacked on each other (interior is 5 tall: dy -2..2), against the north wall, facing south
        for (int dy = -2; dy <= 2; dy++) {
            m.put(BlockPos.asLong(cx, cy + dy, cz - 2), Blocks.CHEST.defaultBlockState()
                    .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.LEFT));
            m.put(BlockPos.asLong(cx - 1, cy + dy, cz - 2), Blocks.CHEST.defaultBlockState()
                    .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.RIGHT));
        }
        // a lantern so it looks lived in
        m.put(BlockPos.asLong(cx + 1, cy - 2, cz - 2), Blocks.LANTERN.defaultBlockState());
        return m;
    }

    /** For PlugManX / shutdown safety: anything still open is closed and restored. */
    public static Collection<UUID> active() {
        return SESSIONS.keySet();
    }
}
