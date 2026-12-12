package dev.guardian.raycastor.paper;

import dev.guardian.raycastor.paper.engine.BlockRules;
import dev.guardian.raycastor.paper.engine.EntityCuller;
import dev.guardian.raycastor.paper.engine.GuardianManager;
import dev.guardian.raycastor.paper.engine.LoadGovernor;
import dev.guardian.raycastor.paper.engine.Parallel;
import dev.guardian.raycastor.paper.engine.PlayerView;
import dev.guardian.raycastor.paper.gui.GuardianGui;
import dev.guardian.raycastor.paper.net.PacketInterceptor;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.scheduler.BukkitTask;

import java.util.List;

public final class GuardianCore implements GuardianModule {
    private GuardianPlugin plugin;
    private BukkitTask tickTask;
    private GuardianListener listener;
    private GuardianGui gui;
    private boolean initialized;

    @Override
    public void start(GuardianPlugin plugin, String version, boolean trial) {
        if (!initialized) {
            boolean loaded = GuardianConfig.loadForModule(plugin.getDataFolder().toPath(), version, trial);
            if (trial && !loaded) throw new IllegalStateException("Cannot activate Guardian with an invalid config.json");
            initialized = true;
        }
        this.plugin = plugin;
        BlockRules.rebuild();
        GuardianManager.start();
        Parallel.start();

        listener = new GuardianListener();
        gui = new GuardianGui();
        plugin.getServer().getPluginManager().registerEvents(listener, plugin);
        plugin.getServer().getPluginManager().registerEvents(gui, plugin);
        tickTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            GuardianManager.tick();
            EntityCuller.tick();
            if (GuardianManager.currentTick() % 20 == 0) dev.guardian.raycastor.paper.staff.FreecamDetector.decay();
        }, 1L, 1L);

        Pregenerator.enable(plugin.getDataFolder().toPath());
        dev.guardian.raycastor.paper.staff.Spectate.enable();

        // hot (re)load: players already online get their handler and a fresh, obfuscated copy of their chunks
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerView v = GuardianManager.ensure(p);
            for (long key : p.getSentChunkKeys()) v.sentChunks.add(key);
            PacketInterceptor.inject(p);
        }
        if (!Bukkit.getOnlinePlayers().isEmpty()) GuardianManager.resendEveryone();
        plugin.setChannelInitializer(PacketInterceptor::initialize);
        GuardianPlugin.LOGGER.info("Guardian Raycastor core {} active (flood radius {}, shell {} layers)",
                version, GuardianConfig.get().floodRadius, GuardianConfig.get().shellDepth);
    }

    @Override
    public void stop() {
        if (plugin == null) return;
        plugin.setChannelInitializer(null);
        if (listener != null) HandlerList.unregisterAll(listener);
        if (gui != null) HandlerList.unregisterAll(gui);
        if (tickTask != null) tickTask.cancel();
        dev.guardian.raycastor.paper.staff.Spectate.disable();
        Pregenerator.disable();
        EntityCuller.showAll();
        for (Player p : Bukkit.getOnlinePlayers()) PacketInterceptor.uninject(p);
        // give everyone the real world back (the handler is gone, so these go out unmodified)
        for (Player p : Bukkit.getOnlinePlayers()) {
            for (long key : p.getSentChunkKeys()) {
                p.getWorld().refreshChunk((int) (key & 0xFFFFFFFFL), (int) (key >>> 32));
            }
        }
        GuardianManager.stop();
        Parallel.stop();
        plugin.cancelCoreTasks();
        plugin = null;
    }

    @Override
    public boolean readyToStop(boolean idleServer) {
        return Pregenerator.readyToStop(idleServer) && !dev.guardian.raycastor.paper.engine.SelfTest.isRunning()
                && GuardianManager.isIdle() && Parallel.isIdle();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        if (!sub.equals("bypass") && !sender.hasPermission("guardian.admin")) {
            sender.sendMessage(Component.text("[Guardian] no permission", NamedTextColor.RED));
            return true;
        }
        switch (sub) {
            case "reload" -> {
                if (!GuardianConfig.load()) {
                    sender.sendMessage(Component.text("[Guardian] config.json is not valid JSON - nothing changed, see console", NamedTextColor.RED));
                    return true;
                }
                plugin.reloadUpdater();
                dev.guardian.raycastor.paper.staff.Perms.invalidate();
                GuardianManager.resendEveryone();
                if (!GuardianConfig.get().entityCulling) EntityCuller.showAll();
                sender.sendMessage(Component.text("[Guardian] config reloaded, re-sending chunks", NamedTextColor.AQUA));
            }
            case "bypass" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Players only.");
                } else if (!dev.guardian.raycastor.paper.staff.Perms.canBypass(p)) {
                    sender.sendMessage(Component.text("[Guardian] your rank can't bypass (owner/developer, or op with op bypass on)", NamedTextColor.RED));
                } else {
                    boolean on = dev.guardian.raycastor.paper.staff.Perms.toggleOwn(p);
                    GuardianManager.resync(p);
                    sender.sendMessage(Component.text(on ? "[Guardian] bypass ON: you see the world without protection"
                            : "[Guardian] bypass OFF: anti-xray applies to you", on ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
                }
            }
            case "pregen" -> {
                if (args.length >= 2 && args[1].equalsIgnoreCase("stop")) {
                    Pregenerator.stop(sender);
                } else if (args.length >= 2 && args[1].equalsIgnoreCase("status")) {
                    sender.sendMessage(Component.text("[Guardian] " + Pregenerator.status(), NamedTextColor.AQUA));
                } else {
                    int radius;
                    try {
                        radius = args.length >= 2 ? Integer.parseInt(args[1]) : 2000;
                    } catch (NumberFormatException ex) {
                        sender.sendMessage("Usage: /guardian pregen <radius in blocks> [world] | stop | status");
                        return true;
                    }
                    org.bukkit.World w = args.length >= 3 ? Bukkit.getWorld(args[2])
                            : sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().get(0);
                    if (w == null) {
                        sender.sendMessage("Unknown world.");
                        return true;
                    }
                    org.bukkit.Location c = sender instanceof Player p && p.getWorld() == w ? p.getLocation() : w.getSpawnLocation();
                    Pregenerator.start(sender, w, c.getBlockX(), c.getBlockZ(), Math.max(16, radius));
                }
            }
            case "backup" -> {
                try {
                    sender.sendMessage(Component.text("[Guardian] config backed up to backups/" + GuardianConfig.backupNow().getFileName(), NamedTextColor.AQUA));
                } catch (java.io.IOException ex) {
                    sender.sendMessage(Component.text("[Guardian] backup failed: " + ex.getMessage(), NamedTextColor.RED));
                }
            }
            case "resync" -> {
                Player target = args.length > 1 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
                if (target == null) {
                    sender.sendMessage("Usage: /guardian resync <player>");
                } else {
                    GuardianManager.resync(target);
                    sender.sendMessage(Component.text("[Guardian] rebuilding " + target.getName() + "'s view", NamedTextColor.AQUA));
                }
            }
            case "spectate" -> dev.guardian.raycastor.paper.staff.Spectate.command(sender, args);
            case "unspectate" -> {
                if (sender instanceof Player p) dev.guardian.raycastor.paper.staff.Spectate.stop(p, true);
                else sender.sendMessage("Players only.");
            }
            case "debug" -> {
                if (args.length >= 3 && args[1].equalsIgnoreCase("stats")) {
                    Player t = Bukkit.getPlayerExact(args[2]);
                    var v = t == null ? null : GuardianManager.get(t);
                    if (v == null) { sender.sendMessage("no such player"); return true; }
                    sender.sendMessage(String.format("stats %s: mode=%s deep=%s above=%s base=%s diffs=%d reveals=%d nearRehides=%d aboveFlips=%d resendAll=%d queue=%d",
                            t.getName(), v.mode, v.deep, v.aboveGround, v.reveal != null && v.reveal.base, v.statDiffs, v.statRevealCells, v.statNearRehideCells,
                            v.statAboveFlips, v.statResendAll, v.updateQueue.size()));
                    if (args.length >= 4 && args[3].equalsIgnoreCase("reset")) {
                        v.statDiffs = v.statRevealCells = v.statNearRehideCells = v.statAboveFlips = v.statResendAll = 0;
                    }
                } else if (args.length >= 2 && args[1].equalsIgnoreCase("findshaft")) {
                    org.bukkit.World w = Bukkit.getWorlds().get(0);
                    var level = GuardianManager.level(w);
                    var r = dev.guardian.raycastor.paper.engine.BlockReader.live(level);
                    int bx = args.length >= 4 ? Integer.parseInt(args[2]) : w.getSpawnLocation().getBlockX();
                    int bz = args.length >= 4 ? Integer.parseInt(args[3]) : w.getSpawnLocation().getBlockZ();
                    int best = 0, bestX = 0, bestZ = 0, bestTop = 0;
                    for (int x = bx - 64; x <= bx + 64; x++) {
                        for (int z = bz - 64; z <= bz + 64; z++) {
                            int top = r.columnTop(x, z);
                            if (top == dev.guardian.raycastor.paper.engine.BlockReader.UNKNOWN) continue;
                            // longest run of passable cells going down from the surface (ravine / cave mouth)
                            int y = top, run = 0;
                            while (y > level.getMinY() + 2) {
                                var st = r.get(x, y - 1, z);
                                if (st == null || !dev.guardian.raycastor.paper.engine.BlockRules.isPassable(st) || !st.getFluidState().isEmpty()) break;
                                y--;
                                run++;
                            }
                            if (run > best) { best = run; bestX = x; bestZ = z; bestTop = top; }
                        }
                    }
                    sender.sendMessage("shaft " + bestX + " " + bestTop + " " + bestZ + " depth " + best);
                }
            }
            case "selftest" -> {
                sender.sendMessage(Component.text("[Guardian] self-test started (virtual players, renders to plugins/GuardianRaycastor/selftest)", NamedTextColor.AQUA));
                dev.guardian.raycastor.paper.engine.SelfTest.run(sender, sender instanceof Player p ? p : null);
            }
            case "gui" -> {
                if (sender instanceof Player p) GuardianGui.open(p);
                else sender.sendMessage("Players only.");
            }
            default -> {
                sender.sendMessage(Component.text(String.format("[Guardian] core=%s enabled=%s floodcasts=%d instant=%d last=%.2fms mspt=%.1f (%s) threads=%d+%d",
                        plugin.coreVersion(), GuardianConfig.get().enabled, GuardianManager.computeCount, GuardianManager.instantPatches,
                        GuardianManager.lastComputeNanos / 1_000_000.0, LoadGovernor.mspt(), LoadGovernor.describe(),
                        GuardianConfig.get().floodWorkers(), Parallel.threads()), NamedTextColor.AQUA));
                if (sender instanceof Player p) {
                    PlayerView v = GuardianManager.get(p);
                    if (v != null) {
                        sender.sendMessage(Component.text("[Guardian] you: mode=" + v.mode + " deep=" + v.deep
                                + " revealSections=" + (v.reveal == null ? 0 : v.reveal.sectionCount())
                                + " sentChunks=" + v.sentChunks.size(), NamedTextColor.GRAY));
                    }
                }
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return List.of("status", "reload", "gui", "resync", "backup", "bypass", "pregen", "selftest", "spectate", "unspectate");
        if (args.length == 2 && args[0].equalsIgnoreCase("pregen")) return List.of("500", "1000", "2000", "5000", "stop", "status");
        if (args.length == 2 && args[0].equalsIgnoreCase("spectate")) {
            List<String> out = new java.util.ArrayList<>(List.of("menu", "view", "fakebase", "alerts", "tp", "camera"));
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            return out;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("resync")) return Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
        return List.of();
    }
}
