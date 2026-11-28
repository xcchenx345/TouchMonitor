#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
浸泡测试：长时间盯着帧到达节奏，专门抓「画面突然停住但鼠标还活着」这个症状。

每收到一帧就记时间戳；只要出现超过 STALL 秒的空窗就判失败。
同时每隔几秒发一个 ping，确认输入通道还活着（正是用户描述的现象）。

    python soak_test.py [seconds]      # 默认 120 秒

不注入任何鼠标键盘事件。
"""

import json
import socket
import struct
import subprocess
import sys
import time

PORT = 18766
STALL = 5.0          # 超过 5 秒没新帧就算停滞
INPUT_PING_EVERY = 5.0


def recvall(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return buf


def main():
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 120.0
    print("浸泡 %.0f 秒，停滞阈值 %.1f 秒" % (seconds, STALL))

    proc = subprocess.Popen(
        [sys.executable, "server.py", "--port", str(PORT), "--display", "display:1"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        encoding="utf-8", errors="replace")
    time.sleep(2.0)

    sock = None
    frames = 0
    gaps = []
    pings = 0
    pongs = 0
    errors = []
    try:
        sock = socket.create_connection(("127.0.0.1", PORT), timeout=10)
        sock.settimeout(15.0)
        hello = json.dumps({
            "t": "hello", "name": "soak", "ver": "1.0", "mode": "mirror",
            "vw": 800, "vh": 480, "quality": 55, "fps": 20,
        }).encode("utf-8")
        sock.sendall(struct.pack(">BI", 0x02, len(hello)) + hello)

        start = time.time()
        last_frame = start
        last_ping = start
        while time.time() - start < seconds:
            now = time.time()

            if now - last_ping >= INPUT_PING_EVERY:
                body = json.dumps({"t": "ping", "ts": now}).encode("utf-8")
                sock.sendall(struct.pack(">BI", 0x02, len(body)) + body)
                last_ping = now
                pings += 1

            try:
                header = recvall(sock, 5)
            except socket.timeout:
                header = None
            if header is None:
                gaps.append(("连接断开或超时", time.time() - start))
                break

            typ, length = struct.unpack(">BI", header)
            payload = recvall(sock, length)
            if payload is None:
                gaps.append(("载荷读不全", time.time() - start))
                break

            if typ == 0x01:
                frames += 1
                gap = time.time() - last_frame
                if gap > STALL:
                    gaps.append(("停滞 %.2f 秒" % gap, time.time() - start))
                    print("  !! 第 %.0f 秒出现 %.2f 秒空窗" % (time.time() - start, gap))
                last_frame = time.time()
            else:
                obj = json.loads(payload.decode("utf-8"))
                t = obj.get("t")
                if t == "pong":
                    pongs += 1
                elif t == "error":
                    errors.append(obj.get("msg", ""))
                    print("  !! 服务端报错: %s" % obj.get("msg"))
                elif t == "status":
                    print("  第 %5.0f 秒  帧数 %4d  fps %s  kbps %s"
                          % (time.time() - start, frames, obj.get("fps"), obj.get("kbps")))

            if frames % 200 == 0 and frames > 0:
                pass

        elapsed = time.time() - start
        print()
        print("结束：%.0f 秒，收到 %d 帧（平均 %.1f fps）" % (elapsed, frames, frames / max(elapsed, 1)))
        print("ping %d 次 / pong %d 次" % (pings, pongs))
        if errors:
            print("服务端错误 %d 条：" % len(errors))
            for e in errors[:5]:
                print("  - %s" % e)
        if gaps:
            print("异常 %d 处：" % len(gaps))
            for msg, at in gaps:
                print("  - 第 %.1f 秒 %s" % (at, msg))
            print("\n结果：FAIL —— 出现帧空窗")
            return 1
        if pongs < pings * 0.8:
            print("\n结果：FAIL —— 输入通道响应不足")
            return 1
        print("\n结果：PASS —— %.0f 秒内无停滞，输入通道始终可用" % elapsed)
        return 0
    finally:
        try:
            if sock:
                sock.close()
        except Exception:
            pass
        proc.terminate()
        try:
            out = proc.communicate(timeout=5)[0]
        except Exception:
            proc.kill()
            out = ""
        tail = [ln for ln in (out or "").splitlines() if "异常" in ln or "退出" in ln or "崩溃" in ln]
        if tail:
            print("\n--- 服务端异常日志 ---")
            for ln in tail[-10:]:
                print(ln)


if __name__ == "__main__":
    raise SystemExit(main())
