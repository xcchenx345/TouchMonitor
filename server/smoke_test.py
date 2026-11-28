#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
端到端冒烟测试：起一个服务端，用模拟的安卓客户端把协议走一遍。

只做握手 / 收帧 / ping / 模式切换，不注入任何鼠标键盘事件——
否则会真的动到你的鼠标。

    python smoke_test.py
"""

import io
import json
import socket
import struct
import subprocess
import sys
import time

from PIL import Image

PORT = 18765
T_FRAME = 0x01
T_MSG = 0x02


def recvall(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def read_msg(sock, timeout=20.0):
    sock.settimeout(timeout)
    header = recvall(sock, 5)
    if header is None:
        return None, None
    typ, length = struct.unpack(">BI", header)
    return typ, recvall(sock, length)


def send_json(sock, obj):
    body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    sock.sendall(struct.pack(">BI", T_MSG, len(body)) + body)


def main():
    proc = subprocess.Popen(
        [sys.executable, "server.py", "--port", str(PORT), "--display", "display:1"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        encoding="utf-8", errors="replace")
    time.sleep(2.0)

    sock = None
    try:
        sock = socket.create_connection(("127.0.0.1", PORT), timeout=10)
        send_json(sock, {
            "t": "hello", "name": "smoke", "ver": "1.0",
            "mode": "mirror", "fit": "fit", "quality": 70, "fps": 20,
            "vw": 800, "vh": 480,
        })

        welcome = None
        frames = []
        deadline = time.time() + 25
        while time.time() < deadline and (welcome is None or len(frames) < 3):
            typ, payload = read_msg(sock, timeout=20)
            if typ is None:
                break
            if typ == T_MSG:
                obj = json.loads(payload.decode("utf-8"))
                print("  <- msg %-8s %s" % (obj.get("t"),
                                            json.dumps(obj, ensure_ascii=False)[:140]))
                if obj.get("t") == "welcome":
                    welcome = obj
            elif typ == T_FRAME:
                frames.append(payload)

        assert welcome is not None, "没收到 welcome"
        assert welcome.get("displays"), "welcome 里没有显示器列表"
        assert len(frames) >= 1, "没收到任何视频帧"

        img = Image.open(io.BytesIO(frames[0]))
        print("  首帧: %s  %d 字节" % (img.size, len(frames[0])))
        assert img.format == "JPEG", "首帧不是 JPEG"
        assert img.size[0] <= 800 and img.size[1] <= 480, "帧尺寸超出视图"

        # ping/pong
        send_json(sock, {"t": "ping", "ts": 12345})
        got_pong = False
        for _ in range(12):
            typ, payload = read_msg(sock, timeout=8)
            if typ == T_MSG:
                obj = json.loads(payload.decode("utf-8"))
                if obj.get("t") == "pong":
                    print("  <- pong ts=%s" % obj.get("ts"))
                    got_pong = True
                    break
        assert got_pong, "没收到 pong"

        # 切到第二屏模式。本机只有一块显示器，应该收到「未找到显示器」的提示。
        send_json(sock, {"t": "config", "mode": "extended"})
        got_hint = False
        for _ in range(12):
            typ, payload = read_msg(sock, timeout=8)
            if typ == T_MSG:
                obj = json.loads(payload.decode("utf-8"))
                print("  <- msg %-8s %s" % (obj.get("t"),
                                            json.dumps(obj, ensure_ascii=False)[:140]))
                if obj.get("t") in ("error", "info"):
                    got_hint = True
                    break
        assert got_hint, "切模式后服务端没有反馈"

        # 改画质/帧率，确认 config 生效（切回镜像后还能继续出帧）
        send_json(sock, {"t": "config", "mode": "mirror", "quality": 40, "fps": 8})
        frames2 = 0
        for _ in range(30):
            typ, payload = read_msg(sock, timeout=8)
            if typ == T_FRAME:
                frames2 += 1
                if frames2 >= 2:
                    break
        assert frames2 >= 2, "改配置后不再出帧"

        print("\n全部通过：握手 / 收帧 / ping / 模式切换 / 配置热更新 都正常")
        return 0
    finally:
        try:
            sock.close()
        except Exception:
            pass
        proc.terminate()
        try:
            out = proc.communicate(timeout=5)[0]
        except Exception:
            proc.kill()
            out = ""
        if out:
            print("\n--- 服务端日志 ---")
            print(out.strip())


if __name__ == "__main__":
    raise SystemExit(main())
