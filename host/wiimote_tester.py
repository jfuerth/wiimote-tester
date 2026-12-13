#!/usr/bin/env python3
"""Wiimote / MotionPlus tester - Linux host UI for the ESP32 dongle.

Usage:
    host/wiimote_tester.py [--port /dev/ttyUSB0]      interactive tester (curses)
    host/wiimote_tester.py --raw                       print the dongle's JSON lines
    host/wiimote_tester.py --raw --send "rd a600fa 6"  send a command, then print

Put a Wiimote in sync mode (press 1+2, or the red SYNC button under the battery
cover). The dongle connects automatically.
"""
import argparse
import curses
import glob
import json
import queue
import sys
import threading
import time

import serial

BAUD = 921600

BUTTONS = [  # (name, bit) as packed by the firmware: (core byte 0 << 8) | core byte 1
    ("Up", 0x0800), ("Down", 0x0400), ("Left", 0x0100), ("Right", 0x0200),
    ("A", 0x0008), ("B", 0x0004), ("-", 0x0010), ("Home", 0x0080), ("+", 0x1000),
    ("1", 0x0002), ("2", 0x0001),
]

# MotionPlus: 14-bit values, ~8192 at rest. wiibrew: 8192/595 units per deg/s
# in slow mode; fast mode is 2000/440 times coarser.
MP_SLOW_DPS_PER_UNIT = 595.0 / 8192.0
MP_FAST_FACTOR = 2000.0 / 440.0
GYRO_TEST_DPS = 90.0     # each axis must exceed this in both directions
ACCEL_TEST_G = 0.8       # each axis must see +/- this much gravity


def find_port():
    ports = sorted(glob.glob("/dev/ttyUSB*") + glob.glob("/dev/ttyACM*"))
    return ports[0] if ports else None


def open_serial(port):
    # ESP32 dev boards reset when RTS is asserted without DTR. The kernel raises
    # both together on open (harmless); pyserial would then drop DTR first,
    # briefly leaving RTS alone and resetting the chip, which drops the Wiimote.
    # So leave both asserted.
    s = serial.Serial()
    s.port = port
    s.baudrate = BAUD
    s.timeout = 0.2
    s.dtr = True
    s.rts = True
    s.open()
    return s


class Reader(threading.Thread):
    def __init__(self, ser, q):
        super().__init__(daemon=True)
        self.ser, self.q = ser, q

    def run(self):
        buf = b""
        while True:
            try:
                chunk = self.ser.read(4096)
            except serial.SerialException as e:
                self.q.put({"t": "log", "msg": f"serial error: {e}"})
                return
            if not chunk:
                continue
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                # JSON may share a line with Bluepad32 log text or boot noise.
                start = line.find(b'{"t":')
                if start < 0:
                    continue
                try:
                    self.q.put(json.loads(line[start:].strip()))
                except ValueError:
                    pass


class Model:
    """Everything we know about the dongle and the connected Wiimote."""

    def __init__(self):
        self.dongle = "?"
        self.scan = True
        self.local = ""
        self.fw = ""
        self.logs = []
        self.rumble = False
        self.leds = 1
        self.reset_remote()

    def reset_remote(self):
        self.info = {}
        self.status = {}
        self.buttons = 0
        self.seen_buttons = 0
        self.accel = None
        self.accel_min = [9.0] * 3
        self.accel_max = [-9.0] * 3
        self.ir = []
        self.ir_seen = False
        self.mp_raw = None
        self.mp_flags = 0
        self.mp_zero = None
        self.mp_zero_samples = []
        self.mp_dps = [0.0] * 3
        self.mp_min = [0.0] * 3
        self.mp_max = [0.0] * 3
        self.mp_modes_seen = set()
        self.nun = None
        self.ext_raw = None
        self.reports = 0
        self.rate = 0.0
        self._rate_t = time.time()
        self._rate_n = 0

    def log(self, msg):
        self.logs.append(time.strftime("%H:%M:%S ") + msg)
        self.logs = self.logs[-200:]

    # -------------------------------------------------------------- messages
    def handle(self, m):
        t = m.get("t")
        if t == "hello":
            self.fw = m.get("fw", "")
        elif t == "state":
            s = m.get("s", "?")
            if s in ("scanning", "idle") and self.dongle in ("streaming", "initializing", "connecting"):
                self.reset_remote()
                self.rumble = False
            self.dongle = s
            self.scan = m.get("scan", True)
            self.local = m.get("local", "")
        elif t == "log":
            self.log(m.get("msg", ""))
        elif t == "info":
            self.info = m
        elif t == "status":
            self.status = m
            self.leds = m.get("leds", self.leds)
        elif t == "in":
            self.handle_input(m)
        elif t in ("mem", "ack"):
            self.log(json.dumps(m))

    def handle_input(self, m):
        self.reports += 1
        self._rate_n += 1
        now = time.time()
        if now - self._rate_t >= 1.0:
            self.rate = self._rate_n / (now - self._rate_t)
            self._rate_t, self._rate_n = now, 0

        self.buttons = m.get("b", 0)
        self.seen_buttons |= self.buttons
        if "a" in m:
            self.accel = m["a"]
            g = self.accel_g()
            if g:
                for i in range(3):
                    self.accel_min[i] = min(self.accel_min[i], g[i])
                    self.accel_max[i] = max(self.accel_max[i], g[i])
        if "ir" in m:
            self.ir = m["ir"]
            if self.ir:
                self.ir_seen = True
        if "mp" in m:
            self.handle_mp(m["mp"])
        if "n" in m:
            self.nun = m["n"]
        if "e" in m:
            self.ext_raw = m["e"]

    def handle_mp(self, mp):
        raw, flags = mp[:3], mp[3]
        self.mp_raw, self.mp_flags = raw, flags
        slow = [bool(flags & 1), bool(flags & 2), bool(flags & 4)]
        for s in slow:
            self.mp_modes_seen.add(s)
        if self.mp_zero is None:
            # Auto-zero from the first half second, assuming the remote sits still.
            if all(slow):
                self.mp_zero_samples.append(raw)
            if len(self.mp_zero_samples) >= 40:
                cols = list(zip(*self.mp_zero_samples))
                self.mp_zero = [sorted(c)[len(c) // 2] for c in cols]
            return
        for i in range(3):
            d = (raw[i] - self.mp_zero[i]) * MP_SLOW_DPS_PER_UNIT
            if not slow[i]:
                d *= MP_FAST_FACTOR
            self.mp_dps[i] = d
            self.mp_min[i] = min(self.mp_min[i], d)
            self.mp_max[i] = max(self.mp_max[i], d)

    def zero_gyro(self):
        self.mp_zero = None
        self.mp_zero_samples = []
        self.mp_min = [0.0] * 3
        self.mp_max = [0.0] * 3

    def clear_checks(self):
        self.seen_buttons = 0
        self.accel_min = [9.0] * 3
        self.accel_max = [-9.0] * 3
        self.ir_seen = False
        self.mp_min = [0.0] * 3
        self.mp_max = [0.0] * 3
        self.mp_modes_seen = set()

    # -------------------------------------------------------------- derived
    def accel_g(self):
        c = self.info.get("calib")
        if not c or not self.accel:
            return None
        out = []
        for i in range(3):
            span = c[3 + i] - c[i]
            out.append((self.accel[i] - c[i]) / span if span else 0.0)
        return out

    def connected(self):
        return self.dongle in ("initializing", "streaming")

    def model_name(self):
        name = self.info.get("name") or ""
        if name.endswith("-TR"):
            return "Wii Remote Plus (RVL-CNT-01-TR)"
        if name == "Nintendo RVL-CNT-01":
            return "Wii Remote (RVL-CNT-01)"
        return name or "?"

    def battery_pct(self):
        v = self.status.get("bat")
        return None if v is None else max(0, min(100, round(v * 100 / 0xC8)))

    def checks(self):
        """List of (label, passed) for the test checklist."""
        out = []
        all_btn = all(self.seen_buttons & bit for _, bit in BUTTONS)
        out.append(("All 11 buttons pressed", all_btn))
        axes_ok = all(self.accel_min[i] < -ACCEL_TEST_G and self.accel_max[i] > ACCEL_TEST_G for i in range(3))
        out.append(("Accelerometer: +/-1g on X, Y, Z (turn it every way)", axes_ok))
        out.append(("IR camera sees a light source", self.ir_seen))
        if self.info.get("mp_active"):
            for i, ax in enumerate(("yaw", "roll", "pitch")):
                ok = self.mp_min[i] < -GYRO_TEST_DPS and self.mp_max[i] > GYRO_TEST_DPS
                out.append((f"Gyro {ax}: rotate both ways", ok))
            out.append(("Gyro slow+fast modes seen (shake it)", self.mp_modes_seen == {True, False}))
        return out

    def verdict(self):
        """(text, colour) - colour is 'good', 'bad', 'warn' or 'info'."""
        if not self.connected():
            return ("Press 1+2 on a Wiimote to connect", "info")
        if not self.info.get("ready"):
            return ("Detecting...", "info")
        tr = (self.info.get("name") or "").endswith("-TR")
        if self.info.get("mp_active"):
            gyro_ok = all(ok for label, ok in self.checks() if label.startswith("Gyro"))
            where = "built in (Wii Remote Plus)" if tr else "external MotionPlus adapter"
            if gyro_ok:
                return (f"MotionPlus PRESENT and WORKING - {where}", "good")
            return (f"MotionPlus PRESENT ({where}) - now rotate it to test the gyro", "warn")
        if self.info.get("mp_present"):
            return ("MotionPlus answered but would not activate - suspect hardware", "bad")
        if tr:
            return ("NO MotionPlus, but it claims to be a Wii Remote Plus: fake or faulty", "bad")
        return ("No MotionPlus (original Wii Remote without an adapter)", "warn")


# ======================================================================== UI
class UI:
    def __init__(self, scr, ser, q):
        self.scr, self.ser, self.q = scr, ser, q
        self.m = Model()
        curses.curs_set(0)
        scr.nodelay(True)
        curses.start_color()
        curses.use_default_colors()
        curses.init_pair(1, curses.COLOR_GREEN, -1)
        curses.init_pair(2, curses.COLOR_RED, -1)
        curses.init_pair(3, curses.COLOR_YELLOW, -1)
        curses.init_pair(4, curses.COLOR_CYAN, -1)
        curses.init_pair(5, curses.COLOR_BLACK, curses.COLOR_GREEN)
        self.C = {"good": curses.color_pair(1) | curses.A_BOLD, "bad": curses.color_pair(2) | curses.A_BOLD,
                  "warn": curses.color_pair(3) | curses.A_BOLD, "info": curses.color_pair(4),
                  "on": curses.color_pair(5) | curses.A_BOLD}

    def send(self, cmd):
        self.ser.write((cmd + "\n").encode())

    def put(self, y, x, text, attr=0):
        h, w = self.scr.getmaxyx()
        if 0 <= y < h and x < w:
            try:
                self.scr.addstr(y, x, text[: max(0, w - x - 1)], attr)
            except curses.error:
                pass

    def bar(self, value, lo, hi, width):
        value = max(lo, min(hi, value))
        mid = width // 2
        pos = int(round((value - lo) / (hi - lo) * (width - 1)))
        cells = [" "] * width
        a, b = sorted((mid, pos))
        for i in range(a, b + 1):
            cells[i] = "="
        cells[mid] = "|"
        return "[" + "".join(cells) + "]"

    def draw(self):
        m, s = self.m, self.scr
        s.erase()
        h, w = s.getmaxyx()
        y = 0
        self.put(y, 0, f" Wiimote / MotionPlus tester   dongle: {m.dongle}   fw {m.fw}   ESP32 {m.local}"
                       f"   auto-scan {'on' if m.scan else 'off'}", curses.A_REVERSE)
        y += 2
        text, col = m.verdict()
        self.put(y, 1, text, self.C[col])
        y += 2

        if m.connected():
            info = m.info
            self.put(y, 1, f"Remote : {m.model_name()}   {info.get('addr', '')}   name '{info.get('name', '')}'")
            y += 1
            bat = m.battery_pct()
            low = "  LOW!" if m.status.get("low") else ""
            self.put(y, 1, f"Battery: {'?' if bat is None else str(bat) + '%'}{low}   reports {m.rate:5.1f}/s"
                           f"   LEDs {''.join('*' if m.leds >> i & 1 else '.' for i in range(4))}" +
                           f"   rumble {'ON' if m.rumble else 'off'}")
            y += 1
            ext = info.get("ext_type") or ("none" if not info.get("ext") else "?")
            mp = "active" if info.get("mp_active") else ("present" if info.get("mp_present") else "not found")
            self.put(y, 1, f"Extension: {ext} ({info.get('ext_id') or '-'})   MotionPlus: {mp}"
                           f"{'  id ' + info['mp_id'] if info.get('mp_id') else ''}")
            y += 2

            # Buttons
            self.put(y, 1, "Buttons:")
            x = 11
            for name, bit in BUTTONS:
                if m.buttons & bit:
                    attr = self.C["on"]
                elif m.seen_buttons & bit:
                    attr = self.C["good"]
                else:
                    attr = curses.A_DIM
                self.put(y, x, f" {name} ", attr)
                x += len(name) + 3
            y += 2

            # Accelerometer
            g = m.accel_g()
            if g:
                for i, ax in enumerate("XYZ"):
                    self.put(y, 1, f"Accel {ax} {g[i]:+5.2f}g {self.bar(g[i], -3, 3, 31)}"
                                   f"  seen {m.accel_min[i]:+4.1f}..{m.accel_max[i]:+4.1f}")
                    y += 1
            elif m.accel:
                self.put(y, 1, f"Accel raw {m.accel}")
                y += 1
            y += 1

            # MotionPlus
            if m.mp_raw:
                if m.mp_zero is None:
                    self.put(y, 1, "Gyro: hold the remote still - calibrating zero...", self.C["warn"])
                    y += 1
                else:
                    slow = [m.mp_flags & 1, m.mp_flags & 2, m.mp_flags & 4]
                    for i, ax in enumerate(("Yaw", "Roll", "Pitch")):
                        self.put(y, 1, f"Gyro {ax:5s} {m.mp_dps[i]:+7.1f}°/s {self.bar(m.mp_dps[i], -720, 720, 31)}"
                                       f" {'slow' if slow[i] else 'FAST'}  raw {m.mp_raw[i]:5d}"
                                       f"  seen {m.mp_min[i]:+5.0f}..{m.mp_max[i]:+5.0f}")
                        y += 1
                if m.mp_flags & 8:
                    self.put(y, 1, "An extension is plugged into the MotionPlus (reconnect to read it)", self.C["info"])
                    y += 1
                y += 1

            # Nunchuk
            if m.nun:
                sx, sy, ax, ay, az, c, z = m.nun
                self.put(y, 1, f"Nunchuk: stick {sx:3d},{sy:3d}  accel {ax:4d} {ay:4d} {az:4d}  "
                               f"C {'X' if c else '.'}  Z {'X' if z else '.'}")
                y += 2
            elif m.ext_raw and not info.get("mp_active"):
                self.put(y, 1, f"Extension data: {m.ext_raw}")
                y += 2

            # IR
            pts = " ".join(f"({p[0]},{p[1]})" for p in m.ir) or "none"
            self.put(y, 1, f"IR points: {pts}")
            y += 2

            # Checklist
            self.put(y, 1, "Checklist:", curses.A_BOLD)
            y += 1
            for label, ok in m.checks():
                self.put(y, 3, ("[x] " if ok else "[ ] ") + label, self.C["good"] if ok else 0)
                y += 1
            y += 1

        # Log at the bottom
        log_top = max(y, h - 9)
        self.put(log_top, 0, "-" * (w - 1), curses.A_DIM)
        lines = m.logs[-(h - log_top - 3):] if h - log_top - 3 > 0 else []
        for i, line in enumerate(lines):
            self.put(log_top + 1 + i, 1, line, curses.A_DIM)
        self.put(h - 1, 0, " r rumble  1-4 LEDs  z zero gyro  c clear checklist  i re-detect  s status"
                           "  d disconnect  a auto-scan  q quit ", curses.A_REVERSE)
        s.refresh()

    def key(self, k):
        m = self.m
        if k in (ord("q"), 27):
            return False
        if k == ord("r") and m.connected():
            m.rumble = not m.rumble
            self.send(f"rumble {int(m.rumble)}")
        elif k in (ord("1"), ord("2"), ord("3"), ord("4")) and m.connected():
            m.leds ^= 1 << (k - ord("1"))
            self.send(f"leds {m.leds}")
        elif k == ord("z"):
            m.zero_gyro()
        elif k == ord("c"):
            m.clear_checks()
        elif k == ord("i"):
            self.send("reinit")
        elif k == ord("s"):
            self.send("status")
        elif k == ord("d"):
            self.send("disconnect")
        elif k == ord("a"):
            self.send(f"scan {0 if m.scan else 1}")
        return True

    def run(self):
        self.send("hello")
        last = 0
        while True:
            try:
                while True:
                    self.m.handle(self.q.get_nowait())
            except queue.Empty:
                pass
            k = self.scr.getch()
            while k != -1:
                if not self.key(k):
                    return
                k = self.scr.getch()
            now = time.time()
            if now - last > 0.05:
                self.draw()
                last = now
            time.sleep(0.01)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", default=None)
    ap.add_argument("--raw", action="store_true", help="print JSON lines instead of the UI")
    ap.add_argument("--send", action="append", default=[], help="command to send (repeatable)")
    ap.add_argument("--seconds", type=float, default=0, help="with --raw: exit after this long")
    args = ap.parse_args()

    port = args.port or find_port()
    if not port:
        sys.exit("No serial port found (is the ESP32 plugged in?)")
    ser = open_serial(port)
    q = queue.Queue()
    Reader(ser, q).start()

    if args.raw:
        for c in ["hello"] + args.send:
            ser.write((c + "\n").encode())
        t0 = time.time()
        try:
            while not args.seconds or time.time() - t0 < args.seconds:
                try:
                    print(json.dumps(q.get(timeout=0.2)), flush=True)
                except queue.Empty:
                    pass
        except KeyboardInterrupt:
            pass
        return

    for c in args.send:
        ser.write((c + "\n").encode())
    curses.wrapper(lambda scr: UI(scr, ser, q).run())


if __name__ == "__main__":
    main()
