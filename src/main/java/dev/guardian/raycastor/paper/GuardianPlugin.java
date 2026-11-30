package dev.guardian.raycastor.paper;

import io.netty.channel.Channel;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import net.kyori.adventure.key.Key;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

public final class GuardianPlugin extends JavaPlugin implements Listener {
    private static final Key CHANNEL_KEY = Key.key("guardian", "raycastor");
    public static Logger LOGGER = LoggerFactory.getLogger("GuardianRaycastor");
    private static volatile GuardianPlugin instance;

    private final Set<Channel> connections = new HashSet<>();
    private Consumer<Channel> channelInitializer;
    private GuardianModules modules;
    private GuardianUpdater updater;

    public static GuardianPlugin instance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;
        LOGGER = getSLF4JLogger();
        modules = new GuardianModules(this);
        try {
            modules.start();
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError exception) {
            throw new IllegalStateException("Could not start Guardian core", exception);
        }
        ChannelInitializeListenerHolder.addListener(CHANNEL_KEY, this::onChannelInitialize);
        reloadUpdater();
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        if (event.getType() == ServerLoadEvent.LoadType.STARTUP && updater != null) updater.applyAtStartup();
    }

    @Override
    public void onDisable() {
        if (updater != null) updater.close();
        updater = null;
        ChannelInitializeListenerHolder.removeListener(CHANNEL_KEY);
        try {
            if (modules != null) modules.close();
        } finally {
            synchronized (connections) {
                channelInitializer = null;
                connections.clear();
            }
            instance = null;
        }
    }

    private void onChannelInitialize(Channel channel) {
        synchronized (connections) {
            if (channelInitializer != null) {
                trackChannel(channel);
                channelInitializer.accept(channel);
            }
        }
    }

    public void trackChannel(Channel channel) {
        synchronized (connections) {
            if (connections.add(channel)) {
                channel.closeFuture().addListener(future -> {
                    synchronized (connections) {
                        connections.remove(channel);
                    }
                });
            }
        }
    }

    public void setChannelInitializer(Consumer<Channel> initializer) {
        synchronized (connections) {
            channelInitializer = initializer;
        }
    }

    boolean tryApplyCore(Path prepared, String version) throws IOException, ReflectiveOperationException {
        synchronized (connections) {
            boolean idle = !getServer().isStopping() && getServer().getOnlinePlayers().isEmpty() && connections.isEmpty();
            if (!modules.module().readyToStop(idle) || !idle) return false;
            modules.install(prepared, version);
            return true;
        }
    }

    public String coreVersion() {
        return modules.version();
    }

    void resumeCoreWork() {
        var module = modules.module();
        if (module != null) module.readyToStop(false);
    }

    public void reloadUpdater() {
        if (updater != null) updater.close();
        updater = GuardianUpdater.start(this, getFile().toPath());
    }

    public void cancelCoreTasks() {
        for (var task : getServer().getScheduler().getPendingTasks()) {
            if (task.getOwner() == this && (updater == null || !updater.owns(task))) task.cancel();
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        GuardianModule module = modules.module();
        if (module != null) return module.onCommand(sender, command, label, args);
        sender.sendMessage("Guardian core is not active.");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        GuardianModule module = modules.module();
        return module == null ? List.of() : module.onTabComplete(sender, command, label, args);
    }
}
