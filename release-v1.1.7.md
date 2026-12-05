# Guardian Raycastor 1.1.7 — Ores Need Line of Sight

This is a small patch on top of 1.1.6, fixing one real leak.

- **Ores around a corner are no longer exposed to x-ray.** The flood-cast was answering *"can the player walk into that space?"* — but that is not the same question as *"can the player see that block?"*. If you were strip-mining and a cave ran past you two or three blocks away, the flood walked into that cave, so the ore on its wall was marked as seen and was sent to the client as a real block. An x-ray client could read it through the wall, even though from where you stood it was completely hidden.
  Ores and containers in the wall now need an actual **line of sight** from your eyes (or the vanilla F5 camera) before they are revealed. Reachable-but-unseen ore stays disguised as stone or deepslate. Walk into the cave and it appears normally. The saved world and the server-side block are never touched.
  This applies to connected caves anywhere, including the extended flood that follows big caves past the normal radius.
- **New option `lineOfSightOres`** (default on) in `config.json`, and a toggle in `/guardian gui` (Block Patches → Ores Need Line of Sight). Turning it off restores the 1.1.6 behaviour.

Everything else in 1.1.6 is unchanged: the 3-layer void shell inside bases and sealed structures, End unloading, every-ore coverage, biome/seed hardening and the spectator fix.

This is a **core-only release**; `Guardian-Core-API` stays at 1. If `apply-mode` is `live`, an idle server installs it automatically. Check the running core with `/guardian status`.

Built for Paper 1.21.11 and Java 21. Verified on Paper 1.21.11-132 with a real 1.21.11 client against a strip-mine with a diamond ore in a parallel cave 3 blocks away: disguised as stone from the tunnel (server block confirmed present), revealed normally from inside the cave.
