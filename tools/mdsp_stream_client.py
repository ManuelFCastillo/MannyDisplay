#!/usr/bin/env python3
"""
MDSP TCP stream probe — same framing as MannyDisplay Android (PacketParser.kt).

Usage:
  python3 mdsp_stream_client.py HOST PORT
  python3 mdsp_stream_client.py 192.168.1.10 9000 --verbose
  python3 mdsp_stream_client.py 127.0.0.1 9000 --duration 5
  python3 mdsp_stream_client.py 127.0.0.1 7823 --play              # mpv if installed, else ffplay
  python3 mdsp_stream_client.py 127.0.0.1 7823 --play --player mpv
  python3 mdsp_stream_client.py 127.0.0.1 7823 --play --player ffplay
  python3 mdsp_stream_client.py 127.0.0.1 7823 --play --play-buffer-bytes 0   # no Python prebuffer
  python3 mdsp_stream_client.py 127.0.0.1 7823 --play --mpv-osc    # show mpv controller (may flicker)

Responds to server PING (0x11) with PONG (0x12) so keepalives match the app.
"""

from __future__ import annotations

import argparse
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from collections import defaultdict
from queue import Empty, Queue
from typing import List, Optional, Tuple

START_CODE_4 = b"\x00\x00\x00\x01"
START_CODE_3 = b"\x00\x00\x01"

MAGIC = b"MDSP"
HEADER_SIZE = 10
MAX_PAYLOAD = 16 * 1024 * 1024

TYPE_NAMES = {
    0x01: "CODEC_CONFIG",
    0x02: "VIDEO_FRAME",
    0x03: "RESIZE",
    0x10: "INPUT_EVENT",
    0x11: "PING",
    0x12: "PONG",
}


def read_be32(raw: bytes, offset: int) -> int:
    return struct.unpack_from(">I", raw, offset)[0]


def build_packet(version: int, type_: int, payload: bytes = b"") -> bytes:
    if not (0 <= version <= 255 and 0 <= type_ <= 255):
        raise ValueError("version/type out of range")
    if len(payload) > MAX_PAYLOAD:
        raise ValueError("payload too large")
    return MAGIC + bytes([version, type_]) + struct.pack(">I", len(payload)) + payload


def index_of_magic(raw: bytes, start: int) -> int:
    j = raw.find(MAGIC, start)
    return j


class PacketParser:
    """Matches PacketParser.kt drain/append behavior."""

    def __init__(self) -> None:
        self._buf = bytearray()

    def append(self, data: bytes) -> List[Tuple[int, int, bytes]]:
        self._buf.extend(data)
        return self._drain()

    def _drain(self) -> List[Tuple[int, int, bytes]]:
        raw = bytes(self._buf)
        self._buf.clear()
        out: List[Tuple[int, int, bytes]] = []
        i = 0
        while i < len(raw):
            magic_idx = index_of_magic(raw, i)
            if magic_idx < 0:
                self._buf.extend(raw[i:])
                break
            header_end = magic_idx + HEADER_SIZE
            if header_end > len(raw):
                self._buf.extend(raw[magic_idx:])
                break
            version = raw[magic_idx + 4]
            type_ = raw[magic_idx + 5]
            payload_len = read_be32(raw, magic_idx + 6)
            if payload_len < 0 or payload_len > MAX_PAYLOAD:
                i = magic_idx + 1
                continue
            packet_end = header_end + payload_len
            if packet_end > len(raw):
                self._buf.extend(raw[magic_idx:])
                break
            payload = raw[header_end:packet_end]
            out.append((version, type_, payload))
            i = packet_end
        return out


def describe_resize(payload: bytes) -> str:
    if len(payload) < 8:
        return f"short payload ({len(payload)} B)"
    w, h = read_be32(payload, 0), read_be32(payload, 4)
    return f"{w}x{h}"


def describe_codec_config(payload: bytes) -> str:
    if not payload:
        return "empty"
    if payload[0] == 1 and len(payload) >= 7:
        return f"avcC-like ({len(payload)} B)"
    if b"\x00\x00\x01" in payload or b"\x00\x00\x00\x01" in payload:
        return f"Annex-B-ish ({len(payload)} B)"
    return f"opaque ({len(payload)} B)"


def nal_type_from_rbsp_first_byte(b: int) -> int:
    return b & 0x1F


def peek_video_summary(payload: bytes) -> str:
    """Best-effort: first NAL type if we can see one."""
    if not payload:
        return ""
    # Try 4-byte length prefix
    if len(payload) >= 5:
        n = read_be32(payload, 0)
        if 1 <= n <= len(payload) - 4 and n < 2_000_000:
            rbsp = payload[4 : 4 + n]
            if rbsp:
                return f"length-prefixed first NAL type {nal_type_from_rbsp_first_byte(rbsp[0])}"
    # Annex B
    idx = payload.find(b"\x00\x00\x01")
    if idx >= 0:
        off = idx + 3
        if off < len(payload) and payload[off] == 0:
            off += 1
        if off < len(payload):
            return f"Annex-B first NAL type {nal_type_from_rbsp_first_byte(payload[off])}"
    return ""


def avcc_to_annex_b(avcC: bytes) -> bytes:
    """AVCDecoderConfigurationRecord -> Annex B SPS/PPS (matches Mac Encoder.parseAvcCDecoderConfigToAVCCSPSPPS + start codes)."""
    if len(avcC) < 7 or avcC[0] != 1:
        return b""
    num_sps = avcC[5] & 0x1F
    idx = 6
    out = bytearray()
    for _ in range(num_sps):
        if idx + 2 > len(avcC):
            return bytes(out)
        ln = (avcC[idx] << 8) | avcC[idx + 1]
        idx += 2
        if ln <= 0 or idx + ln > len(avcC):
            return bytes(out)
        out.extend(START_CODE_4)
        out.extend(avcC[idx : idx + ln])
        idx += ln
    if idx >= len(avcC):
        return bytes(out)
    num_pps = avcC[idx]
    idx += 1
    for _ in range(num_pps):
        if idx + 2 > len(avcC):
            return bytes(out)
        ln = (avcC[idx] << 8) | avcC[idx + 1]
        idx += 2
        if ln <= 0 or idx + ln > len(avcC):
            return bytes(out)
        out.extend(START_CODE_4)
        out.extend(avcC[idx : idx + ln])
        idx += ln
    return bytes(out)


def codec_config_to_annex_b(payload: bytes) -> bytes:
    """
    MDSP 0x01 payload -> elementary stream prefix for ffplay/ffmpeg.
    Handles: raw Annex B, avcC blob, or 4-byte BE length + RBSP pairs (VideoToolbox path on Mac).
    """
    if not payload:
        return b""
    if START_CODE_4 in payload or START_CODE_3 in payload:
        return payload
    if payload[0] == 1 and len(payload) >= 7:
        return avcc_to_annex_b(payload)
    out = bytearray()
    o = 0
    while o + 4 <= len(payload):
        n = read_be32(payload, o)
        o += 4
        if n <= 0 or o + n > len(payload):
            break
        out.extend(START_CODE_4)
        out.extend(payload[o : o + n])
        o += n
    return bytes(out)


def run_client(
    host: str,
    port: int,
    verbose: bool,
    duration: Optional[float],
    stats_interval: float,
) -> int:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    try:
        sock.connect((host, port))
    except OSError as e:
        print(f"connect failed: {e}", file=sys.stderr)
        return 1

    parser = PacketParser()
    counts: dict[int, int] = defaultdict(int)
    bytes_in = 0
    video_bytes = 0
    t0 = time.monotonic()
    last_stat = t0
    deadline = (t0 + duration) if duration is not None else None

    print(f"connected to {host}:{port}", file=sys.stderr)

    try:
        while True:
            if deadline is not None and time.monotonic() >= deadline:
                break
            sock.settimeout(1.0 if deadline is None else max(0.1, deadline - time.monotonic()))
            try:
                chunk = sock.recv(65536)
            except socket.timeout:
                continue
            if not chunk:
                print("server closed connection", file=sys.stderr)
                break
            bytes_in += len(chunk)
            packets = parser.append(chunk)
            for version, type_, payload in packets:
                counts[type_] += 1
                if type_ == 0x11:
                    sock.sendall(build_packet(version, 0x12))
                    if verbose:
                        print(f"PING -> PONG (version={version})")
                elif type_ == 0x02:
                    video_bytes += len(payload)
                    if verbose:
                        extra = peek_video_summary(payload)
                        suffix = f"  {extra}" if extra else ""
                        print(f"VIDEO_FRAME payload={len(payload)} B{suffix}")
                elif type_ == 0x01 and verbose:
                    print(f"CODEC_CONFIG {describe_codec_config(payload)}")
                elif type_ == 0x03 and verbose:
                    print(f"RESIZE {describe_resize(payload)}")
                elif verbose:
                    name = TYPE_NAMES.get(type_, f"0x{type_:02x}")
                    print(f"{name} version={version} payload={len(payload)} B")

            now = time.monotonic()
            if not verbose and now - last_stat >= stats_interval:
                elapsed = now - t0
                mb_s = (bytes_in / elapsed / 1e6) if elapsed > 0 else 0.0
                v = counts[0x02]
                cc = counts[0x01]
                rs = counts[0x03]
                fps = v / elapsed if elapsed > 0 else 0.0
                line = (
                    f"t={elapsed:5.1f}s  in={bytes_in/1e6:6.2f} MB  ({mb_s:4.2f} MB/s)  "
                    f"0x01={cc} 0x02={v} 0x03={rs}  ~{fps:.1f} vid pkt/s"
                )
                print(line, flush=True)
                last_stat = now
    finally:
        sock.close()

    elapsed = time.monotonic() - t0
    print("", file=sys.stderr)
    print(f"--- summary ({elapsed:.2f}s) ---", file=sys.stderr)
    print(f"TCP bytes read: {bytes_in}", file=sys.stderr)
    print(f"video payload bytes: {video_bytes}", file=sys.stderr)
    for t in sorted(counts.keys()):
        name = TYPE_NAMES.get(t, f"0x{t:02x}")
        print(f"  {name}: {counts[t]}", file=sys.stderr)

    if counts[0x01] == 0:
        print("warning: no CODEC_CONFIG (0x01) seen", file=sys.stderr)
    if counts[0x02] == 0:
        print("warning: no VIDEO_FRAME (0x02) seen", file=sys.stderr)
    return 0


def _ffplay_cmd(exe: str) -> list[str]:
    # Raw ES H.264 has no timestamps: wallclock PTS + infbuf; avoid nobuffer so libav can pre-read a bit.
    # analyzeduration is in MICROSECONDS here (libav ffplay).
    return [
        exe,
        "-nostats",
        "-loglevel",
        "warning",
        "-window_title",
        "MannyDisplay MDSP",
        "-left",
        "120",
        "-top",
        "120",
        "-use_wallclock_as_timestamps",
        "1",
        "-probesize",
        "2097152",
        "-analyzeduration",
        "1500000",
        "-infbuf",
        "-f",
        "h264",
        "-i",
        "pipe:0",
        "-autoexit",
    ]


def _mpv_cmd(exe: str, *, show_osc: bool) -> list[str]:
    # display-resample: pace output to the display refresh (smoothest for live mirror).
    # demuxer-lavf-analyzeduration is in seconds for mpv.
    # Small demuxer cache + readahead smooths bursty TCP; osc=no avoids play/pause flicker on untimed pipe.
    cmd: list[str] = [
        exe,
        "--no-terminal",
        "--msg-level=all=error",
        "--title=MannyDisplay MDSP",
        "--geometry=+120+120",
        "--force-window=yes",
        "--no-audio",
        "--demuxer-lavf-format=h264",
        "--demuxer-lavf-probesize=2097152",
        "--demuxer-lavf-analyzeduration=0.8",
        "--cache=yes",
        "--demuxer-max-bytes=48MiB",
        "--demuxer-readahead-secs=1.0",
        "--untimed",
        "--video-sync=display-resample",
        "--interpolation=no",
        "--framedrop=no",
        "--hwdec=auto",
    ]
    cmd.append("--osc=yes" if show_osc else "--osc=no")
    cmd.append("-")
    return cmd


def _resolve_play_backend(
    player: str, ffplay_path: Optional[str], mpv_path: Optional[str]
) -> Optional[tuple[str, str]]:
    """Return (backend_name, executable_path) or None on failure."""
    if player == "auto":
        m = mpv_path or shutil.which("mpv")
        if m:
            return ("mpv", m)
        f = ffplay_path or shutil.which("ffplay")
        if f:
            return ("ffplay", f)
        print(
            "Neither mpv nor ffplay found. For smoothest playback: brew install mpv\n"
            "Or: brew install ffmpeg (ffplay). Use --player ffplay --ffplay /path/to/ffplay",
            file=sys.stderr,
        )
        return None
    if player == "mpv":
        m = mpv_path or shutil.which("mpv")
        if not m:
            print("mpv not found (brew install mpv) or pass --mpv PATH", file=sys.stderr)
            return None
        return ("mpv", m)
    if player == "ffplay":
        f = ffplay_path or shutil.which("ffplay")
        if not f:
            print("ffplay not found (brew install ffmpeg) or pass --ffplay PATH", file=sys.stderr)
            return None
        return ("ffplay", f)
    print(f"unknown --player {player!r}", file=sys.stderr)
    return None


def run_play_client(
    host: str,
    port: int,
    player: str,
    ffplay_exe: Optional[str],
    mpv_exe: Optional[str],
    duration: Optional[float],
    verbose: bool,
    stats_interval: float,
    play_buffer_bytes: int,
    play_buffer_max_wait: float,
    show_mpv_osc: bool,
) -> int:
    """
    Connect to MDSP TCP, answer ping, convert 0x01+0x02 to Annex B, pipe to mpv or ffplay.
    """
    resolved = _resolve_play_backend(player, ffplay_exe, mpv_exe)
    if not resolved:
        return 1
    backend, exe = resolved
    cmd = (
        _mpv_cmd(exe, show_osc=show_mpv_osc)
        if backend == "mpv"
        else _ffplay_cmd(exe)
    )

    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    try:
        sock.connect((host, port))
    except OSError as e:
        print(f"connect failed: {e}", file=sys.stderr)
        return 1

    try:
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stderr=None)
    except OSError as e:
        print(f"failed to start {backend}: {e}", file=sys.stderr)
        sock.close()
        return 1

    assert proc.stdin is not None
    es_q: Queue[Optional[bytes]] = Queue(maxsize=512)
    stop = threading.Event()
    counts_lock = threading.Lock()
    counts: dict[int, int] = defaultdict(int)
    bytes_lock = threading.Lock()
    bytes_to_player = 0
    t0 = time.monotonic()
    deadline = (t0 + duration) if duration is not None else None

    def reader() -> None:
        parser = PacketParser()
        try:
            while not stop.is_set():
                if deadline is not None and time.monotonic() >= deadline:
                    break
                if deadline is None:
                    sock.settimeout(0.5)
                else:
                    sock.settimeout(max(0.05, deadline - time.monotonic()))
                try:
                    chunk = sock.recv(65536)
                except socket.timeout:
                    continue
                except OSError:
                    break
                if not chunk:
                    break
                batch_es = bytearray()
                for version, type_, payload in parser.append(chunk):
                    with counts_lock:
                        counts[type_] += 1
                    if type_ == 0x11:
                        try:
                            sock.sendall(build_packet(version, 0x12))
                        except OSError:
                            stop.set()
                            break
                        if verbose:
                            print(f"PING -> PONG (version={version})", file=sys.stderr)
                    elif type_ == 0x01:
                        annex = codec_config_to_annex_b(payload)
                        if annex:
                            batch_es.extend(annex)
                        else:
                            print(
                                "warning: CODEC_CONFIG (0x01) could not be converted to Annex B; "
                                "ffplay may stay black until a keyframe",
                                file=sys.stderr,
                            )
                    elif type_ == 0x02:
                        batch_es.extend(payload)
                    elif verbose:
                        name = TYPE_NAMES.get(type_, f"0x{type_:02x}")
                        print(f"{name} payload={len(payload)} B", file=sys.stderr)
                if batch_es:
                    es_q.put(bytes(batch_es))
        finally:
            es_q.put(None)
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

    def writer() -> None:
        nonlocal bytes_to_player
        pending = bytearray()
        first_arrival: Optional[float] = None
        started = False
        threshold = max(0, play_buffer_bytes)
        max_wait = max(0.0, play_buffer_max_wait)

        def flush_pending() -> None:
            nonlocal pending, bytes_to_player
            if not pending:
                return
            blob = bytes(pending)
            pending.clear()
            proc.stdin.write(blob)
            proc.stdin.flush()
            with bytes_lock:
                bytes_to_player += len(blob)

        try:
            while True:
                timeout: Optional[float] = None
                if not started and threshold > 0 and first_arrival is not None:
                    if len(pending) < threshold:
                        elapsed = time.monotonic() - first_arrival
                        if elapsed < max_wait:
                            timeout = min(0.1, max_wait - elapsed)

                try:
                    if timeout is None:
                        item = es_q.get()
                    else:
                        item = es_q.get(timeout=timeout)
                except Empty:
                    if (
                        not started
                        and threshold > 0
                        and first_arrival is not None
                        and time.monotonic() - first_arrival >= max_wait
                        and pending
                    ):
                        flush_pending()
                        started = True
                    continue

                if item is None:
                    if pending:
                        flush_pending()
                    break

                if not started and threshold > 0:
                    if first_arrival is None:
                        first_arrival = time.monotonic()
                    pending.extend(item)
                    if len(pending) >= threshold:
                        flush_pending()
                        started = True
                    continue

                if not started and threshold == 0:
                    started = True

                proc.stdin.write(item)
                proc.stdin.flush()
                with bytes_lock:
                    bytes_to_player += len(item)
        except BrokenPipeError:
            print(f"{backend} closed stdin (player exited)", file=sys.stderr)
        finally:
            try:
                proc.stdin.close()
            except BrokenPipeError:
                pass

    print(f"connected to {host}:{port}; piping H.264 to {backend} ({exe})", file=sys.stderr)
    if play_buffer_bytes > 0:
        print(
            f"prebuffer: hold up to {play_buffer_bytes} B or {play_buffer_max_wait}s before piping "
            "(use --play-buffer-bytes 0 to send immediately)",
            file=sys.stderr,
        )
    if backend == "mpv":
        print(
            "tip: mpv uses a small demuxer cache + display-resample; OSC is off by default "
            "(use --mpv-osc if you want the controller). Window title: MannyDisplay MDSP",
            file=sys.stderr,
        )
    else:
        print(
            "tip: ffplay window title “MannyDisplay MDSP”. "
            'libav may print “co located POCs unavailable”; that is usually normal.',
            file=sys.stderr,
        )
    rt = threading.Thread(target=reader, name="mdsp-reader", daemon=True)
    wt = threading.Thread(target=writer, name="mdsp-writer", daemon=True)
    rt.start()
    wt.start()

    last_stat = t0
    try:
        while rt.is_alive():
            rt.join(timeout=0.5)
            now = time.monotonic()
            if not verbose and now - last_stat >= stats_interval:
                with counts_lock:
                    cc = counts[0x01]
                    vf = counts[0x02]
                with bytes_lock:
                    b = bytes_to_player
                print(
                    f"  … 0x01={cc} 0x02={vf}  → {backend} {b / 1e6:.2f} MB",
                    file=sys.stderr,
                    flush=True,
                )
                if vf == 0 and now - t0 > 4.0:
                    print(
                        "  … still no VIDEO_FRAME packets — start streaming on the Mac "
                        "and ensure this client is counted as connected.",
                        file=sys.stderr,
                        flush=True,
                    )
                last_stat = now
    except KeyboardInterrupt:
        stop.set()
        try:
            sock.close()
        except OSError:
            pass
    finally:
        stop.set()
        try:
            sock.close()
        except OSError:
            pass
        rt.join(timeout=3.0)
        wt.join(timeout=5.0)
        proc.wait(timeout=3)

    elapsed = time.monotonic() - t0
    with bytes_lock:
        btot = bytes_to_player
    print(f"--- play session {elapsed:.1f}s ---", file=sys.stderr)
    print(f"  bytes piped to player: {btot}", file=sys.stderr)
    for t in sorted(counts.keys()):
        name = TYPE_NAMES.get(t, f"0x{t:02x}")
        print(f"  {name}: {counts[t]}", file=sys.stderr)
    return 0


def main() -> None:
    ap = argparse.ArgumentParser(description="Connect to MDSP TCP stream and verify framing.")
    ap.add_argument("host", help="server hostname or IP")
    ap.add_argument("port", type=int, help="TCP port")
    ap.add_argument(
        "--play",
        action="store_true",
        help="decode video: strips MDSP, pipes Annex B (default player: mpv if installed, else ffplay)",
    )
    ap.add_argument(
        "--player",
        choices=("auto", "mpv", "ffplay"),
        default="auto",
        help="video player: auto prefers mpv (smoothest), else ffplay (default: auto)",
    )
    ap.add_argument(
        "--ffplay",
        metavar="PATH",
        help="path to ffplay (when using --player ffplay or auto fallback)",
    )
    ap.add_argument(
        "--mpv",
        metavar="PATH",
        dest="mpv",
        help="path to mpv (when using --player mpv or auto)",
    )
    ap.add_argument("-v", "--verbose", action="store_true", help="log every packet")
    ap.add_argument(
        "-d",
        "--duration",
        type=float,
        metavar="SEC",
        help="stop after SEC seconds (default: run until EOF/Ctrl+C)",
    )
    ap.add_argument(
        "--stats-interval",
        type=float,
        default=1.0,
        metavar="SEC",
        help="seconds between summary lines when not verbose (default: 1)",
    )
    ap.add_argument(
        "--play-buffer-bytes",
        type=int,
        default=512 * 1024,
        metavar="N",
        help="with --play: accumulate at least N bytes of elementary stream before writing to the "
        "player (smoother startup; default: 524288). Use 0 to disable.",
    )
    ap.add_argument(
        "--play-buffer-max-wait",
        type=float,
        default=2.0,
        metavar="SEC",
        help="with --play: if the buffer is still below --play-buffer-bytes after SEC seconds from "
        "first byte, start playback anyway (default: 2)",
    )
    ap.add_argument(
        "--mpv-osc",
        action="store_true",
        help="with --play: enable mpv on-screen controller (default: off; OSC play/pause often "
        "flickers on untimed pipe streams)",
    )
    args = ap.parse_args()
    try:
        if args.play:
            raise SystemExit(
                run_play_client(
                    args.host,
                    args.port,
                    args.player,
                    args.ffplay,
                    args.mpv,
                    args.duration,
                    args.verbose,
                    args.stats_interval,
                    args.play_buffer_bytes,
                    args.play_buffer_max_wait,
                    args.mpv_osc,
                )
            )
        raise SystemExit(
            run_client(
                args.host,
                args.port,
                args.verbose,
                args.duration,
                args.stats_interval,
            )
        )
    except KeyboardInterrupt:
        print("\ninterrupted", file=sys.stderr)
        raise SystemExit(130)


if __name__ == "__main__":
    main()
