#!/bin/bash
# Self-restarting wrapper for lacia-tls-relay.py (the bench AVD's only path to the prod
# server). PID 1 on this machine is a plain init with no systemd/cron, so supervision
# has to come from the user session: this script runs the relay forever, and
# ~/.config/autostart/lacia-tls-relay.desktop revives it at login.
exec >>"$HOME/.local/state/lacia-tls-relay.log" 2>&1
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
echo "$(date -Is) relay watchdog starting"
while true; do
  /usr/bin/python3 "$REPO/scripts/lacia-tls-relay.py" || echo "$(date -Is) relay exited rc=$?"
  sleep 5
done
