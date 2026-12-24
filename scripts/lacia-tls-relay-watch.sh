#!/bin/bash
# Self-restarting wrapper for lacia-tls-relay.py (the bench AVD's only path to the prod
# server). PID 1 on this machine is a plain init with no systemd/cron, so supervision
# has to come from the user session: this script runs the relay forever, and
# ~/.config/autostart/lacia-tls-relay.desktop revives it at login.
exec >>"$HOME/.local/state/lacia-tls-relay.log" 2>&1
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
echo "$(date -Is) relay watchdog starting"
# Keep the SSH forward to prod's plain listener alive and route the relay through it.
pgrep -f "[l]acia-prod-tunnel-watch" >/dev/null || \
  nohup "$REPO/scripts/lacia-prod-tunnel-watch.sh" >>"$HOME/.local/state/lacia-prod-tunnel.log" 2>&1 &
export LACIA_RELAY_TARGET="${LACIA_RELAY_TARGET:-127.0.0.1:8088}"
export LACIA_RELAY_PLAIN="${LACIA_RELAY_PLAIN:-1}"
while true; do
  /usr/bin/python3 "$REPO/scripts/lacia-tls-relay.py" || echo "$(date -Is) relay exited rc=$?"
  sleep 5
done
