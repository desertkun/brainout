# Building from source

How to build the game, the servers and the self-hosted distribution from a
fresh checkout. Everything here is additive — building produces jars in
`bin/`, nothing in the tracked tree is mutated.

## Prerequisites

- **A JDK, not a JRE.** The Gradle build runs on JDK 21 (the wrapper below
  pins Gradle 8.3). The game modules themselves compile to Java 8 bytecode,
  so any JDK ≥ 8 works for `sourceCompatibility`, but the build toolchain
  wants a modern one. `./gradlew` downloads its own Gradle, so you do not
  need Gradle installed.
- `git` (to fetch), and on Linux `jlink` for the bundled runtime — which
  comes with the JDK.

That is the whole list. No Steam SDK, no Android SDK, no native toolchain —
the Steamworks libraries are vendored under `libs/`.

## The modules

`settings.gradle` includes six modules:

| Module     | What it builds                                                        |
|------------|-----------------------------------------------------------------------|
| `core`     | Shared engine + gameplay code (no UI). Everything depends on it.        |
| `client`   | The game client's UI/menus, used by both `desktop` and `steam`.         |
| `onlinelib-steam` | The anthill-platform online library, Steam integration.         |
| `desktop`  | The standalone desktop client — `brainout-desktop.jar`.                 |
| `steam`    | The Steam client — `brainout-steam.jar` (reads `steam_appid.txt`).      |
| `server`   | The game server — `brainout-server.jar`.                                |

The two jars that matter for the self-hosted setup are `brainout-desktop.jar`
(the launcher/`play.sh` target) and `brainout-server.jar` (the hosted stack).

## Building

Always use the wrapper — `./gradlew`, never a system `gradle`:

```sh
./gradlew :server:dist      # bin/server/brainout-server.jar
./gradlew :desktop:dist     # bin/client/brainout-desktop.jar
./gradlew :steam:dist       # bin/client/brainout-steam.jar   (optional, for Steam)
```

Each `dist` task packages a runnable fat jar (its module's classes plus the
runtime classpath) and is followed by an `obfuscate` step (ProGuard) where the
module defines one. The jars land in `bin/server/` and `bin/client/`.

> **Kill any running clients before rebuilding.** A live `brainout-steam` /
> `brainout-desktop` process holds the jar open, and on some systems Gradle
> then fails to overwrite it. Also: `pkill -f brainout-steam` will match (and
> kill) the shell that *runs* the pkill if its command line contains the
> pattern — kill by pid (`pkill -f` → `kill <pid>`) if in doubt.

## The self-hosted distribution

`bin/make-dist.sh` assembles a self-contained Linux x64 bundle under
`dist/` — it bundles a jlink JRE (`java.se` + `jdk.unsupported`, the latter
for the kryo/kryonet `sun.misc.Unsafe` usage), so recipients need no Java:

```sh
./bin/make-dist.sh          # -> dist/brainout-linux-x64/ + a .tar.gz
```

It expects `bin/client/brainout-desktop.jar` and the server jar to already be
built (it refuses with a "build it first" message otherwise). `server-match/`
is **generated**, not tracked: `make-dist.sh` (and `host.sh`) assemble it from
`bin/server/` + the server jar on first run, so a fresh checkout only needs
the jar built before packaging. The bundle also carries `host.bat` so the same
tree works on Windows.

The distribution is reversible: delete `dist/` and the repo is unchanged.

## Steam app setup (optional)

To launch through Steam rather than the standalone jar:

1. In Steam → Library, right-click a game → *Properties* → *Launch Options*,
   or add the build as a **non-Steam game** pointing at the installed jar.
2. Drop a `steam_appid.txt` next to `brainout-steam.jar` containing the app id
   (`578310` for the stock BrainOut). With that file present the client treats
   itself as a Steam install and the in-game server switch relaunches through
   `steam://run/<appid>`.
3. Put a `play.sh` / `play.conf` / `servers.json` next to the jar (the Steam
   install layout) — `SteamLauncher` reads `play.conf` and appends
   `--connect brainout://<base64(lobby_server)>` unless `steam-args.txt`
   already supplies a `--connect`.

The launch command Steam runs is fixed for the app id, so it can't inject
`--connect` itself; that is what `SteamLauncher` + `play.conf` are for.

## Gotchas

- **Gradle 8.3 + JDK 21** is the tested combination. Older JDKs may fail the
  build toolchain; the *output* is Java 8 bytecode either way.
- The `obfuscate` steps are ProGuard and can be slow on a cold cache; they are
  chained onto `dist` automatically where defined.
- `bin/server-match/`, `bin/client/`, `bin/obfuscated/` and the runtime logs
  (`*.log`, `*.log.crash`, `*.log.old`, `.play-server-owner`) are all
  gitignored — they are build/runtime output, not source.
- The hosted stack's port wiring and the offline-fallback launcher are
  described in [HOSTING.md](HOSTING.md).
