#!/usr/bin/env bash
#
# brainout — systemd *user* service installer.
#
# Installs (or removes) a systemd user unit that runs bin/host.sh, so the
# hosted stack starts automatically. A *user* service is used on purpose:
#
#   - it runs as your own user, so no root/sudo and no separate system user,
#   - the log files land in bin/ where host.sh expects them,
#   - "linger" keeps it alive after you log out, at boot, with no desktop.
#
# Usage:
#   ./install-service.sh install    # install + enable + start now
#   ./install-service.sh uninstall  # stop + disable + remove the unit
#   ./install-service.sh status     # show whether it's running
#
# Reversible: uninstall removes everything it added. Requires systemd (any
# modern desktop/server Linux); the game itself still only needs a JRE.
#
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(dirname "$HERE")"
UNIT_NAME="brainout-host.service"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT_PATH="$UNIT_DIR/$UNIT_NAME"

action="${1:-}"

host_sh="$HERE/host.sh"
if [ ! -x "$host_sh" ] && [ ! -f "$host_sh" ]; then
    echo "$host_sh not found — nothing to install." >&2
    exit 1
fi

case "$action" in
    install)
        if [ ! -f "$HERE/server-match/brainout-server.jar" ] && [ ! -f "$HERE/server/brainout-server.jar" ]; then
            echo "No server jar found. Build it first:  ./gradlew :server:dist" >&2
            exit 1
        fi

        mkdir -p "$UNIT_DIR"
        cat > "$UNIT_PATH" <<EOF
# Managed by bin/install-service.sh — edit bin/host.sh + bin/host.conf, not this.
[Unit]
Description=brainout hosted server stack
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=$HERE
ExecStart=$host_sh
Restart=on-failure
RestartSec=5

[Install]
WantedBy=default.target
EOF
        echo "Wrote $UNIT_PATH"

        systemctl --user daemon-reload
        systemctl --user enable --now "$UNIT_NAME"

        # Keep it running after logout / at boot (no desktop session needed).
        if command -v loginctl >/dev/null 2>&1; then
            loginctl enable-linger "$(id -un)" 2>/dev/null || true
            echo "Enabled lingering for $(id -un) so the stack survives logout/reboot."
        else
            echo "NOTE: run 'sudo loginctl enable-linger $(id -un)' to keep the stack running headless."
        fi

        echo
        echo "Installed. The stack is starting now; check:  $0 status"
        echo "Logs: $HERE/host-lobby.log, host-match.log, host-freeplay.log"
        ;;

    uninstall)
        if [ -f "$UNIT_PATH" ]; then
            systemctl --user disable --now "$UNIT_NAME" 2>/dev/null || true
            rm -f "$UNIT_PATH"
            systemctl --user daemon-reload
            echo "Removed $UNIT_PATH"
        else
            echo "$UNIT_PATH does not exist — nothing to remove."
        fi
        ;;

    status)
        systemctl --user status "$UNIT_NAME" --no-pager 2>&1 || true
        echo
        echo "Recent log tail:"
        tail -n 20 "$HERE/host-lobby.log" 2>/dev/null || echo "(no host-lobby.log yet)"
        ;;

    *)
        echo "Usage: $0 {install|uninstall|status}" >&2
        exit 1
        ;;
esac
