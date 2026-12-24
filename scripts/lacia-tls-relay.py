"""Plain-HTTP -> official HTTPS gateway relay for the benchmark emulator.

Lives in the repo; run it on the bench host (not on the server). The AVD reaches
it at 10.0.2.2:8081 (the emulator's alias for the host loopback). Bind address
defaults to 0.0.0.0 because some emulator/network combinations route 10.0.2.2 to
the host's primary interface rather than loopback; override to 127.0.0.1 with
LACIA_RELAY_BIND if the host is on a shared network and you want to shrink the
exposure (agents on the LAN could otherwise relay through it; they would still
need their own device token).

The guest clock is pinned to 2025-10-16 for the calendar verifiers, but the
official server's certificate starts 2026-12-03, so Android rejects it as
not-yet-valid.  The host clock is correct.  This relay listens on
0.0.0.0:8081, accepts the app's plain HTTP gateway calls and forwards each one
over TLS to the official server with the Host header rewritten.

Streaming rules learned the hard way: model calls that reason before answering
send nothing for tens of seconds, and the original 30 s upstream socket timeout
turned every such gap into an "unexpected end of stream" on the device — and,
once the stream had started, the error handler's HTTP/1.1 502 banner was written
into the body of a live text/event-stream. The upstream now blocks indefinitely
between chunks (the server closes when it is done), a 502 is only ever sent
before the first response byte, and each direction closes independently.
"""
import os
import socket
import ssl
import threading

LISTEN = (os.environ.get("LACIA_RELAY_BIND", "0.0.0.0"), 8081)
TARGET = ("lacia.canton.graphics", 443)
HOST_HEADER = b"Host: lacia.canton.graphics\r\n"

# Optional plain-HTTP upstream over an SSH tunnel:
#   LACIA_RELAY_TARGET=127.0.0.1:8088  LACIA_RELAY_PLAIN=1
# The bench host's Wi-Fi link to the prod box shows ~12% packet loss and ~340 ms
# RTT; fresh TLS handshakes per request stalled or reset often enough that 11 of 22
# G1 tasks died on relay 502s before the request ever reached the server. A local
# port forward through an SSH connection (one persistent TCP stream) to the
# server's plain listener cuts TTFB from 2-3 s to ~0.6 s and rides out packet loss.
_TARGET_ENV = os.environ.get("LACIA_RELAY_TARGET", "").strip()
if _TARGET_ENV:
    host, _, port = _TARGET_ENV.rpartition(":")
    TARGET = (host, int(port))
RELAY_PLAIN = os.environ.get("LACIA_RELAY_PLAIN", "").strip() in ("1", "true", "yes")

# How long to wait for the request head/body from the device. This is a buggy
# client guard, not a stream limit.
REQUEST_TIMEOUT = 60
# Between response chunks the server may pause for as long as the model thinks;
# there is no correct finite value, so the pipe simply blocks.
UPSTREAM_TIMEOUT = None


def read_head(sock):
    data = b""
    while b"\r\n\r\n" not in data and len(data) < 262144:
        chunk = sock.recv(8192)
        if not chunk:
            break
        data += chunk
    return data


def handle(client):
    started = False
    try:
        client.settimeout(REQUEST_TIMEOUT)
        head = read_head(client)
        if b"\r\n\r\n" not in head:
            return
        header, rest = head.split(b"\r\n\r\n", 1)
        lines = header.split(b"\r\n")
        content_length = 0
        rewritten = [lines[0]]
        for line in lines[1:]:
            low = line.lower()
            if low.startswith(b"host:"):
                rewritten.append(HOST_HEADER.rstrip(b"\r\n"))
            elif low.startswith(b"proxy-connection:"):
                continue
            elif low.startswith(b"connection:") or low.startswith(b"keep-alive:"):
                continue
            else:
                rewritten.append(line)
            if low.startswith(b"content-length:"):
                try:
                    content_length = int(line.split(b":", 1)[1].strip())
                except ValueError:
                    content_length = 0
        rewritten.append(b"Connection: close")
        body = rest
        while len(body) < content_length:
            chunk = client.recv(65536)
            if not chunk:
                break
            body += chunk
        request = b"\r\n".join(rewritten) + b"\r\n\r\n" + body

        raw = socket.create_connection(TARGET, timeout=30)
        raw.settimeout(UPSTREAM_TIMEOUT)
        if RELAY_PLAIN:
            upstream = raw
        else:
            ctx = ssl.create_default_context()
            upstream = ctx.wrap_socket(raw, server_hostname="lacia.canton.graphics")
        upstream.sendall(request)

        # Frame the response ourselves instead of waiting for the upstream to close:
        # prod's plain listener keeps the connection alive even after our Connection: close,
        # so the old recv-until-EOF loop held the client socket open for ~33 s after the
        # body was complete. Android's HttpURLConnection pooled that socket and its next
        # request sat unserved on the relay's busy connection, adding ~33 s to every step.
        # Read the head, send it with Connection: close (so the client never pools), then
        # stop as soon as Content-Length / the chunked terminator ends the body.
        head_buf = b""
        body_remaining = None
        chunked = False
        chunk_tail = b""
        while True:
            chunk = upstream.recv(65536)
            if not chunk:
                break
            if not started:
                head_buf += chunk
                if b"\r\n\r\n" not in head_buf:
                    if len(head_buf) > 262144:
                        break
                    continue
                header, _, body = head_buf.partition(b"\r\n\r\n")
                lines = header.split(b"\r\n")
                content_length = None
                for line in lines[1:]:
                    low = line.lower()
                    if low.startswith(b"content-length:"):
                        try:
                            content_length = int(line.split(b":", 1)[1].strip())
                        except ValueError:
                            content_length = None
                    elif low.startswith(b"transfer-encoding:") and b"chunked" in low:
                        chunked = True
                out_lines = [lines[0]]
                for line in lines[1:]:
                    if not line.lower().startswith(b"connection:"):
                        out_lines.append(line)
                out_lines.append(b"Connection: close")
                started = True
                client.sendall(b"\r\n".join(out_lines) + b"\r\n\r\n")
                if body:
                    client.sendall(body)
                if content_length is not None and not chunked:
                    body_remaining = content_length - len(body)
                    if body_remaining <= 0:
                        break
                elif chunked:
                    chunk_tail = (chunk_tail + body)[-8:]
                    if b"0\r\n\r\n" in chunk_tail:
                        break
                continue
            started = True
            client.sendall(chunk)
            if body_remaining is not None:
                body_remaining -= len(chunk)
                if body_remaining <= 0:
                    break
            elif chunked:
                chunk_tail = (chunk_tail + chunk)[-8:]
                if b"0\r\n\r\n" in chunk_tail:
                    break
        # Signal the end to the device cleanly.
        try:
            client.shutdown(socket.SHUT_WR)
        except OSError:
            pass
    except Exception as e:
        # A 502 is only meaningful before any response byte: after that the body belongs to
        # the live stream, and writing a status line into it corrupts the consumer (that
        # corrupted SSE is what Android reported as "unexpected end of stream").
        if not started:
            try:
                client.sendall(
                    b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                )
            except OSError:
                pass
        print("relay error:", repr(e), flush=True)
    finally:
        try:
            client.close()
        except OSError:
            pass


def main():
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(LISTEN)
    server.listen(64)
    print(f"relay listening on {LISTEN} -> {TARGET}", flush=True)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
