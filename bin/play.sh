#!/usr/bin/env bash
#
# brainout — play launcher.
#
# Starts the local lobby server (when needed), waits until it is listening,
# then launches the game client connected to the configured lobby server.
#
# The game always starts, even without a public server: when no server is
# configured — or the configured one can't be reached — it falls back to the
# local server (auto_fallback / fallback_server in play.conf) and spins the
# hosted stack up if needed.
#
# When the client exits, servers that this script started are stopped again;
# ones that were already running are left alone.
#
# All behaviour is controlled by play.conf next to this script. Delete both
# files to return to launching things by hand.
#
set -u

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# --- configuration -----------------------------------------------------------

server_domain="xixx.dev"
lobby_server="game.xixx.dev;36555;36556;36557"
auto_start_lobby="true"
auto_fallback="true"
fallback_server="127.0.0.1;37555;37556;37557"
client_offline="true"
client_unsafe="true"

if [ -f "$HERE/play.conf" ]; then
    # shellcheck source=/dev/null
    . "$HERE/play.conf"
fi

# No server configured means "just let me play": default to the local server.
if [ -z "$lobby_server" ]; then
    lobby_server="$fallback_server"
fi

IFS=';' read -r lobby_host lobby_tcp lobby_udp lobby_http <<< "$lobby_server"

# The client expects brainout://base64("host;tcp;udp;http")
connect_uri="brainout://$(printf '%s' "$lobby_server" | base64 | tr -d '\n')"

# Fallback for terminals started without a display (the game window runs on
# the primary X display otherwise).
export DISPLAY="${DISPLAY:-:0.0}"

# Use the JRE bundled next to this script (when shipped as a dist) and fall
# back to the system java otherwise, so the same script works in the repo.
if [ -x "$HERE/runtime/bin/java" ]; then
    JAVA_BIN="$HERE/runtime/bin/java"
else
    JAVA_BIN="java"
fi

# --- helpers -----------------------------------------------------------------

port_open() {
    # $1 = host, $2 = port
    timeout 2 bash -c "exec 3<>/dev/tcp/$1/$2" >/dev/null 2>&1
}

wait_for_port() {
    local host="$1" port="$2" tries=0
    while [ "$tries" -lt 120 ]; do
        port_open "$host" "$port" && return 0
        sleep 0.5
        tries=$((tries + 1))
    done
    return 1
}

lobby_reachable() {
    # $1 = host, $2 = port. Unlike port_open this sees through a front proxy:
    # Caddy accepts the TCP connection even when the game server behind it is
    # down, then closes it. A live server keeps the connection open (or sends
    # data); a dead backend gets an immediate close, which counts as
    # unreachable.
    timeout 6 bash -c '
        exec 3<>"/dev/tcp/$1/$2" || exit 1
        rc=0
        read -u 3 -t 2 -r _ 2>/dev/null || rc=$?
        [ "$rc" -ne 1 ]
    ' _ "$1" "$2" >/dev/null 2>&1
}

# --- lobby server --------------------------------------------------------------

lobby_pid=""
stack_pid=""

# Set while this instance started a server itself: the ownership file marks
# that, so a relaunched instance (SERVER menu) knows a teardown is coming and
# waits for it to finish before probing — see wait_for_previous_teardown.
owner_file="$HERE/.play-server-owner"
owns_server=false

cleanup() {
    if [ -n "$stack_pid" ] && kill -0 "$stack_pid" 2>/dev/null; then
        echo "Stopping the server stack (pid $stack_pid)..."
        kill "$stack_pid" 2>/dev/null
        wait "$stack_pid" 2>/dev/null
    fi
    if [ -n "$lobby_pid" ] && kill -0 "$lobby_pid" 2>/dev/null; then
        echo "Stopping lobby server (pid $lobby_pid)..."
        kill "$lobby_pid" 2>/dev/null
        wait "$lobby_pid" 2>/dev/null
    fi
    if [ "$owns_server" = "true" ]; then
        rm -f "$owner_file"
    fi
}
trap cleanup EXIT INT TERM

wait_for_previous_teardown() {
    # The SERVER menu rewrites play.conf and relaunches this script while the
    # previous instance is still shutting a server stack it started down. A
    # relaunched instance that probes during that teardown would "reuse" a
    # server that is about to die — the client connects, the stack disappears
    # underneath it ("connection lost", failed map download).
    #
    # So when play.conf was just rewritten (a relaunch follows the server
    # switch by seconds) and a previous launcher still owns a running stack,
    # wait for that instance to finish stopping its servers before probing.
    # Hand-launched second instances are not delayed (play.conf is old then).
    [ -f "$owner_file" ] || return 0
    [ -f "$HERE/play.conf" ] || return 0

    if ! find "$HERE/play.conf" -newermt "-20 seconds" >/dev/null 2>&1; then
        return 0
    fi

    local owner_pid
    owner_pid="$(cat "$owner_file" 2>/dev/null)"

    case "$owner_pid" in
        ''|"$")
            rm -f "$owner_file"
            return 0
            ;;
    esac

    if ! kill -0 "$owner_pid" 2>/dev/null; then
        # Stale ownership file — the previous instance was killed hard.
        rm -f "$owner_file"
        return 0
    fi

    # The local stack's lobby port: when it closes, the teardown is done.
    local tcp_port="0"
    local conf_target=""
    conf_target="$(grep -E '^lobby_server=' "$HERE/play.conf" 2>/dev/null | tail -1 | sed 's/^lobby_server="//; s/"$//')"
    case "$conf_target" in
        127.0.0.1:*|localhost:*) tcp_port="${conf_target#*:}" ;;
    esac
    tcp_port="${tcp_port%%;*}"
    case "$tcp_port" in
        ''|*[!0-9]*) tcp_port="0" ;;
    esac

    echo "A previous launcher still owns the server stack —"
    echo "waiting for it to stop its servers (up to 60s)..."

    local tries=0
    while [ "$tries" -lt 120 ]; do
        # Ownership released: the previous instance finished its cleanup.
        [ -f "$owner_file" ] && return 0
        # Ports gone: the stack is dead either way — proceeding now would
        # otherwise waste time waiting for the previous client to exit.
        if [ "$tcp_port" != "0" ] && ! port_open 127.0.0.1 "$tcp_port"; then
            rm -f "$owner_file"
            return 0
        fi
        sleep 0.5
        tries=$((tries + 1))
    done

    echo "Previous launcher did not finish in time — proceeding anyway."
    rm -f "$owner_file"
}

fell_back="false"

maybe_fallback() {
    # When the configured lobby can't actually be reached (no public server,
    # broken forwarding, hosted stack not running, ...) point at the local
    # server and make sure one gets started.
    if [ "$auto_fallback" != "true" ]; then
        return 0
    fi

    if [ "$lobby_server" = "$fallback_server" ]; then
        return 0
    fi

    if lobby_reachable "$lobby_host" "$lobby_tcp"; then
        return 0
    fi

    echo "Can't reach the configured lobby ($lobby_server) —"
    echo "falling back to the local server ($fallback_server)."

    lobby_server="$fallback_server"
    IFS=';' read -r lobby_host lobby_tcp lobby_udp lobby_http <<< "$lobby_server"

    # The client expects brainout://base64("host;tcp;udp;http")
    connect_uri="brainout://$(printf '%s' "$lobby_server" | base64 | tr -d '\n')"

    auto_start_lobby="true"
    fell_back="true"
}

maybe_start_lobby() {
    if [ "$auto_start_lobby" != "true" ]; then
        return 0
    fi

    if port_open "$lobby_host" "$lobby_tcp"; then
        echo "Lobby server already listening on $lobby_host:$lobby_tcp — reusing it."
        return 0
    fi

    # When the fallback kicked in, start the full hosted stack (lobby +
    # all-modes match + free play) if host.sh is around, so every mode works
    # offline too; a plain lobby server otherwise.
    if [ "$fell_back" = "true" ] && [ -f "$HERE/host.sh" ]; then
        echo "Starting the hosted server stack (host.sh)..."

        nohup bash "$HERE/host.sh" >"$HERE/host-stack.log" 2>&1 &
        stack_pid=$!

        if ! wait_for_port 127.0.0.1 "$lobby_tcp"; then
            echo "The server stack did not open port $lobby_tcp in time — see $HERE/host-stack.log" >&2
            exit 1
        fi

        echo "Hosted stack is up (pid $stack_pid)."
        echo "$$" >"$owner_file"
        owns_server=true
        return 0
    fi

    echo "Starting local lobby server..."

    (
        cd "$HERE/server" || exit 1
        exec "$JAVA_BIN" -Dbrainout.server.domain="$server_domain" \
            -XX:-OmitStackTraceInFastThrow -server \
            -XX:MaxHeapFreeRatio=25 -XX:MinHeapFreeRatio=25 \
            -XX:+UseG1GC -Xms16m -Xmx256m \
            -XX:InitiatingHeapOccupancyPercent=20 \
            -Djava.net.preferIPv4Stack=true \
            -jar brainout-server.jar no "$lobby_tcp,$lobby_udp,$lobby_http" \
            --mode lobby --settings server-lobby.json --offline
    ) >"$HERE/lobby-server.log" 2>&1 &

    lobby_pid=$!

    if ! wait_for_port "$lobby_host" "$lobby_tcp"; then
        echo "Lobby server did not open port $lobby_tcp in time — see $HERE/lobby-server.log" >&2
        exit 1
    fi

    echo "Lobby server is up (pid $lobby_pid)."
    echo "$$" >"$owner_file"
    owns_server=true
}

# --- client ----------------------------------------------------------------------

launch_client() {
    local args=(--connect "$connect_uri")

    if [ "$client_offline" = "true" ]; then
        args+=(--offline)
    fi

    if [ "$client_unsafe" = "true" ]; then
        args+=(--unsafe)
    fi

    echo "Launching client -> $lobby_server (backend domain: $server_domain)"

    cd "$HERE/client" || exit 1

    "$JAVA_BIN" -Dbrainout.server.domain="$server_domain" \
        -jar brainout-desktop.jar "${args[@]}"
}

wait_for_previous_teardown
maybe_fallback
maybe_start_lobby
launch_client