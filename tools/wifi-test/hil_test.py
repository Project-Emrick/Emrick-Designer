"""Hardware-in-the-loop test of Wi-Fi programming (runbook step 22). Run it before every release.

One real receiver is plugged in over USB and a transmitter is plugged in too. For each scenario this
script starts Designer's programming server without its window (ProgrammingServerHarness, the real
GetHandler and Designer's resend rules), sends the programming broadcast through the transmitter,
reads the unit's serial output with 'debug on', and checks every step and its timing:
joined, connected to the server, first reply byte, packets downloaded, saved, restarted. After the
unit restarts it asks the unit ('info') what it stored: token, packet count, verification colour.

Scenarios (all by default; pick with --only):
  normal          Designer-like: the server stops as soon as the unit is served
  slow-reply      the reply starts 3 s late (F4)
  header-gap      the reply body comes 1 s after the HTTP headers (F5)
  cut             the first download is cut off halfway; the unit must not keep the token and must
                  download again on the next resend (F10, D3)
  server-late     the server starts 40 s after the broadcast; the first attempt must fail cleanly
                  and the next resend must succeed (F2, D3)
  wrong-password  the broadcast carries a wrong password; the join must fail cleanly, nothing is
                  stored, no garbled LoRa packets afterwards (F1, F2, F7)

Usage (from the Emrick-Designer folder; the unit must have the firmware with 'debug on' support):
  python tools/wifi-test/hil_test.py --unit COM3 --transmitter COM13 --address 192.168.1.39 \\
      --ssid "Emrick Wireless" --pkt "C:/path/show.pkt"
The Wi-Fi password is read from the EMRICK_WIFI_PASSWORD environment variable (unset: open network)
and is never printed. Needs pyserial (PlatformIO's Python has it). Logs go to --out (default
build/hil). Exit code 0 only if every scenario passed.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import threading
import time
import zipfile

import serial

DESIGNER = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
CREATE_NO_WINDOW = 0x08000000        # no console window pops up for gradle/java
BELOW_NORMAL_PRIORITY_CLASS = 0x00004000
CRASH = re.compile(r"Guru Meditation|panic|Backtrace|abort\(\)")
PASSWORD_IN_PACKET = re.compile(r"(data: [0-9]+,[0-9]+,[0-9]+,[0-9.]+,[^,]*,[0-9]+,).*")

SCENARIOS = {
    # name: (extra harness args, harness max seconds, expected outcome)
    "normal": ("", 40, "complete"),
    "slow-reply": ("--reply-delay-ms 3000", 40, "complete"),
    "header-gap": ("--header-gap-ms 1000", 40, "complete"),
    "cut": ("--cut-first 1", 100, "retry"),
    "server-late": ("--server-delay-ms 40000", 75, "retry"),
    "wrong-password": ("--password-env HIL_WRONG_PASSWORD", 32, "fails"),
}


class Unit(threading.Thread):
    """Reads a receiver's serial output into timestamped lines, keeping 'debug on' across restarts."""

    def __init__(self, port, logfile):
        super().__init__(daemon=True)
        self.s = serial.Serial()
        self.s.port, self.s.baudrate, self.s.timeout = port, 9600, 0.1
        self.s.dtr = False   # opening the port must not reset the unit
        self.s.rts = False
        self.s.open()
        self.t0 = time.time()
        self.lines = []          # (seconds since start, text)
        self.lock = threading.Lock()
        self.log = open(logfile, "a", encoding="utf-8", errors="replace")
        self.stop_flag = False
        self.rebooted_at = None

    def run(self):
        buf = b""
        while not self.stop_flag:
            chunk = self.s.read(512)
            if not chunk:
                continue
            buf += chunk
            while b"\n" in buf:
                raw, buf = buf.split(b"\n", 1)
                text = raw.decode("utf-8", "replace").rstrip("\r")
                self._add(text)
                if text.startswith("Emrick Receiver firmware"):
                    self.rebooted_at = time.time()
                    threading.Thread(target=self._debug_after_boot, daemon=True).start()

    def _add(self, text):
        t = time.time() - self.t0
        with self.lock:
            self.lines.append((t, text))
        shown = PASSWORD_IN_PACKET.sub(r"\1<password hidden>", text)
        self.log.write("%8.2fs %s\n" % (t, shown))
        self.log.flush()

    def _debug_after_boot(self):
        time.sleep(2.0)
        self.debug_on()

    def send(self, cmd):
        self.s.write((cmd + "\n").encode("ascii"))
        self.s.flush()
        self._add(">>> " + cmd)

    def mark(self):
        with self.lock:
            return len(self.lines)

    def since(self, mark):
        with self.lock:
            return list(self.lines[mark:])

    def wait_for(self, pattern, mark, timeout):
        rx = re.compile(pattern)
        end = time.time() + timeout
        while time.time() < end:
            for _, text in self.since(mark):
                m = rx.search(text)
                if m:
                    return m
            time.sleep(0.1)
        return None

    def wait_complete(self, mark, packets, timeout):
        """Waits for a download of all packets followed by the restart (an incomplete one restarts too)."""
        done = re.compile(r"Total packets processed: %d$" % packets)
        end = time.time() + timeout
        while time.time() < end:
            lines = self.since(mark)
            last = max((i for i, (_, t) in enumerate(lines) if done.search(t)), default=None)
            if last is not None and any("Restarting now" in t for _, t in lines[last:]):
                return True
            time.sleep(0.2)
        return False

    def debug_on(self):
        for _ in range(4):
            m = self.mark()
            self.send("debug on")
            if self.wait_for(r"@OK debug on", m, 2.0):
                return True
        return False

    def info(self):
        for _ in range(4):
            m = self.mark()
            self.send("info")
            got = self.wait_for(r"@INFO (\{.*\})", m, 2.5)
            if got:
                return json.loads(got.group(1))
        return None

    def close(self):
        self.stop_flag = True
        self.join(2)
        self.s.close()
        self.log.close()


def expected_packets(pkt, unit_id):
    with zipfile.ZipFile(pkt) as z:
        first = z.read(str(unit_id)).decode("ascii", "replace").split("\n", 1)[0]
    m = re.match(r"Pkt_count: (\d+)", first)
    return int(m.group(1)) if m else None


def run_harness(a, token, extra, max_seconds, harness_log, unit_id):
    args = ("--pkt '%s' --port %d --transmitter %s --address %s --ssid '%s' --token %d --color %s "
            "--expect %d --max-seconds %d --log '%s' %s") % (
        a.pkt, a.port, a.transmitter, a.address, a.ssid, token, a.color, unit_id, max_seconds,
        harness_log.replace("\\", "/"), extra)
    env = dict(os.environ)
    env["HIL_WRONG_PASSWORD"] = "wrong-password-0"
    gradlew = os.path.join(DESIGNER, "gradlew.bat" if os.name == "nt" else "gradlew")
    flags = CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS if os.name == "nt" else 0
    return subprocess.Popen([gradlew, "-q", "programmingHarness", "--args=" + args], cwd=DESIGNER, env=env,
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, creationflags=flags)


def number(lines, pattern):
    """The value from the last matching line (after a retry, the attempt that counted)."""
    rx = re.compile(pattern)
    for _, text in reversed(lines):
        m = rx.search(text)
        if m:
            return int(m.group(1))
    return None


def has(lines, pattern):
    rx = re.compile(pattern)
    return any(rx.search(text) for _, text in lines)


def scenario(a, unit, name, token, unit_id, want_packets, out):
    extra, max_seconds, outcome = SCENARIOS[name]
    harness_log = os.path.join(out, "harness_%s.log" % name)
    if os.path.exists(harness_log):
        os.remove(harness_log)
    # Start only when the unit is idle (not still busy with the previous scenario)
    before = {}
    end = time.time() + 60
    while time.time() < end:
        before = unit.info() or {}
        if before.get("state") == "idle":
            break
        time.sleep(2)
    mark = unit.mark()
    started = time.time()
    proc = run_harness(a, token, extra, max_seconds, harness_log, unit_id)
    proc.wait(timeout=max_seconds + 120)

    if outcome == "fails":
        unit.wait_for(r"radio stopped", mark, 15)
    else:
        unit.wait_complete(mark, want_packets, 40)
    boot_mark = unit.mark()
    if outcome != "fails" and unit.wait_for(r"^Emrick Receiver firmware", boot_mark, 10):
        time.sleep(3)          # let it boot and take 'debug on' again
    after = unit.info() or {}
    lines = unit.since(mark)
    hlog = open(harness_log, encoding="utf-8", errors="replace").read() if os.path.exists(harness_log) else ""

    checks = []

    def check(ok, what):
        checks.append((bool(ok), what))

    check(not has(lines, CRASH.pattern), "no crash")
    check(not has(lines, r"Received packet: Token: 0,"), "no garbled LoRa packet")
    check("BROADCAST #1" in hlog, "broadcast sent")
    if outcome in ("complete", "retry"):
        check(has(lines, r"Wi-Fi joined in"), "joined Wi-Fi")
        check(has(lines, r"Server connected in"), "connected to the server")
        check(has(lines, r"First reply bytes after"), "reply started")
        got = [int(m) for _, t in lines for m in re.findall(r"Total packets processed: (\d+)", t)]
        check(got and got[-1] == want_packets, "downloaded %s of %d packets" % (got[-1] if got else 0, want_packets))
        check(has(lines, r"Reported done to Designer"), "reported done (F11)")
        check("CONFIRMED id=%d" % unit_id in hlog, "Designer counted it on confirmation (D6)")
        check(has(lines, r"Restarting now"), "restarted")
        check(after.get("token") == token, "token saved (%s)" % after.get("token"))
        check(after.get("packets") == want_packets, "stored %s packets" % after.get("packets"))
        check(after.get("verification_color") == a.color, "verification colour saved")
    if outcome == "retry":
        if name == "cut":
            check(has(lines, r"Download incomplete: token not saved"), "cut download not kept")
            check("INCOMPLETE id=%d" % unit_id in hlog, "Designer told the download was incomplete")
        else:
            first_dl = next((i for i, (_, t) in enumerate(lines) if "Total packets" in t), len(lines))
            check(any("radio stopped" in t for _, t in lines[:first_dl]), "first attempt stopped Wi-Fi cleanly")
        check(hlog.count("BROADCAST #") >= 2, "succeeded on a resend")
    if outcome == "fails":
        check(has(lines, r"Wi-Fi join failed"), "join failed")
        check(has(lines, r"radio stopped"), "Wi-Fi turned off")
        check(not has(lines, r"Total packets processed"), "nothing downloaded")
        check("CONFIRMED" not in hlog, "not counted as programmed")
        check(after.get("token") == before.get("token"), "token unchanged")

    timing = {
        "join_ms": number(lines, r"Wi-Fi joined in (\d+) ms"),
        "connect_ms": number(lines, r"Server connected in (\d+) ms"),
        "first_byte_ms": number(lines, r"First reply bytes after (\d+) ms"),
        "download_ms": number(lines, r"Download took (\d+) ms"),
        "total_s": round(time.time() - started, 1),
    }
    return checks, timing


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--unit", required=True, help="receiver's COM port")
    p.add_argument("--transmitter", required=True, help="transmitter's COM port")
    p.add_argument("--address", required=True, help="this PC's address on the units' network")
    p.add_argument("--ssid", required=True)
    p.add_argument("--pkt", required=True, help="exported .pkt that contains the unit's ID")
    p.add_argument("--port", type=int, default=9000)
    p.add_argument("--color", default="0,0,255", help="verification colour R,G,B")
    p.add_argument("--token-base", type=int, default=int(time.time()) % 1000000 * 100)
    p.add_argument("--only", help="comma-separated scenarios (default: all)")
    p.add_argument("--repeat", type=int, default=1, help="run the scenarios this many times (soak test)")
    p.add_argument("--out", default=os.path.join(DESIGNER, "build", "hil"))
    a = p.parse_args()

    names = a.only.split(",") if a.only else list(SCENARIOS)
    for n in names:
        if n not in SCENARIOS:
            sys.exit("unknown scenario %s; choose from %s" % (n, ", ".join(SCENARIOS)))
    os.makedirs(a.out, exist_ok=True)
    unit = Unit(a.unit, os.path.join(a.out, "unit.log"))
    unit.start()
    time.sleep(0.5)
    if not unit.debug_on():
        sys.exit("the unit on %s did not answer 'debug on'" % a.unit)
    info = unit.info()
    if not info:
        sys.exit("the unit on %s did not answer 'info'" % a.unit)
    unit_id = info["id"]
    want = expected_packets(a.pkt, unit_id)
    print("unit %s (id %d, firmware %s), %d packets expected" % (info.get("label"), unit_id, info.get("fw"), want))

    results = []
    token = a.token_base
    for r in range(a.repeat):
        for n in names:
            token += 1
            checks, timing = scenario(a, unit, n, token, unit_id, want, a.out)
            ok = all(c for c, _ in checks)
            results.append((n, ok))
            label = n if a.repeat == 1 else "%s #%d" % (n, r + 1)
            print("%-4s %-18s %s" % ("PASS" if ok else "FAIL", label,
                                     "  ".join("%s=%s" % kv for kv in timing.items() if kv[1] is not None)))
            for c, what in checks:
                if not c:
                    print("       failed: " + what)
    unit.close()
    passed = sum(ok for _, ok in results)
    print("%d of %d passed; logs in %s" % (passed, len(results), a.out))
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
