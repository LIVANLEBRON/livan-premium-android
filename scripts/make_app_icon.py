#!/usr/bin/env python3
"""Generates a sleek dark-neon PNG launcher icon for AuraWave Music APK."""
import math
import os
import struct
import zlib


def write_png(path: str, width: int, height: int, rgba: bytes) -> None:
    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack("!I", len(data)) + tag + data + struct.pack("!I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)
        raw.extend(rgba[y * stride : (y + 1) * stride])

    ihdr = struct.pack("!IIBBBBB", width, height, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 6)) + chunk(b"IEND", b"")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)


def render_icon(size: int) -> bytes:
    buf = bytearray(size * size * 4)
    cx = size * 0.5
    cy = size * 0.5
    for y in range(size):
        for x in range(size):
            nx = (x - cx) / size
            ny = (y - cy) / size
            d = math.hypot(nx, ny)

            # Deep obsidian-violet gradient
            t = min(1.0, d / 0.72)
            r = int(28 * (1 - t) + 9 * t)
            g = int(14 * (1 - t) + 8 * t)
            b = int(46 * (1 - t) + 14 * t)

            # Luminous outer soundwave ring
            if 0.30 <= d <= 0.42:
                ring = 1.0 - abs(d - 0.36) / 0.06
                r = min(255, int(r + 220 * ring))
                g = min(255, int(g + 95 * ring))
                b = min(255, int(b + 240 * ring))

            # Equalizer bars inside circle
            bars = [(-0.18, 0.14), (-0.09, 0.24), (0.0, 0.31), (0.09, 0.22), (0.18, 0.15)]
            for bx, bh in bars:
                if abs(nx - bx) <= 0.028 and abs(ny) <= bh * 0.65:
                    grad_y = (ny + 0.22) / 0.44
                    r = int(253 * (1 - grad_y) + 168 * grad_y)
                    g = int(186 * (1 - grad_y) + 85 * grad_y)
                    b = int(116 * (1 - grad_y) + 247 * grad_y)

            idx = (y * size + x) * 4
            buf[idx] = max(0, min(255, r))
            buf[idx + 1] = max(0, min(255, g))
            buf[idx + 2] = max(0, min(255, b))
            buf[idx + 3] = 255
    return bytes(buf)


if __name__ == "__main__":
    base = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    for folder, sz in [("mipmap-hdpi", 72), ("mipmap-xhdpi", 96), ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]:
        out = os.path.join(base, "android", "res", folder, "ic_launcher.png")
        write_png(out, sz, sz, render_icon(sz))
    print("Icons generated successfully.")
