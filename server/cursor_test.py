#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
验证鼠标指针抓取：取出位置 + 指针位图，并存成 PNG 便于肉眼检查。

    python cursor_test.py
"""

import ctypes
import sys

import cursor as cursor_mod


def set_cursor_pos(x, y):
    ctypes.windll.user32.SetCursorPos(x, y)


def main():
    rect = {"left": 0, "top": 0, "width": 1920, "height": 1080}

    w = cursor_mod.CursorWatcher()

    for label, (x, y) in [
        ("主屏中心", (960, 540)),
        ("主屏左上", (120, 120)),
        ("主屏右下", (1800, 980)),
    ]:
        set_cursor_pos(x, y)
        st = w.poll(rect)
        if st is None:
            print("  %-10s GetCursorInfo 失败" % label)
            return 1
        img = st.get("image")
        if img:
            iw, ih, hx, hy, png = img
            print("  %-10s pos=(%.3f,%.3f) visible=%s  指针 %dx%d 热点(%d,%d) PNG %d 字节"
                  % (label, st["x"], st["y"], st["visible"], iw, ih, hx, hy, len(png)))
            if label == "主屏中心":
                open(r"C:\Users\abc15\TouchMonitor\shot-cursorimg.png", "wb").write(png)
                print("             已存 shot-cursorimg.png")
        else:
            print("  %-10s pos=(%.3f,%.3f) visible=%s  无指针位图（会走客户端兜底箭头）"
                  % (label, st["x"], st["y"], st["visible"]))

    # 变化检测：位置不动时 changed 应为 False
    st1 = w.poll(rect)
    st2 = w.poll(rect)
    print("  重复轮询 changed: %s -> %s（应为 False）" % (st1["changed"], st2["changed"]))

    # 移出抓取区域 -> visible 应为 False
    set_cursor_pos(2500, 240)   # 在虚拟第二屏上
    st3 = w.poll(rect)
    print("  移出区域后 visible=%s（应为 False）" % st3["visible"])

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
