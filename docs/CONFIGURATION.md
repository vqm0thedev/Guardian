# Guardian Raycastor Configuration and Build Guide

## Automatic updates

Live updates are enabled by default after installing the updater-enabled JAR. To change the settings, edit `plugins/GuardianRaycastor/updater.yml` and run `/guardian reload`:

```yaml
enabled: true
repository: 'BlacknetSystem/Guardian'
apply-mode: live
restart-when-empty: false
```

Guardian checks GitHub's latest published stable release on startup and then every 30 seconds. It skips intermediate versions: an installation on `1.1.2` can update directly to `1.1.4` if that is the latest release. It uses conditional requests and backs off when GitHub rate-limits it. Before staging an update, it verifies the asset's SHA-256, size, plugin identity, version, and live-core compatibility. An existing `enabled: false` setting remains off. Only use a repository you trust to run code on your server.

In `live` mode the bootstrap and updater stay enabled. Guardian checks in the background during startup and applies any verified core when Paper finishes loading, before it accepts players. If the first check is still running at that point, Guardian gives it up to three more seconds, then lets Paper start normally. Updates verified later still wait for players and active connections to clear and for Guardian's own work to drain.

Guardian stops the old core, starts the verified core, and atomically saves it as `plugins/GuardianRaycastor/core/active.jar`. If the replacement fails, Guardian restores the old core. `/guardian status` shows the running core version; Paper's plugin list shows the bootstrap version. No other plugin is reloaded, and the running plugin JAR is not overwritten. To go back to the bundled core, stop Paper, disable updates, and remove `core/active.jar` before starting Paper again.

Install the first live-capable bootstrap with a normal server restart. Startup activation requires the full `1.1.4` JAR or later; live updates replace only the core, not the bootstrap. Releases that change the bootstrap, plugin descriptor, or live-core API require replacing the plugin JAR. Set `apply-mode: restart` to stage the full release in Paper's `settings.update-folder` (normally `plugins/update`). Leave `restart-when-empty: false` for a manual restart, or opt into automatic restarts after configuring and testing `settings.restart-script` in `spigot.yml`. Don't stage a second Guardian JAR or use PlugManX or `/reload` to apply updates.

Public releases do not require credentials. For a private repository (or additional API quota), set `GUARDIAN_GITHUB_TOKEN` in the server process environment using a fine-grained token restricted to this repository with **Contents: Read-only**. Do not put the token in YAML, a release, or a commit.

## Base shells and the End

Inside a sealed space whose wall is player-made (or a small hand-dug room), Guardian sends 3 real wall layers and then void: x-ray and freecam clients get nothing behind the walls, while the server keeps every real block so farms, redstone and mobs keep working. The same shell covers trial chambers, strongholds, ancient cities, mineshafts and similar sealed structures. Set `voidBehindShell: false` to go back to fake rock, and `baseShellDepth` to change the wall layers.

In the End, non-natural blocks (planks, bricks, glass, chests, End city blocks) are only sent where the flood-cast reveals them. A base on a distant island or under the island surface stays real on the server and is void for a player who is far away. Natural end stone, obsidian and bedrock are always sent so the dimension still looks like the End. `endUnloadUnseen: false` restores solid end stone instead of void, and `endProtection: false` disables End hiding entirely.

`hideAllOres: true` (default) hides every `_ore` block, every raw ore block and ancient debris in every dimension. `lineOfSightOres: true` (default) also requires an ore or container to be in real line of sight from the player's eyes (or the vanilla F5 camera) before it is revealed: an ore three blocks away in a cave the player can reach but has not opened stays disguised as stone, instead of being readable through the wall by an x-ray client. `rotateSeedHash: true` sends a different fake hashed seed on each login, and biome updates are withheld for chunks outside the flood radius.

## Open flat terrain

On an open, flat surface — oceans and their beaches, plains and meadow, desert — there is nothing below the horizon to protect, and the fake rock sent below the surface reads as a stone ceiling with repeating patterns. With `openTerrainBypass: true` (default) a player standing in the open in one of those biomes receives the **real** world instead: no surface hiding, no fake fill, no light masking, while caves, shafts, mines and roofed bases keep the normal protection (the bypass drops as soon as the player's own column is not open above them, or the biome changes). Sections below the surface still carry the surface biome palette, so cave and deep-dark biome grids stay hidden. Set `openTerrainBypass: false` to always apply the normal hiding.

## Tick performance

Changing visibility settings queues fresh visibility maps on the flood-cast workers. Full chunk refreshes are spread across ticks and players using `resendChunksPerTick` (per player) and `maxResendChunksPerTick` (server-wide). Smart Scheduling reduces the shared budget when MSPT rises. Existing chunks may take a little longer to finish refreshing after a settings change.

## Publishing an update

Use a GitHub Release, not just a commit or tag. From the repository root, build the Paper JAR with the same version as the release:

```sh
./gradlew build -PreleaseVersion=1.1.5
```

The artifact is `build/libs/GuardianRaycastor-Paper-1.1.5.jar`. Attach it to a published, stable `v1.1.5` release marked latest. GitHub supplies the asset digest automatically. Use a higher version for each update. Guardian ignores previews and downgrades and does not install assets with missing digests.

For a core-only release, leave `Guardian-Core-API` unchanged. If a release changes the bootstrap, the plugin descriptor (other than its version), or the `GuardianModule` contract, advance the API in `build.gradle.kts` and `GuardianModules.java` together so older bootstraps reject the live swap. Publish the outer Paper JAR, not the embedded core JAR.
