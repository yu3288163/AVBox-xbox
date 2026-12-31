#!/usr/bin/env python3
"""生成 Y-BOX 的 legacy launcher 位图（纯 Python 写 PNG，再交给 ffmpeg 转 webp）。

不依赖 PIL / ImageMagick：自己做 4x 超采样抗锯齿 + zlib PNG 编码。
"""
import os
import struct
import subprocess
import sys
import zlib

FFMPEG = r"E:\Program Files\ffmpeg\bin\ffmpeg.exe"
OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "icon_out")

# viewport 1024 下的 Y 字形与播放三角
Y_PATH = [
    (296, 288), (424, 288), (512, 412), (600, 288), (728, 288),
    (588, 486), (588, 736), (436, 736), (436, 486),
]
TRI_PATH = [(630, 596), (630, 730), (740, 663)]

BG_TOP = (0x12, 0x3A, 0x8C)
BG_MID = (0x0A, 0x63, 0xD6)
BG_BOT = (0x0A, 0x75, 0xF0)
FG_Y = (0xFF, 0xFF, 0xFF)
FG_TRI = (0x02, 0xF8, 0xE1)

SS = 4  # 超采样倍数


def point_in_poly(x, y, poly):
    inside = False
    n = len(poly)
    j = n - 1
    for i in range(n):
        xi, yi = poly[i]
        xj, yj = poly[j]
        if (yi > y) != (yj > y):
            t = (y - yi) / (yj - yi)
            if x < xi + t * (xj - xi):
                inside = not inside
        j = i
    return inside


def in_rounded_rect(x, y, n, radius):
    if x < 0 or y < 0 or x >= n or y >= n:
        return False
    r = radius
    cx = min(max(x, r), n - 1 - r)
    cy = min(max(y, r), n - 1 - r)
    dx = x - cx
    dy = y - cy
    return dx * dx + dy * dy <= r * r


def in_circle(x, y, n):
    cx = cy = (n - 1) / 2.0
    r = n / 2.0
    dx = x - cx
    dy = y - cy
    return dx * dx + dy * dy <= r * r


def bg_color(t):
    """t: 0 顶部 -> 1 底部"""
    if t < 0.5:
        k = t / 0.5
        a, b = BG_TOP, BG_MID
    else:
        k = (t - 0.5) / 0.5
        a, b = BG_MID, BG_BOT
    return tuple(int(round(a[i] + (b[i] - a[i]) * k)) for i in range(3))


def render(n, round_shape, content_scale):
    """返回 RGBA bytearray（n x n）"""
    big = n * SS
    radius = int(big * 0.22)
    # 前景：viewport 1024 -> big 像素
    scale = big * content_scale / 1024.0
    off = big / 2.0
    # viewport 中心 (512,512) 对齐到画布中心，再按 scale 缩放
    y_poly = [((x - 512) * scale + off, (y - 512) * scale + off) for x, y in Y_PATH]
    t_poly = [((x - 512) * scale + off, (y - 512) * scale + off) for x, y in TRI_PATH]

    # 先在 big 分辨率上算 alpha 覆盖
    cov_y = bytearray(big * big)
    cov_t = bytearray(big * big)
    shape = bytearray(big * big)
    for py in range(big):
        row = py * big
        for px in range(big):
            if round_shape:
                if in_circle(px, py, big):
                    shape[row + px] = 1
            else:
                if in_rounded_rect(px, py, big, radius):
                    shape[row + px] = 1
            if shape[row + px]:
                if point_in_poly(px, py, y_poly):
                    cov_y[row + px] = 1
                elif point_in_poly(px, py, t_poly):
                    cov_t[row + px] = 1

    out = bytearray(n * n * 4)
    for y in range(n):
        for x in range(n):
            sr = sg = sb = sa = 0
            for sy in range(SS):
                base = (y * SS + sy) * big
                for sx in range(SS):
                    idx = base + x * SS + sx
                    if not shape[idx]:
                        continue
                    sr_sg_sb = bg_color((y * SS + sy) / float(big - 1))
                    r, g, b = sr_sg_sb
                    if cov_y[idx]:
                        r, g, b = FG_Y
                    elif cov_t[idx]:
                        r, g, b = FG_TRI
                    sr += r
                    sg += g
                    sb += b
                    sa += 255
            total = SS * SS
            o = (y * n + x) * 4
            if sa == 0:
                out[o] = out[o + 1] = out[o + 2] = out[o + 3] = 0
            else:
                out[o] = sr // total
                out[o + 1] = sg // total
                out[o + 2] = sb // total
                out[o + 3] = sa // total
    return out


def png_bytes(n, rgba):
    raw = bytearray()
    stride = n * 4
    for y in range(n):
        raw.append(0)
        raw += rgba[y * stride:(y + 1) * stride]

    def chunk(tag, data):
        return (struct.pack(">I", len(data)) + tag + data
                + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))

    header = struct.pack(">IIBBBBB", n, n, 8, 6, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", header)
            + chunk(b"IDAT", zlib.compress(bytes(raw), 9))
            + chunk(b"IEND", b""))


DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    res_root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res")
    res_root = os.path.abspath(res_root)
    for dens, size in DENSITIES.items():
        for name, is_round, scale in (("ic_launcher", False, 1.44), ("ic_launcher_round", True, 1.30)):
            rgba = render(size, is_round, scale)
            png = os.path.join(OUT_DIR, "%s_%s.png" % (name, dens))
            with open(png, "wb") as f:
                f.write(png_bytes(size, rgba))
            webp = os.path.join(res_root, "mipmap-%s" % dens, name + ".webp")
            cmd = [FFMPEG, "-y", "-loglevel", "error", "-i", png,
                   "-c:v", "libwebp", "-quality", "94", "-compression_level", "6", webp]
            subprocess.run(cmd, check=True)
            print("%-22s -> %s (%d bytes)" % (os.path.basename(png), webp, os.path.getsize(webp)))


if __name__ == "__main__":
    sys.exit(main())
