#!/bin/bash
# Keeps an SSH local forward from the bench host to prod's plain listener:
#   127.0.0.1:8088 -> openpixie-server 127.0.0.1:8080
# The relay (lacia-tls-relay.py) speaks plain HTTP to 8088 when started with
# LACIA_RELAY_TARGET=127.0.0.1:8088 LACIA_RELAY_PLAIN=1.
# Why: the direct link has ~12% packet loss and ~340 ms RTT; an SSH stream absorbs
# loss with retransmits, and skipping per-request TLS cuts TTFB from 2-3 s to ~0.6 s.
exec >>"$HOME/.local/state/lacia-prod-tunnel.log" 2>&1
echo "$(date -Is) tunnel watchdog starting"
while true; do
  ssh -N -o ExitOnForwardFailure=yes -o ServerAliveInterval=10 -o ServerAliveCountMax=3 \
    -o ConnectTimeout=10 -L 127.0.0.1:8088:127.0.0.1:8080 openpixie-server
  echo "$(date -Is) ssh tunnel exited rc=$?; retrying in 3s"
  sleep 3
done
