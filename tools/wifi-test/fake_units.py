#!/usr/bin/env python3
"""Pretend to be receiver units downloading their show from Designer's Wi-Fi programming server.

Each fake unit does what the receiver firmware does (Heltec Receiver, StorageManager.cpp
programmingTask): connect, send "GET /?id=N HTTP/1.1\\r\\nHost:x\\r\\n\\r\\n", wait for the first
byte, read lines until "Pkt_count: ", then read "Size: " lines until it has that many packets.
It then checks the show against the exported .pkt, so a wrong or cut-off reply is caught.

Timing profiles copy the firmware:
  today  first byte within 0.8 s; reply headers must arrive without a pause (as before F4/F5)
  new    first byte within 10 s (F4); headers may pause up to 2 s (F5)

Examples (server running on this PC):
  python fake_units.py single --port 9000 --id 222 --pkt show.pkt
  python fake_units.py load   --port 9000 --pkt show.pkt --units 150 --profile today
  python fake_units.py load   --port 9000 --pkt show.pkt --units 150 --profile new --stagger 20x500
  python fake_units.py load   ... --abort-fraction 0.1      (some units drop mid-download)
  python fake_units.py load   ... --idle-connections 20     (sockets that never send a request)

Exit code 0 only if every unit that was meant to succeed got its full, correct show.
Standard library only.
"""
import argparse
import json
import random
import select
import socket
import statistics
import sys
import threading
import time
import zipfile

PROFILES = {
    # connect: 8 tries x 500 ms in the firmware; first_byte: wait for the reply to start;
    # first_byte_poll: the firmware checks for the reply every 100 ms, so it notices the first byte
    # up to 100 ms late, and by then more of the reply has usually arrived;
    # header_gap: how long the header loop tolerates an empty buffer before giving up;
    # report: after the download, send "/done" or "/incomplete" like firmware F11
    "today": {"connect_s": 4.0, "first_byte_s": 0.8, "first_byte_poll_s": 0.1, "header_gap_s": 0.002,
              "report": False},
    "new":   {"connect_s": 4.0, "first_byte_s": 10.0, "first_byte_poll_s": 0.1, "header_gap_s": 2.0,
              "report": True},
}


def load_pkt(path):
    """Unit files of an exported .pkt (a zip, one entry per unit ID) as {id: bytes}."""
    with zipfile.ZipFile(path) as z:
        return {int(n): z.read(n) for n in z.namelist() if n.strip().isdigit()}


class Unit:
    def __init__(self, uid, args, expected):
        self.id = uid
        self.args = args
        self.expected = expected
        self.r = {"id": uid, "ok": False, "reason": "", "t_connect": None, "t_first_byte": None,
                  "t_total": None, "bytes": 0, "packets": 0, "pkt_count": None}

    def run(self):
        a = self.args
        prof = PROFILES[a.profile]
        try:
            if a.stagger:
                slots, step_ms = a.stagger
                time.sleep((self.id % slots) * step_ms / 1000.0)
            if a.join_ms:
                lo, hi = a.join_ms
                time.sleep(random.uniform(lo, hi) / 1000.0)
            t0 = time.perf_counter()
            s = socket.create_connection((a.host, a.port), timeout=prof["connect_s"])
        except Exception as e:  # noqa: BLE001 - report every failure the same way
            self.r["reason"] = "connect: %s" % e.__class__.__name__
            return self.r
        try:
            self.r["t_connect"] = time.perf_counter() - t0
            s.sendall(("GET /?id=%d HTTP/1.1\r\nHost:x\r\n\r\n" % self.id).encode("ascii"))
            r = self._read(s, t0, prof)
        except Exception as e:  # noqa: BLE001
            self.r["reason"] = "%s: %s" % (e.__class__.__name__, e)
            return self.r
        finally:
            s.close()
        if prof["report"] and (r["ok"] or r["reason"].startswith("closed after")):
            self._report(r["ok"])
        return r

    def _report(self, complete):
        """Firmware F11: tell the server the show was saved (or cut short), up to 3 tries."""
        req = ("GET /%s?id=%d&token=%d&packets=%d HTTP/1.1\r\nHost:x\r\nConnection: close\r\n\r\n"
               % ("done" if complete else "incomplete", self.id, self.args.token, self.r["packets"])).encode("ascii")
        for _ in range(3):
            try:
                with socket.create_connection((self.args.host, self.args.port), timeout=1.5) as rs:
                    rs.settimeout(2.0)
                    rs.sendall(req)
                    if rs.recv(64).startswith(b"HTTP/1.1 200"):
                        self.r["reported"] = True
                        return
            except Exception:  # noqa: BLE001
                pass
            time.sleep(0.3)
        self.r["reported"] = False

    def _wait(self, s, timeout):
        return bool(select.select([s], [], [], timeout)[0])

    def _read(self, s, t0, prof):
        a = self.args
        # Like the firmware: check, sleep first_byte_poll_s, check again, until first_byte_s is used up
        waited = 0.0
        while not self._wait(s, 0):
            if waited >= prof["first_byte_s"]:
                self.r["reason"] = "no reply within %.1f s" % prof["first_byte_s"]
                return self.r
            time.sleep(prof["first_byte_poll_s"])
            waited += prof["first_byte_poll_s"]
        self.r["t_first_byte"] = time.perf_counter() - t0
        buf = b""
        body = b""
        content_length = None
        in_headers = True
        pkt_count = None
        packets = 0
        abort_at = None
        if a.abort_fraction and random.random() < a.abort_fraction:
            abort_at = random.randint(1, max(1, len(self.expected or b"x") - 1))
            self.r["aborted_on_purpose"] = True
        last_data = time.perf_counter()
        received = 0
        while True:
            # Firmware-like header phase: an empty buffer before Pkt_count is fatal after header_gap_s
            limit = prof["header_gap_s"] if pkt_count is None else 15.0
            if b"\n" not in buf:
                if not self._wait(s, limit):
                    self.r["reason"] = ("could not find packet count (reply paused)" if pkt_count is None
                                        else "stalled mid-download")
                    break
                chunk = s.recv(4096)
                if not chunk:
                    if pkt_count is None:
                        self.r["reason"] = "closed before packet count"
                    elif packets < pkt_count:
                        self.r["reason"] = "closed after %d of %d packets" % (packets, pkt_count)
                    break
                received += len(chunk)
                buf += chunk
                if a.read_rate:
                    # Throttle like a slow unit writing every packet to flash
                    want = received / a.read_rate
                    spent = time.perf_counter() - last_data
                    if want > spent:
                        time.sleep(want - spent)
                if abort_at is not None and received >= abort_at:
                    self.r["reason"] = "aborted on purpose after %d bytes" % received
                    break
                continue
            line, buf = buf.split(b"\n", 1)
            if in_headers:
                if line.strip() == b"":
                    in_headers = False
                    continue
                if line.lower().startswith(b"content-length:"):
                    content_length = int(line.split(b":")[1])
                continue
            body += line + b"\n"
            text = line.strip()
            if text.startswith(b"Pkt_count: "):
                pkt_count = int(text[11:].split(b",")[0])
                self.r["pkt_count"] = pkt_count
            elif text.startswith(b"Size: ") and pkt_count is not None:
                packets += 1
                if packets >= pkt_count:
                    break
        self.r["t_total"] = time.perf_counter() - t0
        self.r["bytes"] = received
        self.r["packets"] = packets
        if self.r["reason"]:
            return self.r
        if pkt_count in (None, 0):
            self.r["reason"] = "invalid packet count"
        elif self.expected is not None and body != self.expected[:len(body)]:
            self.r["reason"] = "show differs from the .pkt export"
        elif self.expected is not None and packets != self.expected.count(b"\nSize: ") + self.expected.startswith(b"Size: "):
            self.r["reason"] = "packet count differs from the .pkt export"
        elif content_length is not None and self.expected is not None and content_length != len(self.expected):
            self.r["reason"] = "Content-Length %d, expected %d" % (content_length, len(self.expected))
        else:
            self.r["ok"] = True
        return self.r


def idle_sockets(args, n, stop):
    """Connections that never send a request, holding server threads the way a stuck unit would."""
    socks = []
    for _ in range(n):
        try:
            socks.append(socket.create_connection((args.host, args.port), timeout=4))
        except OSError:
            pass
    stop.wait()
    for s in socks:
        s.close()


def pct(values, p):
    if not values:
        return None
    values = sorted(values)
    return values[min(len(values) - 1, int(round(p / 100.0 * (len(values) - 1))))]


def run_units(args, ids, pkt):
    results = [None] * len(ids)
    threads = []
    stop_idle = threading.Event()
    idle = None
    if args.idle_connections:
        idle = threading.Thread(target=idle_sockets, args=(args, args.idle_connections, stop_idle), daemon=True)
        idle.start()
        time.sleep(0.5)

    def work(i, uid):
        results[i] = Unit(uid, args, pkt.get(uid) if pkt else None).run()

    t0 = time.perf_counter()
    for i, uid in enumerate(ids):
        t = threading.Thread(target=work, args=(i, uid), daemon=True)
        threads.append(t)
        t.start()
    for t in threads:
        t.join()
    wall = time.perf_counter() - t0
    stop_idle.set()
    return results, wall


def summarize(results, wall, args):
    ok = [r for r in results if r["ok"]]
    meant = [r for r in results if not r.get("aborted_on_purpose")]
    failed = [r for r in meant if not r["ok"]]
    reasons = {}
    for r in failed:
        reasons[r["reason"]] = reasons.get(r["reason"], 0) + 1
    fb = [r["t_first_byte"] for r in results if r["t_first_byte"] is not None]
    tot = [r["t_total"] for r in ok]
    summary = {
        "profile": args.profile, "units": len(results), "succeeded": len(ok),
        "failed": len(failed), "aborted_on_purpose": len(results) - len(meant),
        "reported_done": sum(1 for r in ok if r.get("reported")),
        "wall_s": round(wall, 2),
        "first_byte_s": {"median": pct(fb, 50), "p95": pct(fb, 95), "max": max(fb) if fb else None},
        "download_s": {"median": pct(tot, 50), "p95": pct(tot, 95), "max": max(tot) if tot else None},
        "failure_reasons": reasons,
    }
    for k in ("first_byte_s", "download_s"):
        summary[k] = {kk: (round(v, 3) if v is not None else None) for kk, v in summary[k].items()}
    return summary, failed


def parse_stagger(text):
    slots, step = text.lower().split("x")
    return int(slots), int(step)


def parse_range(text):
    lo, hi = text.split("-")
    return float(lo), float(hi)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("mode", choices=["single", "load"])
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=9000)
    p.add_argument("--pkt", help="exported .pkt the server is serving, to check every reply against")
    p.add_argument("--id", type=int, help="unit ID (single mode)")
    p.add_argument("--units", type=int, default=150, help="how many units at once (load mode)")
    p.add_argument("--profile", choices=sorted(PROFILES), default="new")
    p.add_argument("--stagger", type=parse_stagger, help="SLOTSxMS, e.g. 20x500 (firmware F3)")
    p.add_argument("--join-ms", type=parse_range, help="random Wi-Fi join time before connecting, e.g. 500-6000")
    p.add_argument("--read-rate", type=float, help="bytes per second each unit reads at (slow units)")
    p.add_argument("--abort-fraction", type=float, default=0.0, help="share of units that drop mid-download")
    p.add_argument("--idle-connections", type=int, default=0, help="extra sockets that never send a request")
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--token", type=int, default=0, help="token sent in the /done reports (new profile)")
    p.add_argument("--json", help="write the full per-unit results here")
    args = p.parse_args()
    random.seed(args.seed)

    pkt = load_pkt(args.pkt) if args.pkt else None
    if args.mode == "single":
        if args.id is None:
            p.error("single needs --id")
        ids = [args.id]
    else:
        if pkt:
            ids = sorted(pkt)
            # More units than the show has: reuse IDs, as if several units shared them
            ids = [ids[i % len(ids)] for i in range(args.units)]
        else:
            ids = list(range(args.units))
    results, wall = run_units(args, ids, pkt)
    summary, failed = summarize(results, wall, args)
    print(json.dumps(summary, indent=2))
    for r in failed[:10]:
        print("FAILED unit %d: %s" % (r["id"], r["reason"]))
    if args.json:
        with open(args.json, "w") as f:
            json.dump({"summary": summary, "units": results}, f, indent=1)
    sys.exit(0 if not failed else 1)


if __name__ == "__main__":
    main()
