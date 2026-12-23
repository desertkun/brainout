#!/usr/bin/env bash
#
# brainout — host launcher.
#
# Starts the full hosted server stack from bin/server-match:
#
#   1. lobby hub       — the main-menu world players land in
#   2. all-modes match — rotates every map/mode in maps-set.json
#   3. free play       — persistent free play world (freeplay-maps.shuffle)
#
# Each server listens on its own port block from host.conf (defaults: lobby
# 36555-36557, match 36558-36560, free play 36561-36563). The client's
# offline handoff derives the match server from the lobby ports (+3) and the
# free play server (+6), so keep those relationships unless you also override
# brainout.lobby.matchServer / brainout.lobby.freeplayServer on the client.
#
# Players connect to the lobby block (e.g. game.xixx.dev;36555;36556;36557)
# and reach the other two servers through the in-game handoff.
#
# Press Ctrl-C to stop everything. Delete host.sh + host.conf to return to
# launching things by hand.
#
set -u

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_DIR="$HERE/server-match"

# Use the JRE bundled next to this script (when shipped as a dist) and fall
# back to the system java otherwise, so the same script works in the repo.
if [ -x "$HERE/runtime/bin/java" ]; then
    JAVA_BIN="$HERE/runtime/bin/java"
else
    JAVA_BIN="java"
fi

# --- configuration -----------------------------------------------------------

server_domain="xixx.dev"
lobby_ports="36555;36556;36557"
match_ports="36558;36559;36560"
freeplay_ports="36561;36562;36563"
freeplay_max_players=4
offline="true"

if [ -f "$HERE/host.conf" ]; then
    # shellcheck source=/dev/null
    . "$HERE/host.conf"
fi

IFS=';' read -r lobby_tcp lobby_udp lobby_http <<< "$lobby_ports"
IFS=';' read -r match_tcp match_udp match_http <<< "$match_ports"
IFS=';' read -r fp_tcp fp_udp fp_http <<< "$freeplay_ports"

offline_flag=""
if [ "$offline" = "true" ]; then
    offline_flag="--offline"
fi

# The client handoff expects match = lobby + 3 and free play = lobby + 6.
# Warn (don't fail) when host.conf breaks that relationship.
if [ $((match_tcp - lobby_tcp)) -ne 3 ] || [ $((fp_tcp - lobby_tcp)) -ne 6 ]; then
    echo "WARNING: non-default port blocks — the client handoff derives the match" >&2
    echo "         server at lobby+3 and free play at lobby+6. Pass matching" >&2
    echo "         -Dbrainout.lobby.matchServer / -Dbrainout.lobby.freeplayServer" >&2
    echo "         overrides to the client or it will not find them." >&2
fi

# server-match is a *generated* working directory (it is not tracked in git):
# it is bin/server's tracked configs + maps plus the server jar. On a fresh
# checkout it doesn't exist yet, so assemble it from bin/server and the jar
# built by `./gradlew :server:dist` before complaining. Existing files are
# never overwritten (-n), so a previously seeded local-market.json survives.
if [ ! -f "$SERVER_DIR/brainout-server.jar" ]; then
    if [ -f "$HERE/server/brainout-server.jar" ]; then
        echo "Assembling $SERVER_DIR from bin/server (first run)..."
        mkdir -p "$SERVER_DIR"
        cp -Rn "$HERE/server/." "$SERVER_DIR/" 2>/dev/null || true
    fi
fi

if [ ! -f "$SERVER_DIR/brainout-server.jar" ]; then
    echo "Missing $SERVER_DIR/brainout-server.jar — build the server distribution first:" >&2
    echo "    ./gradlew :server:dist" >&2
    exit 1
fi

# --- helpers -----------------------------------------------------------------

port_open() {
    # $1 = port
    timeout 2 bash -c "exec 3<>/dev/tcp/127.0.0.1/$1" >/dev/null 2>&1
}

wait_for_port() {
    local port="$1" tries=0
    while [ "$tries" -lt 120 ]; do
        port_open "$port" && return 0
        sleep 0.5
        tries=$((tries + 1))
    done
    return 1
}

pids=()
cleaned=false

cleanup() {
    # Idempotent: the EXIT trap runs cleanup again after on_signal exits,
    # and a second run must not re-kill or re-wait the servers.
    $cleaned && return 0
    cleaned=true

    local pid
    for pid in "${pids[@]:-}"; do
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
            kill "$pid" 2>/dev/null
        fi
    done
    for pid in "${pids[@]:-}"; do
        if [ -n "$pid" ]; then
            wait "$pid" 2>/dev/null
        fi
    done
}

# A TERM/INT while blocked in `wait` (the stack loop's `sleep 2`) only
# re-runs the trap AFTER the current builtin returns, so a foreground sleep
# can stall the shutdown for seconds. Kick the wait immediately too.
on_signal() {
    trap - INT TERM
    cleanup
    kill -TERM $$ 2>/dev/null
    exit 0
}

trap on_signal INT TERM
trap cleanup EXIT

start_server() {
    # $1 = log file name, $2 = env assignment (may be empty),
    # $3 = platform socket placeholder ("no"), $4 = "tcp,udp,http",
    # $5.. = server arguments
    local log="$1" env_assign="$2" sockets="$3" ports="$4"
    shift 4

    local first_port="${ports%%,*}"
    local pid

    if port_open "$first_port"; then
        echo "Port $first_port already open — is another brainout server already running? Aborting." >&2
        exit 1
    fi

    echo "Starting $log (ports $ports)..."

    (
        cd "$SERVER_DIR" || exit 1

        if [ -n "$env_assign" ]; then
            export "$env_assign"
        fi

        exec "$JAVA_BIN" \
            -Dbrainout.server.domain="$server_domain" \
            -XX:-OmitStackTraceInFastThrow -server \
            -XX:MaxHeapFreeRatio=25 -XX:MinHeapFreeRatio=25 \
            -XX:+UseG1GC -Xms16m -Xmx256m \
            -XX:InitiatingHeapOccupancyPercent=20 \
            -Djava.net.preferIPv4Stack=true \
            -jar brainout-server.jar "$sockets" "$ports" "$@" $offline_flag
    ) >"$HERE/$log" 2>&1 &

    pid=$!
    pids+=("$pid")

    if ! wait_for_port "$first_port"; then
        echo "$log did not open port $first_port in time — see $HERE/$log" >&2
        exit 1
    fi

    echo "$log is up (pid $pid)."
}

# --- servers -----------------------------------------------------------------

# 1. Lobby hub.
start_server "host-lobby.log" "" \
    no "$lobby_tcp,$lobby_udp,$lobby_http" \
    --mode lobby --settings server-lobby.json

# 2. All-modes match server (rotates maps-set.json: every shipped mode/map).
start_server "host-match.log" "" \
    no "$match_tcp,$match_udp,$match_http" \
    --settings server-settings.json --maps maps-set.json

# 3. Free play server (persistent world; player cap like the shipped launcher).
start_server "host-freeplay.log" "game_max_players=$freeplay_max_players" \
    no "$fp_tcp,$fp_udp,$fp_http" \
    --mode free --settings server-free.json --map freeplay-maps.shuffle

echo
echo "Hosting stack is up:"
echo "  lobby:    $lobby_tcp,$lobby_udp,$lobby_http   (host-lobby.log)"
echo "  match:    $match_tcp,$match_udp,$match_http   (host-match.log)"
echo "  freeplay: $fp_tcp,$fp_udp,$fp_http   (host-freeplay.log)"
echo
echo "Public lobby block for players (Caddy layer4 maps 36555-36563 onto"
echo "these internal ports): game.xixx.dev;36555;36556;36557 — see docs/HOSTING.md"
echo "Ctrl-C to stop."

# Stay alive while the stack runs; if any server stops, bring the rest down.
while true; do
    sleep 2

    alive=1
    for pid in "${pids[@]}"; do
        if ! kill -0 "$pid" 2>/dev/null; then
            alive=0
            break
        fi
    done

    if [ "$alive" != "1" ]; then
        echo "A server stopped — shutting the stack down." >&2
        break
    fi
done