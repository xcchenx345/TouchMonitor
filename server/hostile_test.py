#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
恶意输入测试：故意发会让 PIL / 逻辑抛异常的参数，确认服务端扛得住。
旧版实现里这些值会把抓帧线程整个杀掉（表现为画面冻结但鼠标仍可用）。

    python hostile_test.py
"""

import json
import socket
import struct
import subprocess
import sys
import time

PORT = 18767


def recvall(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def send_json(sock, obj):
    body = json.dumps(obj).encode("utf-8")
    sock.sendall(struct.pack(">BI", 0x02, len(body)) + body)


def read_until(sock, want_types, budget=12.0):
    """读消息直到收到指定类型之一，或超时。返回 (类型, 对象)。"""
    end = time.time() + budget
    while time.time() < end:
        sock.settimeout(max(0.5, end - time.time()))
        try:
            header = recvall(sock, 5)
        except socket.timeout:
            break
        if header is None:
            return None, None
        typ, length = struct.unpack(">BI", header)
        payload = recvall(sock, length)
        if payload is None:
            return None, None
        if typ == 0x01:
            if "frame" in want_types:
                return "frame", {"bytes": len(payload)}
        else:
            obj = json.loads(payload.decode("utf-8"))
            if obj.get("t") in want_types:
                return obj.get("t"), obj
    return None, None


def main():
    proc = subprocess.Popen(
        [sys.executable, "server.py", "--port", str(PORT), "--display", "display:1"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        encoding="utf-8", errors="replace")
    time.sleep(2.0)

    cases = [
        ("quality 越界 200", {"t": "hello", "quality": 200, "fps": 20, "vw": 800, "vh": 480}),
        ("quality 为负", {"t": "hello", "quality": -5, "fps": 20, "vw": 800, "vh": 480}),
        ("vw/vh 为 0", {"t": "hello", "quality": 70, "fps": 20, "vw": 0, "vh": 0}),
        ("vw/vh 超大", {"t": "hello", "quality": 70, "fps": 20, "vw": 999999, "vh": 999999}),
        ("fps 为 0", {"t": "hello", "quality": 70, "fps": 0, "vw": 800, "vh": 480}),
        ("非数字字符串", {"t": "hello", "quality": "abc", "fps": None, "vw": "", "vh": "x"}),
    ]

    passed = 0
    try:
        for name, hello in cases:
            sock = socket.create_connection(("127.0.0.1", PORT), timeout=10)
            sock.settimeout(15.0)
            body = json.dumps(hello).encode("utf-8")
            sock.sendall(struct.pack(">BI", 0x02, len(body)) + body)

            t, _ = read_until(sock, {"frame", "error", "welcome"})
            # 关键：不管参数多离谱，都要还能出帧（或者明确报错但不断线）
            t2, obj = read_until(sock, {"frame"}, budget=10.0)
            ok = (t2 == "frame")
            if ok:
                passed += 1
                print("  PASS  %-18s -> 仍能出帧" % name)
            else:
                print("  FAIL  %-18s -> 收不到帧（t=%s）" % (name, t))
            sock.close()
            time.sleep(0.4)

        # 再来一发畸形 JSON / 超长长度头，确认读线程也不崩
        sock = socket.create_connection(("127.0.0.1", PORT), timeout=10)
        sock.settimeout(8.0)
        sock.sendall(b"{ not json at all")
        sock.close()
        time.sleep(0.3)

        # 断掉客户端后服务端应仍可接受新连接
        sock = socket.create_connection(("127.0.0.1", PORT), timeout=10)
        sock.settimeout(15.0)
        body = json.dumps({"t": "hello", "quality": 70, "fps": 10,
                           "vw": 800, "vh": 480}).encode("utf-8")
        sock.sendall(struct.pack(">BI", 0x02, len(body)) + body)
        t2, _ = read_until(sock, {"frame"}, budget=10.0)
        if t2 == "frame":
            passed += 1
            print("  PASS  畸形输入后重连   -> 仍能出帧")
        else:
            print("  FAIL  畸形输入后重连   -> 收不到帧")
        sock.close()

        print()
        total = len(cases) + 1
        print("结果：%d/%d 通过" % (passed, total))
        return 0 if passed == total else 1
    finally:
        proc.terminate()
        try:
            out = proc.communicate(timeout=5)[0]
        except Exception:
            proc.kill()
            out = ""
        crash = [ln for ln in (out or "").splitlines() if "Traceback" in ln or "抓帧异常" in ln]
        if crash:
            print("\n--- 服务端异常日志 ---")
            for ln in crash[-12:]:
                print(ln)


if __name__ == "__main__":
    raise SystemExit(main())
