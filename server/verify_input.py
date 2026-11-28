#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
验证鼠标注入链路是否通：只移动光标，不点击、不按键。
先记录原始位置 -> 通过协议把光标移到屏幕另一角 -> 读回位置 -> 移回原处。

    python verify_input.py            # 镜像模式（主屏 1920x1080）
    python verify_input.py extended   # 第二屏模式（虚拟屏 800x480 @ 1920,0）
"""

import ctypes
import json
import socket
import struct
import sys
import time

HOST, PORT = "127.0.0.1", 8765

MODE = sys.argv[1] if len(sys.argv) > 1 else "mirror"
# 目标显示器的左上角和尺寸，用来把归一化坐标换算回像素做校验
SRC = {"mirror": (0, 0, 1920, 1080), "extended": (1920, 0, 800, 480)}[MODE]


class POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


def cursor_pos():
    p = POINT()
    ctypes.windll.user32.GetCursorPos(ctypes.byref(p))
    return p.x, p.y


def send_json(sock, obj):
    body = json.dumps(obj).encode("utf-8")
    sock.sendall(struct.pack(">BI", 0x02, len(body)) + body)


def main():
    before = cursor_pos()
    print("模式          : %s   目标区 %s" % (MODE, SRC))
    print("起始光标位置 : %s" % (before,))

    sock = socket.create_connection((HOST, PORT), timeout=5)
    send_json(sock, {"t": "hello", "name": "verify", "ver": "1.0",
                     "mode": MODE, "vw": 800, "vh": 480,
                     "quality": 30, "fps": 2})

    time.sleep(0.8)
    send_json(sock, {"t": "mouse", "a": "move", "b": "left", "x": 0.05, "y": 0.05})
    time.sleep(0.6)
    moved = cursor_pos()
    expect1 = (int(SRC[0] + 0.05 * SRC[2]), int(SRC[1] + 0.05 * SRC[3]))
    print("注入 (0.05,0.05)后 : %s   期望 %s" % (moved, expect1))

    send_json(sock, {"t": "mouse", "a": "move", "b": "left", "x": 0.9, "y": 0.9})
    time.sleep(0.6)
    moved2 = cursor_pos()
    expect2 = (int(SRC[0] + 0.9 * SRC[2]), int(SRC[1] + 0.9 * SRC[3]))
    print("注入 (0.9,0.9)后  : %s   期望 %s" % (moved2, expect2))

    # 移回原处
    send_json(sock, {"t": "mouse", "a": "move", "b": "left",
                     "x": (before[0] - SRC[0]) / SRC[2],
                     "y": (before[1] - SRC[1]) / SRC[3]})
    time.sleep(0.4)
    restored = cursor_pos()
    print("已移回            : %s" % (restored,))
    sock.close()

    ok = (abs(moved[0] - expect1[0]) <= 2 and abs(moved[1] - expect1[1]) <= 2
          and abs(moved2[0] - expect2[0]) <= 2 and abs(moved2[1] - expect2[1]) <= 2)
    print()
    print("结果：%s" % ("%s 模式下坐标映射精确" % MODE if ok
                     else "坐标对不上，映射有问题"))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
