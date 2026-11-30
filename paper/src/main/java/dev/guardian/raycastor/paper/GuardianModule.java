package dev.guardian.raycastor.paper;

import org.bukkit.command.CommandExecutor;
import org.bukkit.command.TabCompleter;

public interface GuardianModule extends CommandExecutor, TabCompleter {
    void start(GuardianPlugin plugin, String version, boolean trial);

    boolean readyToStop(boolean idleServer);

    void stop();
}
