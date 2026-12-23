# Hosting a BrainOut server

This document describes the self-contained hosting setup added on top of the
abandoned release: one script (`bin/host.sh`) that runs a full server stack
players can actually play, and the small client-side changes that make the
lobby hub hand off into matches and free play.

Everything is config-driven and reversible: delete `bin/host.sh` and
`bin/host.conf` (and revert the client files listed at the bottom) to
go back to launching things by hand.

## What gets hosted

`bin/host.sh` starts three servers from the `bin/server-match/` distribution,
each on its own port block (defaults shown):

| Server   | What it is                                                        | Ports bound (tcp,udp,http) |
|----------|-------------------------------------------------------------------|----------------------------|
| lobby    | The main-menu hub world players land in (`server-lobby.json`)      | 37555, 37556, 37557  |
| match    | Rotates **every** map/mode in `maps-set.json` (normal, deathmatch, domination, assault, foxhunt, gungame, ...) — one process, endless rotation | 37558, 37559, 37560 |
| freeplay | Persistent free play world (`--mode free`, `freeplay-maps.shuffle`) — waves regenerate forever, the round never ends | 37561, 37562, 37563 |

These are the **internal** bind ports (from `host.conf`). The Caddy
`layer4` config (an example is at the bottom of this document) proxies the
public port block 36555-36563 (TCP, plus UDP 36556/36559/36562) onto them, so
players never need to know the internal block.

"Every game mode" is one rotating process, not one process per mode: the
engine's `MapSetSource` pulls the next map+mode from the set file after each
match (`restartIn: 20` in `server-settings.json`). The lobby is a separate
persistent hub process, and free play is a third process because it is a
different mode with its own settings file (`server-free.json`) and map
shuffle list.

All three run with `--offline` by default: standalone KryoNet TCP/UDP +
HTTP content servers, no anthill platform registration required.

## Quick start

```sh
cd brainout/bin
./host.sh
```

Logs go to `bin/host-lobby.log`, `bin/host-match.log`,
`bin/host-freeplay.log`. Ctrl-C stops the whole stack.

On Windows, run `host.bat` from the same folder — it is the twin of
`host.sh` (same `host.conf` keys, same log files). It finds a Java runtime
the same way: the bundled `runtime\bin\java.exe` when shipped as a dist,
otherwise `java` on PATH. Each server opens its own minimized window; closing
a window stops that server.

`server-match/` is generated, not tracked: both launchers assemble it from
`bin/server/` plus the server jar on first run, so a fresh checkout only needs
`./gradlew :server:dist` before `host.sh` / `host.bat` will start.

## Configuration (`bin/host.conf`)

| Key                   | Default                  | Meaning                                   |
|-----------------------|--------------------------|-------------------------------------------|
| `server_domain`       | `xixx.dev`               | Backend domain (passed as `-Dbrainout.server.domain`); only used by the online platform code |
| `lobby_ports`         | `37555;37556;37557`      | Lobby port block (tcp;udp;http), internal  |
| `match_ports`         | `37558;37559;37560`      | Match server port block, internal          |
| `freeplay_ports`      | `37561;37562;37563`      | Free play server port block, internal      |
| `freeplay_max_players`| `4`                      | Player cap for the free play server (same as the shipped free play launcher) |
| `offline`             | `true`                   | Run the servers with `--offline`           |

**Keep the port relationships**: the client handoff (below) derives the match
server at lobby+3 and free play at lobby+6. `host.sh` warns if you break
that; if you do break it on purpose, override the client-side properties
described next.

## How players connect

Remote players point the client at the **public lobby** port block only
(what Caddy layer4 proxies):

```sh
# launched with: game.xixx.dev;36555;36556;36557
```

(or launch with `--connect brainout://$(printf '%s' 'game.xixx.dev;36555;36556;36557' | base64)`).

From the lobby hub, the offline build has no matchmaking, so the play
buttons hand off directly to the hosted servers:

- **Quick Play / Find Game** → match server (lobby ports + 3)
- **Free Play (Solo or Co-op)** → free play server (lobby ports + 6)

The handoff lives in `client/.../menu/impl/OfflineHandoff.java`. The derived
address can be overridden per server with client JVM system properties:

```sh
-Dbrainout.lobby.matchServer="game.xixx.dev;36558;36559;36560"
-Dbrainout.lobby.freeplayServer="game.xixx.dev;36561;36562;36563"
```

Both handoffs first disconnect from the lobby (same flow the online
matchmaking uses), then connect. If the target server is unreachable, the
player gets the standard offline notice. Online builds are unaffected — the
handoff only runs when matchmaking is unavailable.

Free play "Co-op" offline simply means everyone connects to the same hosted
free play world; there is no party service offline.

### No public server? The launcher falls back to local

`bin/play.sh` always gets the game started, even with no public server:

- **No server configured** (empty `lobby_server` in `play.conf`) → plays
  against the local server.
- **Configured server unreachable** → the launcher probes it (a probe that
  sees through Caddy: a front proxy with a dead game backend accepts TCP and
  then closes, which counts as unreachable), switches to `fallback_server`
  (`127.0.0.1;37555;37556;37557` by default) and, when `host.sh` sits next
  to it, starts the **full hosted stack** in the background so every mode —
  including free play — works offline. If `host.sh` is absent it starts the
  plain lobby server from `bin/server` as before.

Servers the launcher started are stopped when the client exits; a stack that
was already running (e.g. `host.sh` in its own terminal, fronted by Caddy)
is reused and left alone. Disable with `auto_fallback="false"` in `play.conf`;
keep `fallback_server` in sync with `lobby_ports` in `host.conf`.

## Switching servers in-game

The lobby hub has a **SERVER** button (right-hand panel, below the profile
row). It opens a menu centred on a text box pre-filled with the current
connect block:

- Type any full `host;tcp;udp;http` block — e.g. `192.168.1.191;36555;36556;36557`
  (the Caddy public block via the LAN IP) — and hit **Enter** / **APPLY**.
- Type a bare domain listed in `bin/servers.json` to use its stored block.
- The preset buttons below the box only *fill* it; nothing is applied until
  Enter or APPLY.

Applying rewrites `server_domain` and `lobby_server` in `bin/play.conf`
(comments preserved), then relaunches the client through `play.sh` so both
the connect target and the backend domain take effect. The switcher needs
`bin/play.sh` next to the client — without it the menu reports an error and
leaves everything untouched.

`bin/servers.json` is a JSON array of `{name, server_domain, lobby_server}`
entries; it is the tuning surface for the preset buttons and for bare-domain
lookups. If it is missing or malformed, two built-in presets are used
(local host / public block).

Caveat: the public preset only works once the router forwards the public port
block and `game.xixx.dev` resolves to the hosting machine. Until then, from
this machine the working entries are the internal block
(`127.0.0.1;37555;37556;37557`) and the LAN public block
(`192.168.1.191;36555;36556;36557`).

## Market (offline)

The online market lives on the anthill platform, which doesn't exist offline,
so the hosted stack replaces it with a file-backed service — no extra ports
or processes:

- **Server**: `server/.../server/LocalMarketService.java` (new). When a
  server config has the top-level `"localMarket": true` key (set in all the
  stack configs), `BrainOutServer.registerLocalMarketService()` swaps the
  platform market for it. Everything belongs to the single offline account
  (`offline`), which matches the shared `default-profile.json`.
- **Store**: `local-market.json` in the servers' working directory
  (`bin/server-match/`), shared by all three JVMs of the stack under a file
  lock. On first access it seeds the offline account with the ten free-play
  apartments (A1–A10, building B1 — door codes 001–010) and a 10,000 ru
  starting balance, like sandbox grants everything else for free. Delete the
  file to reset the market; it re-seeds on next access.
- **Client**: `client/.../client/LocalMarketServiceClient.java` (new),
  registered by `BrainOutClient.registerOfflineServices()` when the client
  runs with `--offline` (which `play.sh` always does). It routes the market
  menus' reads through the game server (the `get_market_items`,
  `get_market_settings` and `list_market_orders` request handlers added to
  `PlayerHandlers.java`), so the stock market menus work unchanged. The RU
  balance read (`getMarketItem`) reuses the bulk items request and filters
  locally — the platform has no offline single-item endpoint.

Reverting the market: set `"localMarket": false` in the server configs (the
market handlers then fail exactly like stock), and/or delete the two new
files plus their registration points listed above. The rest of the hosted
stack is unaffected.

## Network requirements

The game speaks raw KryoNet TCP + UDP (movement sync is UDP-only) plus plain
HTTP for content downloads — no TLS in between, so a normal HTTP reverse
proxy can't carry it. The Caddy image is therefore built with the
`caddy-l4` plugin (`xcaddy build --with github.com/mholt/caddy-l4`), which
proxies raw TCP/UDP.

The chosen wiring on this machine:

- game servers bind the **internal** block 37555-37563 (`host.conf`),
- Caddy layer4 listens on the **public** block and proxies 1:1 (+1000):
  - TCP 36555-36563 → 37555-37563
  - UDP 36556, 36559, 36562 → 37556, 37559, 37562

The HTTP ports (36557/36560/36563 public) serve the map/content files the
client downloads when joining — do not block them.

### Router / firewall

The machine sits behind NAT, so the router must forward the public block to
it (this is required no matter who terminates the sockets):

- TCP 36555-36563
- UDP 36556, 36559, 36562 (forward the whole UDP range if in doubt)

With wildcard DNS (`*.xixx.dev` → the host) players then connect to
`game.xixx.dev;36555;36556;36557` and Caddy hands them to the game servers.

Caddy's remaining niche is `env.<server_domain>` — the HTTPS backend the
*online* build talks to. That is only needed if you set `client_offline=false`
and host a full anthill backend; the offline stack above does not use it.

## Autostart (run the stack at boot)

`bin/install-service.sh` installs a **systemd user** service that runs
`host.sh`, so the stack comes up on its own — no root, no separate system
user, and the logs land in `bin/` where `host.sh` expects them:

```sh
cd brainout/bin
./install-service.sh install     # install + enable + start now
./install-service.sh status      # is it running? tail the log
./install-service.sh uninstall   # stop + disable + remove
```

It enables *linger* for your user so the stack survives logout and starts at
boot without a desktop session. Everything is reversible — `uninstall`
removes the unit it added. (A system-wide root service works too if you
prefer; the user service is just the least-friction default.)

On Windows, `install-service.bat` registers a Task Scheduler task that runs
`host.bat` at logon:

```bat
install-service.bat install
install-service.bat uninstall
```

## Example Caddyfile (layer4)

Caddy's `layer4` plugin proxies raw TCP/UDP, which the game needs (movement
sync is UDP-only and there is no TLS in between). A minimal wiring that maps
the public block onto the internal one:

```caddyfile
{
    # ... your ACME / DNS settings ...
}

# game.xixx.dev — the lobby block players connect to.
:36555 {
    layer4 {
        proxies {tcp,udp} 37555,37556,37557
    }
}
# match server
:36558 { layer4 { proxies tcp,udp 37558,37559,37560 } }
# free play server
:36561 { layer4 { proxies tcp,udp 37561,37562,37563 } }
```

(Exact syntax varies by `caddy-l4` version; the shape is a `layer4` site per
public port block, each `proxies`-ing to the matching internal block. The
HTTP ports 36557/36560/36563 serve the map/content downloads — don't block
them.) Caddy's remaining niche is `env.<server_domain>` — the HTTPS backend
the *online* build talks to — which you only need if you set
`client_offline=false` and host a full anthill backend.

## Client-side changes this relies on

- `client/.../menu/impl/OfflineHandoff.java` (new) — derives the match /
  free play address from the lobby connection and performs the handoff.
- `client/.../menu/impl/LobbyMenu.java` — offline Quick Play / Find Game now
  hand off to the match server (previously: "run Server Game Phase.bat" alert);
  also hosts the SERVER button that opens the switcher menu.
- `client/.../menu/impl/FreePlayQuestsMenu.java` — offline Solo / Co-op now
  hand off to the free play server (previously: "run Server Free Play.bat" alert).
- `client/.../menu/impl/ServerSwitchMenu.java` +
  `client/.../utils/ServerSwitcher.java` (new) — the in-game server switcher
  described above.
- `client/.../client/LocalMarketServiceClient.java` (new) +
  `client/.../BrainOutClient.java` — the offline market proxy and its
  registration (see "Market (offline)" above; the server half of the market
  lives in the files listed there).

Reverting these restores the stock behaviour; the hosted servers run
identically with or without them (players would just connect to the match
or free play port block manually, and switch servers by editing `play.conf`
or passing `--connect` by hand).