# Guardian Raycastor 1.1.6 — Base Shells and End Fixes

- **Your base is hidden properly now.** When you are inside an enclosed space whose wall is player-made (or when the room is small), the client gets **3 real wall layers and then void**. An x-ray or freecam client sees nothing behind the wall, and the server keeps the real blocks so farms and redstone keep running.
- **The same shell applies to big underground structures.** Trial chambers, strongholds, ancient cities, mineshafts and similar sealed builds get the 3-layer shell too; the void section is preceded by a real wall face so mining never shows a hole.
- **End fix.** In the End, anything that is not natural island material (planks, bricks, glass, chests, End city blocks) is only sent where the flood-cast reveals it. A base on a distant island, under the surface, or hanging in the void stays real on the server and is void for players who are far away. Natural end stone, obsidian and bedrock are still sent so the dimension still looks like the End. Because your build was previously below the island surface, this is the part that was leaking.
- **All ores.** The ores patch now hides **every** ore in the game (any `_ore` block, raw ore blocks and ancient debris) in every dimension, not only the listed vanilla ore tags.
- **Seed cracking.** Hidden chunks no longer receive biome updates, because biome layouts let tools recover the world seed. The fake hashed seed can also rotate on every join so two sessions can't be correlated.
- **Spectator fix.** A rank bypass no longer wins over the spectator rule: `/gamemode spectator` still gets the same view as everyone else when spectators are obfuscated.
- **Test harness.** The self-test no longer mixes the new void shell into the sky-skip comparison, and hidden cave air that is void on purpose is no longer reported as a leak.

All new behaviour is configurable in `config.json` and in `/guardian gui` (World Hiding → Void Behind Walls, End Unload Unseen; Block Patches → Hide Every Ore; Anti-ESP & Freecam → Rotate Seed Each Join).

This is a **core-only release**; `Guardian-Core-API` stays at 1. If `apply-mode` is `live`, an idle server installs it automatically. Check the running core with `/guardian status`.

Built for Paper 1.21.11 and Java 21. Verified on Paper 1.21.11-132 with a real 1.21.11 client against a buried overworld base, a sealed End base and a distant End island base.
