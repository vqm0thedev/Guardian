# Guardian Raycastor

**Beta · Paper 1.21.11 · Java 21**

Guardian is a server-side Minecraft plugin that hides information the client doesn't need yet. It combines flood-cast terrain visibility with line-of-sight checks for entities and interactions. Players don't need to install a client mod.

[Download the latest release](https://github.com/BlacknetSystem/Guardian/releases/latest) · [Report an issue](https://github.com/BlacknetSystem/Guardian/issues/new) · [Configuration and build guide](docs/CONFIGURATION.md)

## What It Protects

| Protection | What Guardian does |
| --- | --- |
| **X-ray and base ESP** | Disguises hidden terrain and masks ores, containers, spawners, and other configured blocks. Inside an enclosed base the client gets 3 real wall layers and then void, so an x-ray client has nothing behind the wall while the server keeps the real blocks. Every ore in the game can be hidden, and an ore only appears once it is in real line of sight: ore in a cave you can reach but not see around a corner stays stone. It reveals real blocks as players get legitimate access, without changing the saved world. |
| **Player and mob ESP** | Withholds occluded entities when there is no clear sightline. It checks the player's eyes and possible vanilla F5 camera positions. A vanilla nametag disappears with its player entity; tags drawn separately by other plugins may behave differently. |
| **Freecam interactions** | Blocks interactions when confirmed solid cover separates the target from the real player. Repeated blocked actions can alert staff; moving the camera quickly by itself isn't an alert. |
| **Anti-kelp and growth ESP** | Filters distant, out-of-sight growth updates for kelp, crops, sugar cane, bamboo, vines, and more. Farms and block growth still run normally on the server. |
| **Other packet leaks** | Can mask light and cave biomes and filter sounds, block events, particles, and explosions that could reveal hidden activity. |
| **Seed privacy** | Can replace the hashed seed sent to clients, optionally rotating it on each join, and withholds biome updates for hidden chunks (biome layouts are a seed-cracking oracle). This removes several clues; it does not guarantee that the world seed can't be inferred. |

Guardian limits what clients receive. It doesn't detect or block the installation of client mods, and it doesn't promise to stop every cheat. Compatibility with translated protocols, Bedrock bridges, and plugins that rewrite packets or nametags should be tested on your server.

## Install

1. Stop Paper and download `GuardianRaycastor-Paper-<version>.jar` from the latest release.
2. Put it in `plugins/`. Keep only one Guardian JAR and preserve the existing `plugins/GuardianRaycastor/` folder when upgrading.
3. Start Paper normally. Run `/guardian status` to see the active core and `/guardian gui` to manage protections. Avoid PlugMan or `/reload` for installation.

## Automatic Updates

Guardian checks GitHub on startup and every 30 seconds by default. It targets the **latest published stable release**, not the next version in sequence. For example, if `1.1.4` is latest, `1.1.2` can upgrade straight to `1.1.4` without installing `1.1.3` first.

Guardian can download and verify updates while players are online. The `1.1.4` or newer bootstrap can apply a ready core before Paper opens to players; after startup, activation waits for a safe empty window. Nobody is kicked. `/guardian status` reports the active core; `/version GuardianRaycastor` reports the installed bootstrap JAR. See the [updater guide](docs/CONFIGURATION.md#automatic-updates) for installation and rollback details.

## Performance

Guardian rebuilds visibility maps on workers when you change protection settings. Full chunk refreshes are spread across players and ticks rather than sent all at once. Smart Scheduling lowers the refresh budget when the server is under load. After a settings change, nearby chunks refresh first and the rest may take a little longer.

## Report Issues

Guardian is still in beta. Test on a staging server or make a backup before enabling it on a live world. If you see ghost blocks, missing entities, false alerts, or a TPS drop, [open a GitHub issue](https://github.com/BlacknetSystem/Guardian/issues/new) and include:

- The output of `/guardian status`, the Paper build, and the Java version.
- Your Minecraft client version and relevant plugins, such as ViaVersion, Geyser, or a nametag plugin.
- Steps to reproduce, the settings involved, and a short log excerpt or video.
- For lag reports, a [spark profile](https://docs.papermc.io/paper/profiling/) recorded during the slowdown.

Remove secrets, IP addresses, and private coordinates before posting logs or configuration files.
