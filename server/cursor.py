#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
读取 Windows 当前鼠标指针的位置和图标位图。

为什么要单独做：mss 走 GDI BitBlt 抓屏，**抓进来的帧里没有鼠标指针**，
远程端就成了盲操。这里把指针单独取出来，让客户端叠在画面上画。

只在指针形状变化（hCursor 变了）时才重新导出 PNG，位置则每次轮询都可取。
"""

import base64
import ctypes
import io
from ctypes import wintypes

user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32

CURSOR_SHOWING = 0x00000001
BI_RGB = 0


class POINT(ctypes.Structure):
    _fields_ = [("x", wintypes.LONG), ("y", wintypes.LONG)]


class CURSORINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.DWORD),
        ("flags", wintypes.DWORD),
        ("hCursor", wintypes.HANDLE),
        ("ptScreenPos", POINT),
    ]


class ICONINFO(ctypes.Structure):
    _fields_ = [
        ("fIcon", wintypes.BOOL),
        ("xHotspot", wintypes.DWORD),
        ("yHotspot", wintypes.DWORD),
        ("hbmMask", wintypes.HANDLE),
        ("hbmColor", wintypes.HANDLE),
    ]


class BITMAP(ctypes.Structure):
    _fields_ = [
        ("bmType", ctypes.c_long),
        ("bmWidth", ctypes.c_long),
        ("bmHeight", ctypes.c_long),
        ("bmWidthBytes", ctypes.c_long),
        ("bmPlanes", ctypes.c_ushort),
        ("bmBitsPixel", ctypes.c_ushort),
        ("bmBits", ctypes.c_void_p),
    ]


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wintypes.DWORD),
        ("biWidth", wintypes.LONG),
        ("biHeight", wintypes.LONG),
        ("biPlanes", wintypes.WORD),
        ("biBitCount", wintypes.WORD),
        ("biCompression", wintypes.DWORD),
        ("biSizeImage", wintypes.DWORD),
        ("biXPelsPerMeter", wintypes.LONG),
        ("biYPelsPerMeter", wintypes.LONG),
        ("biClrUsed", wintypes.DWORD),
        ("biClrImportant", wintypes.DWORD),
    ]


class BITMAPINFO(ctypes.Structure):
    _fields_ = [("bmiHeader", BITMAPINFOHEADER), ("bmiColors", wintypes.DWORD * 3)]


def _read_dib(hbm):
    """把 HBITMAP 读成 (BGRA bytes, width, height)，top-down。"""
    bmp = BITMAP()
    if gdi32.GetObjectW(hbm, ctypes.sizeof(BITMAP), ctypes.byref(bmp)) == 0:
        return None
    w, h = int(bmp.bmWidth), int(bmp.bmHeight)
    if w <= 0 or h <= 0 or w > 512 or h > 512:
        return None

    bmi = BITMAPINFO()
    bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
    bmi.bmiHeader.biWidth = w
    bmi.bmiHeader.biHeight = -h          # 负数 = top-down，省得再翻转
    bmi.bmiHeader.biPlanes = 1
    bmi.bmiHeader.biBitCount = 32
    bmi.bmiHeader.biCompression = BI_RGB

    buf = ctypes.create_string_buffer(w * h * 4)
    hdc = user32.GetDC(None)
    try:
        got = gdi32.GetDIBits(hdc, hbm, 0, h, buf, ctypes.byref(bmi), 0)
    finally:
        user32.ReleaseDC(None, hdc)
    if got != h:
        return None
    return bytes(buf), w, h


def _read_mask(hbm):
    """把 1bpp 的 AND 掩码读成 w*h 的 0/1 列表（1 = 透明）。"""
    bmp = BITMAP()
    if gdi32.GetObjectW(hbm, ctypes.sizeof(BITMAP), ctypes.byref(bmp)) == 0:
        return None
    w, h = int(bmp.bmWidth), int(bmp.bmHeight)
    if w <= 0 or h <= 0 or w > 512 or h > 512:
        return None

    bmi = BITMAPINFO()
    bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
    bmi.bmiHeader.biWidth = w
    bmi.bmiHeader.biHeight = -h
    bmi.bmiHeader.biPlanes = 1
    bmi.bmiHeader.biBitCount = 1
    bmi.bmiHeader.biCompression = BI_RGB

    stride = ((w + 31) // 32) * 4
    buf = ctypes.create_string_buffer(stride * h)
    hdc = user32.GetDC(None)
    try:
        got = gdi32.GetDIBits(hdc, hbm, 0, h, buf, ctypes.byref(bmi), 0)
    finally:
        user32.ReleaseDC(None, hdc)
    if got != h:
        return None

    raw = bytes(buf)
    out = []
    for y in range(h):
        row = raw[y * stride:(y + 1) * stride]
        for x in range(w):
            byte = row[x >> 3]
            bit = (byte >> (7 - (x & 7))) & 1
            out.append(bit)
    return out, w, h


def _to_png(info):
    """ICONINFO -> (width, height, hotx, hoty, png_bytes) 或 None。"""
    from PIL import Image

    hbm_color, hbm_mask = info.hbmColor, info.hbmMask
    img = None

    if hbm_color:
        d = _read_dib(hbm_color)
        if d:
            data, w, h = d
            img = Image.frombytes("RGBA", (w, h), data, "raw", "BGRA")
            # GDI 常见坑：32bpp DIB 的 alpha 通道全是 0，此时要靠 AND 掩码补
            alpha = img.getchannel("A")
            if alpha.getextrema() == (0, 0) and hbm_mask:
                m = _read_mask(hbm_mask)
                if m:
                    mask, mw, mh = m
                    if mw == w and mh == h:
                        px = img.load()
                        for y in range(h):
                            for x in range(w):
                                if mask[y * w + x]:
                                    px[x, y] = (0, 0, 0, 0)
            else:
                # 有真 alpha 就够了；个别像素全不透明也可以接受
                pass

    if img is None and hbm_mask:
        # 单色光标：掩码高度是 2h，上半 AND 下半 XOR
        m = _read_mask(hbm_mask)
        if m:
            mask, w, total = m
            if total % 2 == 0:
                h = total // 2
                img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
                px = img.load()
                for y in range(h):
                    for x in range(w):
                        and_bit = mask[y * w + x]
                        xor_bit = mask[(y + h) * w + x]
                        if and_bit == 0:
                            px[x, y] = (255, 255, 255, 255) if xor_bit else (0, 0, 0, 255)

    if img is None:
        return None

    # 丢掉纯透明的边距，顺便限制尺寸
    bbox = img.getbbox()
    if bbox is None:
        return None
    img = img.crop(bbox)
    if img.width > 256 or img.height > 256:
        img.thumbnail((256, 256))

    buf = io.BytesIO()
    img.save(buf, "PNG", optimize=False)
    # 热点是相对原图的，裁剪后要减掉偏移
    hx = int(info.xHotspot) - (bbox[0] if bbox else 0)
    hy = int(info.yHotspot) - (bbox[1] if bbox else 0)
    hx = max(0, min(img.width - 1, hx))
    hy = max(0, min(img.height - 1, hy))
    return img.width, img.height, hx, hy, buf.getvalue()


class CursorWatcher:
    """轮询当前指针；形状没变就复用缓存的 PNG。"""

    def __init__(self):
        self._png_cache_key = None
        self._png_cache = None     # (w, h, hx, hy, png)
        self._last_state = None    # (visible, nx, ny) 用于去重

    def poll(self, rect):
        """
        rect = {"left","top","width","height"} 抓取区域。
        返回 None（读不到）或 dict：
            visible, x, y           -> 归一化到抓取区域 0..1
            changed                 -> 相对上一次是否有变化
            image                   -> (w,h,hx,hy,png) 或 None，仅形状变化时非 None
        """
        ci = CURSORINFO()
        ci.cbSize = ctypes.sizeof(CURSORINFO)
        if not user32.GetCursorInfo(ctypes.byref(ci)):
            return None

        showing = bool(ci.flags & CURSOR_SHOWING)
        cx, cy = int(ci.ptScreenPos.x), int(ci.ptScreenPos.y)

        w = max(1, int(rect["width"]))
        h = max(1, int(rect["height"]))
        nx = (cx - rect["left"]) / float(w)
        ny = (cy - rect["top"]) / float(h)
        on_screen = (0.0 <= nx <= 1.0) and (0.0 <= ny <= 1.0)
        visible = showing and on_screen

        image = None
        image_key = None
        if visible:
            key = int(ci.hCursor or 0)
            if key != self._png_cache_key:
                self._png_cache_key = key
                self._png_cache = None
                info = ICONINFO()
                if user32.GetIconInfo(ci.hCursor, ctypes.byref(info)):
                    try:
                        self._png_cache = _to_png(info)
                    except Exception:
                        self._png_cache = None
                    finally:
                        if info.hbmColor:
                            gdi32.DeleteObject(info.hbmColor)
                        if info.hbmMask:
                            gdi32.DeleteObject(info.hbmMask)
            image = self._png_cache
            image_key = key

        state = (visible, round(nx, 5), round(ny, 5))
        changed = state != self._last_state
        self._last_state = state

        out = {
            "visible": visible,
            "x": nx,
            "y": ny,
            "changed": changed,
            "image": image,
            "image_key": image_key,
        }
        return out


def image_payload(image):
    """(w,h,hx,hy,png) -> 可直接塞进 JSON 的字段。"""
    if not image:
        return {}
    w, h, hx, hy, png = image
    return {
        "w": w, "h": h, "hx": hx, "hy": hy,
        "png": base64.b64encode(png).decode("ascii"),
    }
