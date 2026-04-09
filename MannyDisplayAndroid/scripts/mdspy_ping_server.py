#!/usr/bin/env python3
"""
Minimal TCP server for smoke-testing the Android client: accepts one connection,
sends MDSP ping frames (type 0x11) so the app answers with pong (0x12).

Usage (from Mac or PC on same LAN as the tablet):
  python3 mdspy_ping_server.py 9000

Point the app at this machine's IP and the same port. Status should show Streaming;
wireshark/tcpdump can confirm pong replies.
"""
import socket
import struct
import sys


def mdsp_frame(version: int, pkt_type: int, payload: bytes) -> bytes:
    return b"MDSP" + bytes([version & 0xFF, pkt_type & 0xFF]) + struct.pack(
        ">I", len(payload)
    ) + payload


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 9000
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("0.0.0.0", port))
    s.listen(1)
    print(f"Listening on 0.0.0.0:{port} …")
    conn, addr = s.accept()
    print(f"Client {addr} connected")
    with conn:
        for _ in range(3):
            conn.sendall(mdsp_frame(1, 0x11, b""))
        conn.shutdown(socket.SHUT_WR)
        try:
            data = conn.recv(4096)
            print(f"Received {len(data)} bytes (includes MDSP pong replies)")
        except OSError:
            pass
    s.close()
    print("Done.")


if __name__ == "__main__":
    main()
