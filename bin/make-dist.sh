#!/usr/bin/env bash
#
# brainout — Linux distribution packager.
#
# Assembles a self-contained, redistributable Linux x64 build of the game:
#
#   dist/brainout-linux-x64/
#   ├── play.sh / play.conf        # player launcher (connects to lobby_server)
#   ├── host.sh / host.conf        # hosted server stack launcher
#   ├── servers.json               # lobby "SERVER" menu presets
#   ├── client/                    # brainout-desktop.jar + content packages
#   ├── server/                    # lobby/match server working dir
#   ├── server-match/              # hosted-stack server working dir
#   ├── runtime/                   # bundled JRE (jlink, java.se) — no system Java needed
#   └── README.txt
#
# plus dist/brainout-linux-x64.tar.gz for download.
#
# The runtime is a jlink image of the Java SE modules plus jdk.unsupported
# (kryo/kryonet need sun.misc.Unsafe). play.sh / host.sh pick it up
# automatically via the bundled-runtime check they already contain.
#
# Reversible: delete dist/ (and the runtime check in the two launchers) and
# nothing changes in the repo. Requires the jars to be built first
# (./gradlew :desktop:dist and the server dist) — this script only packages.
#
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(dirname "$HERE")"

# --- configuration -----------------------------------------------------------

DIST_NAME="brainout-linux-x64"
OUT_DIR="${1:-$REPO/dist}"
DIST_ROOT="$OUT_DIR/$DIST_NAME"

# jlink module set: full Java SE + sun.misc.Unsafe (needed by kryo/kryonet).
JLINK_MODULES="java.se,jdk.unsupported"

# --- prerequisites -----------------------------------------------------------

# server-match is generated (not tracked in git). Assemble it from bin/server
# + the built server jar if it isn't there yet, so a fresh checkout can be
# packaged too. Mirrors the auto-assembly in host.sh.
SERVER_DIR="$HERE/server-match"
if [ ! -f "$SERVER_DIR/brainout-server.jar" ] && [ -f "$HERE/server/brainout-server.jar" ]; then
    echo "Assembling $SERVER_DIR from bin/server ..."
    mkdir -p "$SERVER_DIR"
    cp -Rn "$HERE/server/." "$SERVER_DIR/" 2>/dev/null || true
fi

CLIENT_JAR="$HERE/client/brainout-desktop.jar"
SERVER_JAR="$SERVER_DIR/brainout-server.jar"

for jar in "$CLIENT_JAR" "$SERVER_JAR"; do
    if [ ! -f "$jar" ]; then
        echo "Missing $jar — build it first (./gradlew :desktop:dist, then the server dist)." >&2
        exit 1
    fi
done

if ! command -v jlink >/dev/null 2>&1; then
    echo "jlink not found on PATH — a JDK (not just a JRE) is required to build the bundle." >&2
    exit 1
fi

# Resolve the JDK's jmods directory from the java on PATH.
JAVA_REAL="$(readlink -f "$(command -v java)")"
JAVA_HOME_DIR="$(dirname "$(dirname "$JAVA_REAL")")"
JMODS="$JAVA_HOME_DIR/jmods"

if [ ! -d "$JMODS" ]; then
    echo "Could not find jmods at $JMODS (java resolves to $JAVA_REAL)." >&2
    echo "Point JAVA_HOME at a full JDK and re-run." >&2
    exit 1
fi

echo "Packaging $DIST_NAME ..."
echo "  jmods:  $JMODS"
echo "  out:    $DIST_ROOT"

# --- reset output -------------------------------------------------------------

rm -rf "$DIST_ROOT"
mkdir -p "$DIST_ROOT"

# --- bundled runtime ----------------------------------------------------------

echo "  [1/4] building bundled JRE (jlink: $JLINK_MODULES) ..."
jlink --module-path "$JMODS" \
    --add-modules "$JLINK_MODULES" \
    --output "$DIST_ROOT/runtime" \
    --strip-debug

# --- game files ---------------------------------------------------------------

echo "  [2/4] copying client ..."
mkdir -p "$DIST_ROOT/client/packages"
cp "$CLIENT_JAR" "$DIST_ROOT/client/"
cp "$HERE/client/steam_appid.txt" "$DIST_ROOT/client/" 2>/dev/null || true
cp "$HERE/client/version.txt" "$DIST_ROOT/client/" 2>/dev/null || true
# Content packages (hash-only; client_unsafe stays true in play.conf).
cp "$HERE"/client/packages/*.zip "$DIST_ROOT/client/packages/"

echo "  [3/4] copying server working dirs ..."
cp -R "$HERE/server" "$DIST_ROOT/server"
cp -R "$HERE/server-match" "$DIST_ROOT/server-match"

echo "  [4/4] copying launchers ..."
cp "$HERE/play.sh" "$HERE/play.conf" "$HERE/host.sh" "$HERE/host.conf" "$HERE/servers.json" "$HERE/host.bat" "$DIST_ROOT/"
chmod +x "$DIST_ROOT/play.sh" "$DIST_ROOT/host.sh"

# Strip dev-only leftovers from the copied server dirs (runtime logs/state).
find "$DIST_ROOT/server" "$DIST_ROOT/server-match" -name "*.log" -delete 2>/dev/null || true

# --- readme -------------------------------------------------------------------

cat > "$DIST_ROOT/README.txt" <<'EOF'
brainout — self-hosted Linux x64 build
======================================

This bundle includes its own Java runtime (runtime/), so you do NOT need to
install Java. It runs on any modern Linux x64 distribution.

PLAY
----
  ./play.sh

  By default play.conf connects to the public lobby at game.xixx.dev. Edit
  play.conf (lobby_server / server_domain) to point at a different server, or
  use the in-game SERVER menu to switch presets.

HOST
----
  ./host.sh

  Starts the full server stack (lobby hub + all-modes match + free play) from
  the bundled server-match/ directory. See host.conf for port configuration.
  Press Ctrl-C to stop.

Both scripts use the bundled runtime automatically. Delete runtime/ and they
fall back to a system Java if one is installed.

CONFIG
------
  play.conf  — client launcher settings (server_domain, lobby_server, ...)
  host.conf  — hosted stack settings (ports, offline mode, ...)
  servers.json — presets shown in the in-game SERVER menu

Everything here is additive: remove the bundle and the original repo layout is
unchanged.
EOF

# --- tarball ------------------------------------------------------------------

echo "  creating tarball ..."
tar -czf "$OUT_DIR/$DIST_NAME.tar.gz" -C "$OUT_DIR" "$DIST_NAME"

echo
echo "Done."
echo "  dir:     $DIST_ROOT"
echo "  tarball: $OUT_DIR/$DIST_NAME.tar.gz"
du -sh "$DIST_ROOT" "$OUT_DIR/$DIST_NAME.tar.gz" 2>/dev/null || true
