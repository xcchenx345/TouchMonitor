#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
TouchMonitor 电脑端服务
=======================

把电脑屏幕抓下来推给安卓端，并把安卓端的触控、按键注回电脑。

用法：
    python server.py                                   # 镜像主显示器
    python server.py --display 2                       # 镜像第二块显示器
    python server.py --port 9000
    python server.py --extended-source region:800x480+1120+0
    python server.py --list                            # 列出显示器后退出

协议：[u8 type][u32 big-endian 长度][负载]
    0x01 帧：JPEG
    0x02 消息：UTF-8 JSON
坐标：JSON 里一律是归一化的 0..1，服务端按所抓区域映射成像素。

仅支持 Windows。
"""

from __future__ import annotations

import argparse
import io
import json
import os
import re
import socket
import struct
import subprocess
import sys
import threading
import time
import traceback

if sys.platform != "win32":
    sys.exit("TouchMonitor 服务端仅支持 Windows")

import ctypes

import mss
from PIL import Image
from pynput.keyboard import Controller as Keyboard, Key
from pynput.mouse import Controller as Mouse, Button

import cursor as cursor_mod


def mss_cls():
    """mss 10.x 改叫 MSS 了，旧版还叫 mss，两边都兼容。"""
    return getattr(mss, "MSS", mss.mss)()


def _clamp_int(value, lo, hi):
    """客户端传来的数字一律夹到合法区间。越界的 quality/vw 会让 PIL 抛
    ValueError，而那个异常原本会把抓帧线程整个杀掉。"""
    try:
        v = int(value)
    except (TypeError, ValueError):
        v = lo
    return max(lo, min(hi, v))


# ---------------------------------------------------------------- 协议常量

T_FRAME = 0x01
T_MSG = 0x02

BUTTONS = {
    "left": Button.left,
    "right": Button.right,
    "middle": Button.middle,
}

# 名字 -> pynput Key。字母数字直接用字符，不进这张表。
KEYS = {
    "esc": Key.esc, "escape": Key.esc,
    "tab": Key.tab,
    "enter": Key.enter, "return": Key.enter,
    "backspace": Key.backspace,
    "space": Key.space,
    "up": Key.up, "down": Key.down, "left": Key.left, "right": Key.right,
    "del": Key.delete, "delete": Key.delete,
    "home": Key.home, "end": Key.end,
    "pgup": Key.page_up, "pgdn": Key.page_down,
    "ctrl": Key.ctrl, "control": Key.ctrl,
    "alt": Key.alt, "shift": Key.shift,
    "win": Key.cmd, "super": Key.cmd, "meta": Key.cmd,
    "capslock": Key.caps_lock,
    "printscreen": Key.print_screen,
    "scrolllock": Key.scroll_lock, "pause": Key.pause,
    "menu": Key.menu,
}
for _i in range(1, 13):
    KEYS["f%d" % _i] = getattr(Key, "f%d" % _i)

# ---------------------------------------------------------------- 工具


def enable_dpi_awareness() -> None:
    """不声明 DPI 感知的话，缩放屏上抓图和注入坐标都会错位。"""
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
        return
    except Exception:
        pass
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass


def local_ips() -> list:
    out = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None):
            ip = info[4][0]
            if ":" in ip or ip.startswith("127."):
                continue
            if ip not in out:
                out.append(ip)
    except Exception:
        pass
    return out


def to_utf16_units(text: str) -> list:
    """把字符串拆成 UTF-16 码元（emoji 这类非 BMP 字符要拆成代理对）。"""
    out = []
    for ch in text:
        cp = ord(ch)
        if cp > 0xFFFF:
            cp -= 0x10000
            out.append(0xD800 + (cp >> 10))
            out.append(0xDC00 + (cp & 0x3FF))
        else:
            out.append(cp)
    return out


class _KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", ctypes.c_ushort),
        ("wScan", ctypes.c_ushort),
        ("dwFlags", ctypes.c_uint),
        ("time", ctypes.c_uint),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class _INPUT(ctypes.Structure):
    class _U(ctypes.Union):
        _fields_ = [("ki", _KEYBDINPUT)]

    _fields_ = [("type", ctypes.c_uint), ("u", _U)]


INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004


def type_unicode(text: str) -> None:
    """
    走 SendInput 的 UNICODE 通道逐个码元输入。
    pynput 的 type() 在 Windows 上打不了中文，这条路可以。
    """
    units = to_utf16_units(text)
    if not units:
        return
    n = len(units)
    arr = (_INPUT * (n * 2))()
    for i, u in enumerate(units):
        arr[i * 2].type = INPUT_KEYBOARD
        arr[i * 2].u.ki = _KEYBDINPUT(0, u, KEYEVENTF_UNICODE, 0, 0)
        arr[i * 2 + 1].type = INPUT_KEYBOARD
        arr[i * 2 + 1].u.ki = _KEYBDINPUT(0, u, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, 0, 0)
    ctypes.windll.user32.SendInput(n * 2, ctypes.byref(arr), ctypes.sizeof(_INPUT))


# ---------------------------------------------------------------- 屏幕源


class Source:
    """一块要抓取的屏幕区域，以及把它映射回桌面坐标的能力。"""

    def __init__(self, rect: dict, label: str):
        self.rect = rect
        self.label = label

    def to_pixel(self, nx: float, ny: float):
        x = self.rect["left"] + float(nx) * self.rect["width"]
        y = self.rect["top"] + float(ny) * self.rect["height"]
        return int(x), int(y)

    def __repr__(self):
        return "<Source %s %dx%d+%d+%d>" % (
            self.label, self.rect["width"], self.rect["height"],
            self.rect["left"], self.rect["top"])


REGION_RE = re.compile(r"^region:(\d+)x(\d+)\+(\d+)\+(\d+)$", re.I)


def parse_source_spec(spec: str):
    spec = (spec or "").strip()
    m = REGION_RE.match(spec)
    if m:
        w, h, x, y = (int(g) for g in m.groups())
        return "region", {"left": x, "top": y, "width": w, "height": h}
    if spec.startswith("display:"):
        return "display", {"index": int(spec.split(":", 1)[1])}
    if spec in ("", "auto"):
        return "display", {"index": 2}
    if spec.isdigit():
        return "display", {"index": int(spec)}
    raise ValueError(
        "无法识别的屏幕源：%r（支持 display:N / region:WxH+X+Y / auto）" % spec)


class DisplayCatalog:
    """枚举显示器，并按需解析镜像源 / 第二屏源。"""

    def __init__(self, mirror_spec: str, extended_spec: str):
        self.mirror_kind, self.mirror_arg = parse_source_spec(mirror_spec)
        self.ext_kind, self.ext_arg = parse_source_spec(extended_spec)
        self._cache = (0.0, [])

    def snapshot(self):
        now = time.monotonic()
        if now - self._cache[0] < 2.0 and self._cache[1]:
            return self._cache[1]
        out = []
        try:
            with mss_cls() as sct:
                mons = list(sct.monitors)
        except Exception:
            # 显示器枚举失败时退回上次的快照，别把异常抛给调用方
            return self._cache[1]
        for i, m in enumerate(mons):
            if i == 0:
                continue  # 0 是「全部显示器」的外接框，不算真实显示器
            out.append({
                "i": i,
                "w": m["width"],
                "h": m["height"],
                "left": m["left"],
                "top": m["top"],
                "primary": i == 1,
            })
        self._cache = (now, out)
        return out

    def resolve(self, kind: str, arg: dict):
        if kind == "region":
            return Source(dict(arg), "区域 %dx%d+%d+%d" % (
                arg["width"], arg["height"], arg["left"], arg["top"]))
        idx = arg.get("index", 1)
        # 走 snapshot() 的缓存，不要每帧 new 一个 mss 实例——长时间运行会耗尽
        # GDI 句柄，抓帧线程随即悄悄死掉（症状：画面冻结但鼠标仍可用）。
        for d in self.snapshot():
            if d["i"] != idx:
                continue
            return Source(
                {"left": d["left"], "top": d["top"],
                 "width": d["w"], "height": d["h"]},
                "显示器 #%d %dx%d" % (idx, d["w"], d["h"]),
            )
        return None

    def resolve_mirror(self):
        return self.resolve(self.mirror_kind, self.mirror_arg)

    def resolve_extended(self):
        return self.resolve(self.ext_kind, self.ext_arg)

    def extended_hint(self):
        if self.ext_kind == "region":
            return "区域屏（无驱）"
        want = self.ext_arg.get("index", 2)
        found = [d for d in self.snapshot() if d["i"] == want]
        if found:
            return "显示器 #%d" % want
        return ("未找到显示器 #%d。要么接一块第二显示器，要么用 "
                "--extended-source region:800x480+X+Y 划一块区域当第二屏" % want)


# ---------------------------------------------------------------- 客户端


class Client:
    def __init__(self, sock, addr, server):
        self.sock = sock
        self.addr = addr
        self.server = server
        self.alive = True
        self.mode = "mirror"
        self.vw = 800
        self.vh = 480
        self.quality = 70
        self.fps = 20
        self._wlock = threading.Lock()
        self._bytes_window = 0
        self._window_start = time.monotonic()
        self._frames_window = 0
        # mss 的 BitBlt 抓不到鼠标指针，得单独取出来推给客户端叠加绘制
        self._cursor = cursor_mod.CursorWatcher()
        self._sent_cursor_key = None

        self.cap_thread = threading.Thread(
            target=self.capture_loop, name="cap-%s" % addr[0], daemon=True)
        self.cap_thread.start()

    # ---- 发送

    def _frame(self, typ, payload):
        with self._wlock:
            self.sock.sendall(struct.pack(">BI", typ, len(payload)) + payload)

    def send_json(self, obj):
        try:
            self._frame(T_MSG, json.dumps(obj, ensure_ascii=False).encode("utf-8"))
        except OSError:
            self.close()

    def send_frame(self, jpeg):
        try:
            self._frame(T_FRAME, jpeg)
            self._bytes_window += len(jpeg)
            self._frames_window += 1
        except OSError:
            self.close()

    def close(self):
        if not self.alive:
            return
        self.alive = False
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    # ---- 抓帧

    def current_source(self):
        if self.mode == "extended":
            return self.server.catalog.resolve_extended()
        return self.server.catalog.resolve_mirror()

    def capture_loop(self):
        """
        抓帧循环。关键约束：**任何一帧出错都不能让这个线程死掉**。
        输入走的是另一条读线程，所以这个线程一旦挂掉，症状就是
        「画面冻结在某一帧，但鼠标点击移动都正常」，很难从客户端察觉。
        """
        failures = 0
        while self.alive:
            try:
                with mss_cls() as sct:
                    while self.alive:
                        self._capture_one(sct)
                        failures = 0
            except Exception as e:
                failures += 1
                self.server.log("抓帧异常（连续第 %d 次）%s: %s\n%s"
                                % (failures, self.addr, e, traceback.format_exc()))
                if failures == 1 or failures % 20 == 0:
                    self.send_json({"t": "error",
                                    "msg": "服务端抓帧异常（第 %d 次）：%s" % (failures, e)})
                self._sleep(min(2.0, 0.25 * failures))
        self.server.log("抓帧线程退出：%s" % (self.addr,))

    def _capture_one(self, sct):
        t0 = time.perf_counter()
        src = self.current_source()
        if src is None:
            self.send_json({
                "t": "error",
                "msg": (self.server.catalog.extended_hint()
                        if self.mode == "extended" else "显示器不存在"),
            })
            self._sleep(1.5)
            return

        shot = sct.grab(src.rect)
        if shot.width <= 0 or shot.height <= 0:
            raise RuntimeError("抓到空帧 %dx%d" % (shot.width, shot.height))

        img = Image.frombytes(
            "RGB", (shot.width, shot.height), shot.bgra, "raw", "BGRX")
        img = self.fit(img)
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=self.quality,
                 optimize=False, subsampling=0)

        self._send_cursor(src)
        self.send_frame(buf.getvalue())

        self._report(src)
        self._pace(t0)

    def _send_cursor(self, src):
        """把鼠标指针的位置/形状推给客户端。位置变了才发，
        形状图只在形状变化时发一次（带 image_key 做去重）。"""
        try:
            st = self._cursor.poll(src.rect)
        except Exception as e:
            self.server.log("读鼠标指针失败：%s" % e)
            return
        if st is None:
            return

        need_image = (st.get("image_key") is not None
                      and st["image_key"] != self._sent_cursor_key
                      and st.get("image"))
        if not st["changed"] and not need_image:
            return

        msg = {
            "t": "cursor",
            "x": st["x"],
            "y": st["y"],
            "visible": st["visible"],
        }
        if need_image:
            msg.update(cursor_mod.image_payload(st["image"]))
            self._sent_cursor_key = st["image_key"]
        self.send_json(msg)

    def fit(self, img):
        sw, sh = img.size
        if sw <= 0 or sh <= 0:
            return img
        vw = max(160, self.vw)
        vh = max(120, self.vh)
        scale = min(vw / sw, vh / sh, 1.0)
        if scale >= 0.999 or scale <= 0.05:
            return img
        return img.resize((max(1, round(sw * scale)), max(1, round(sh * scale))),
                          Image.LANCZOS)

    def _report(self, src):
        now = time.monotonic()
        dt = now - self._window_start
        if dt < 1.5:
            return
        kbps = self._bytes_window * 8 / 1000.0 / dt
        fps = self._frames_window / dt
        self._bytes_window = 0
        self._frames_window = 0
        self._window_start = now
        self.send_json({
            "t": "status",
            "fps": round(fps, 1),
            "kbps": round(kbps, 0),
            "w": src.rect["width"],
            "h": src.rect["height"],
            "source": src.label,
        })

    def _pace(self, started):
        interval = 1.0 / max(1, self.fps)
        sleep = started + interval - time.perf_counter()
        if sleep > 0:
            self._sleep(sleep)

    def _sleep(self, seconds):
        end = time.monotonic() + seconds
        while self.alive:
            left = end - time.monotonic()
            if left <= 0:
                return
            time.sleep(min(left, 0.2))

    # ---- 输入

    def handle(self, obj):
        t = obj.get("t")
        try:
            if t == "hello":
                self.vw = _clamp_int(obj.get("vw", 800), 160, 4096)
                self.vh = _clamp_int(obj.get("vh", 480), 120, 4096)
                self.mode = obj.get("mode", "mirror")
                self.quality = _clamp_int(obj.get("quality", 70), 15, 95)
                self.fps = _clamp_int(obj.get("fps", 20), 1, 60)
                self._sent_cursor_key = None   # 新连接要重发一次光标形状
                self.send_welcome()
            elif t == "config":
                if "mode" in obj:
                    self.mode = obj["mode"]
                    self.send_info()
                if "quality" in obj:
                    self.quality = _clamp_int(obj["quality"], 15, 95)
                if "fps" in obj:
                    self.fps = _clamp_int(obj["fps"], 1, 60)
            elif t == "mouse":
                self.ev_mouse(obj)
            elif t == "click":
                self.ev_click(obj)
            elif t == "scroll":
                with self.server.input_lock:
                    self.server.mouse.scroll(
                        float(obj.get("dx", 0)), float(obj.get("dy", 0)))
            elif t == "key":
                self.ev_key(obj)
            elif t == "hotkey":
                self.ev_hotkey(obj)
            elif t == "text":
                self.ev_text(obj)
            elif t == "osk":
                self.ev_osk()
            elif t == "ping":
                self.send_json({"t": "pong", "ts": obj.get("ts")})
        except Exception as e:
            self.send_json({"t": "error", "msg": "处理输入失败：%s" % e})

    def ev_mouse(self, o):
        src = self.current_source()
        if src is None:
            return
        x, y = src.to_pixel(o.get("x", 0.5), o.get("y", 0.5))
        action = o.get("a")
        btn = BUTTONS.get(o.get("b", "left"), Button.left)
        with self.server.input_lock:
            self.server.mouse.position = (x, y)
            if action == "down":
                self.server.mouse.press(btn)
            elif action == "up":
                self.server.mouse.release(btn)

    def ev_click(self, o):
        btn = BUTTONS.get(o.get("b", "right"), Button.right)
        with self.server.input_lock:
            self.server.mouse.press(btn)
            self.server.mouse.release(btn)

    def ev_key(self, o):
        key = self.resolve_key(str(o.get("k", "")))
        if key is None:
            self.send_json({"t": "error", "msg": "未知按键：%s" % o.get("k")})
            return
        action = o.get("a", "tap")
        with self.server.input_lock:
            if action == "down":
                self.server.kb.press(key)
            elif action == "up":
                self.server.kb.release(key)
            else:
                self.server.kb.press(key)
                self.server.kb.release(key)

    def ev_hotkey(self, o):
        combo = str(o.get("k", ""))
        parts = [p for p in re.split(r"[+\-\s]+", combo) if p]
        keys = []
        for p in parts:
            k = self.resolve_key(p)
            if k is None:
                self.send_json({"t": "error", "msg": "未知按键：%s" % p})
                return
            keys.append(k)
        with self.server.input_lock:
            for k in keys:
                self.server.kb.press(k)
            for k in reversed(keys):
                self.server.kb.release(k)

    def ev_text(self, o):
        s = o.get("s")
        if not s:
            return
        with self.server.input_lock:
            type_unicode(str(s))

    def ev_osk(self):
        self.server.toggle_osk(self)

    @staticmethod
    def resolve_key(name):
        n = (name or "").strip().lower()
        if not n:
            return None
        if n in KEYS:
            return KEYS[n]
        if len(n) == 1:
            return n  # pynput 接受单字符
        return None

    # ---- 握手

    def send_welcome(self):
        displays = self.server.catalog.snapshot()
        mirror = self.server.catalog.resolve_mirror()
        active = -1
        if self.mode == "mirror" and mirror:
            for d in displays:
                if (d["left"], d["top"]) == (mirror.rect["left"], mirror.rect["top"]):
                    active = d["i"]
                    break
        self.send_json({
            "t": "welcome",
            "ver": "1.0",
            "server": "TouchMonitor",
            "displays": displays,
            "active": active,
            "mode": self.mode,
            "extended_source": self.server.catalog.extended_hint(),
        })
        self.send_info()

    def send_info(self):
        src = self.current_source()
        self.send_json({
            "t": "info",
            "mode": self.mode,
            "w": src.rect["width"] if src else 0,
            "h": src.rect["height"] if src else 0,
            "vw": self.vw,
            "vh": self.vh,
            "msg": ("正在抓取 " + src.label) if src else "无可用屏幕",
        })


# ---------------------------------------------------------------- 服务


class Server:
    def __init__(self, args):
        self.args = args
        self.catalog = DisplayCatalog(args.display, args.extended_source)
        self.mouse = Mouse()
        self.kb = Keyboard()
        self.input_lock = threading.RLock()
        self.clients = []
        self.clients_lock = threading.Lock()

    def log(self, msg):
        print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)

    def toggle_osk(self, client):
        """开/关 Windows 屏幕软键盘。"""
        name = self.args.osk
        path = os.path.join(os.environ.get("WINDIR", r"C:\Windows"), "System32", name)
        try:
            running = name.lower() in self._tasklist()
        except Exception:
            running = False

        if running:
            subprocess.run(["taskkill", "/IM", name, "/F"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            client.send_json({"t": "log", "msg": "已关闭系统软键盘"})
            self.log("关闭系统软键盘")
        else:
            try:
                subprocess.Popen([path] if os.path.exists(path) else [name])
                client.send_json({"t": "log", "msg": "已打开系统软键盘"})
                self.log("打开系统软键盘")
            except Exception as e:
                client.send_json({"t": "error", "msg": "打开软键盘失败：%s" % e})

    @staticmethod
    def _tasklist():
        r = subprocess.run(["tasklist"], capture_output=True,
                           text=True, errors="replace")
        return r.stdout.lower()

    def serve(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.args.host, self.args.port))
        srv.listen(8)
        self.log("监听 %s:%d" % (self.args.host, self.args.port))
        for ip in local_ips():
            self.log("  安卓端填这个地址：%s" % ip)
        self.log("镜像源：%r | 第二屏源：%s"
                 % (self.catalog.resolve_mirror(), self.catalog.extended_hint()))

        try:
            while True:
                sock, addr = srv.accept()
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.settimeout(60)
                self.log("客户端接入：%s:%d" % addr)
                c = Client(sock, addr, self)
                with self.clients_lock:
                    self.clients.append(c)
                threading.Thread(target=self.reader, args=(c,), daemon=True).start()
                threading.Thread(target=self.reaper, args=(c,), daemon=True).start()
        except KeyboardInterrupt:
            self.log("已停止")
        finally:
            srv.close()

    def reader(self, c):
        """按帧拆包，分发 JSON 消息。"""
        f = c.sock.makefile("rb")
        try:
            while c.alive:
                header = f.read(5)
                if not header or len(header) < 5:
                    break
                typ, length = struct.unpack(">BI", header)
                if length > 12 * 1024 * 1024:
                    self.log("非法包长度 %d，断开 %s" % (length, c.addr))
                    break
                payload = f.read(length)
                if len(payload) < length:
                    break
                if typ == T_MSG:
                    try:
                        obj = json.loads(payload.decode("utf-8"))
                    except Exception:
                        continue
                    c.handle(obj)
        except OSError:
            pass
        finally:
            c.close()
            self.log("客户端断开：%s:%d" % c.addr)

    def reaper(self, c):
        while c.alive:
            time.sleep(1.0)
        with self.clients_lock:
            if c in self.clients:
                self.clients.remove(c)


# ---------------------------------------------------------------- 入口


def list_displays():
    with mss_cls() as sct:
        mons = list(sct.monitors)
    print("共检测到 %d 块显示器（编号 0 是全部显示器的外接框，不算真实屏）："
          % (len(mons) - 1))
    for i, m in enumerate(mons):
        tag = "  [外接框]" if i == 0 else ("  [主屏]" if i == 1 else "")
        print("  #%d  %dx%d  位置 (%d,%d)%s"
              % (i, m["width"], m["height"], m["left"], m["top"], tag))


def main():
    enable_dpi_awareness()

    ap = argparse.ArgumentParser(
        description="TouchMonitor 电脑端服务",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="屏幕源写法：display:N（第 N 块显示器） / "
               "region:宽x高+X+Y（主屏上划一块区域当第二屏） / auto")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址，默认 0.0.0.0")
    ap.add_argument("--port", type=int, default=8765, help="端口，默认 8765")
    ap.add_argument("--display", default="display:1",
                    help="镜像模式抓哪块屏，默认 display:1（主屏）")
    ap.add_argument("--extended-source", default="display:2",
                    help="第二屏模式的来源，默认 display:2")
    ap.add_argument("--osk", default="osk.exe",
                    help="系统软键盘程序名，默认 osk.exe（也可用 TabTip.exe）")
    ap.add_argument("--list", action="store_true", help="列出显示器后退出")
    args = ap.parse_args()

    if args.list:
        list_displays()
        return 0

    try:
        parse_source_spec(args.display)
        parse_source_spec(args.extended_source)
    except ValueError as e:
        print("参数错误：%s" % e, file=sys.stderr)
        return 2

    list_displays()
    print()
    Server(args).serve()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
