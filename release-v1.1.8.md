# Guardian Raycastor 1.1.8 — Updates Work Again, Pistons Tamed

Two unrelated bugs, one release: the in-game updater has been dead since 1.1.5, and a redstone-driven piston door could cost more server time than it should.

## The updater was stuck — this one matters

Nobody actually received 1.1.6 or 1.1.7. The update check has been failing on every single poll since 1.1.5:

- GitHub now answers `/repos/.../releases/latest` with a **301 redirect** (the repository was renamed; the old name still redirects). The updater refused to follow redirects and accepted only a bare `200`, so every check was thrown away as a failure — quietly, because the same error message is only logged once.
- Asset downloads hit the same host gap, so even a successful check would have failed at the download step.
- Separately, an expired or mistyped `GUARDIAN_GITHUB_TOKEN` produced a `401` and the updater retried with the same bad token forever, instead of falling back to anonymous requests.

What changed:

- the release API and the asset download now follow redirects (up to 6 / 4 hops, HTTPS only, and for the API only `api.github.com`, so a bad `Location` header cannot send the server somewhere else);
- a `401` drops the token, warns once (`GitHub rejected GUARDIAN_GITHUB_TOKEN; continuing without it`) and retries anonymously — the same thing for a `304`, which is still a successful "nothing new";
- ETag handling and digest verification are unchanged.

**One catch:** the broken code is inside the running JAR, so an existing install cannot download its own fix. **Install 1.1.8 by hand once** (drop it in `plugins/`, restart) and automatic updates work from then on. Servers that are still on 1.1.5 or older should do the same.

## Pistons no longer cost two full flood-casts per tick

`pistonInstantUpdate` exists because the exact moment a door starts closing must be hidden on the same tick — the moving piston counts as solid, so anything behind it disappears immediately instead of one async pass later. The old code got that right but paid for it twice: every piston event scheduled a main-thread full-radius recompute for the animation *start* **and** a second one three ticks later for the *end*, each followed by the async pass. A door on a fast clock multiplied that: two floods of roughly 2.1 million cells per tick, per nearby player.

Now:

- one exact main-thread re-check at the animation start, and the normal async pass catches the finished animation — no second blocking flood;
- the exact re-check is rate limited per player to one every `pistonSyncMinTicks` (**6**) ticks, so a redstone clock cannot turn into a per-tick cost; events that hit the limit still mark the player dirty, so the async pass picks them up within `recomputeMinTicks` — no stale reveal;
- it only applies within `pistonInstantRadius` (**40** blocks) of the player; distant clocks stay on the cheap async path;
- the scheduled re-check respects the existing `pistonSyncPerTick` budget: if the budget is spent this tick, the re-check stays pending instead of being lost.

Behaviour is unchanged where it matters: a closing door hides its base on the tick it starts moving, an opening door reveals it, and anti-ESP re-checks for players standing behind the door still fire immediately.

Both new settings live in `config.json` and are clamped (radius 8–192, minimum 1–100 ticks).

## Flood-cast micro-optimisations

- The underground "this column is deeper than the shell" test now caches the surface height **per column** instead of per cell. It is asked for every neighbour of every visited cell (~6×2.1M times per flood); the heightmap lookup now happens once per column.
- That test also runs before block classification, so cells that are skipped anyway no longer pay for a block read.
- The BFS no longer decodes its queue index with `%` and `/`; multiply/subtract instead.

## Measured

Paper 1.21.11-132, 8 viewer bots at spawn, 51 pistons toggled every 3 ticks by a datapack, `pistonSyncPerTick` raised to 64 so the budget was never the limiter:

| core | average MSPT | worst tick |
| --- | --- | --- |
| 1.1.7 | 12.4 – 13.5 ms | 35 – 45 ms |
| 1.1.8 | 10.8 – 12.0 ms | 22 – 39 ms |

Modest with 8 viewers (the idle flood dominates), but consistent, and the worst-case ticks are roughly halved. `/guardian selftest` passes on 1.1.8: sealed walls, F5 cameras, doorways and cover behave; all four area cases (overworld/cave/deep/nether) report zero out-of-sight leaks; the anti-ESP surface↔cave hidden test and the raycast benchmark report zero mismatches.

This is a **core-only release** (`Guardian-Core-API` stays at 1) — but because the updater itself changed, the first install must be manual as described above. Check the running core with `/guardian status`.

Built for Paper 1.21.11 and Java 21. Verified on Paper 1.21.11-132.
