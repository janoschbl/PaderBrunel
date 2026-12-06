#!/usr/bin/env python3
"""P4: crawl one day of departure boards, starting at a hub and following line termini.
Usage: crawl_day.py YYYY-MM-DD OUT.json [MAX_STOPS]. Records size, request count, duration, tripCode uniqueness."""
import json, sys, time, urllib.request, urllib.parse, concurrent.futures as cf, threading
B = "https://service.ivanto.de/srs/api/v1/departuresinfo"
Q = {"tenant": "pader", "bundleIdentifier": "de.ivanto.padersprinter", "appVersion": "Android 15---8.7.8-9872", "sortBy": "departureDate"}
day, out = sys.argv[1], sys.argv[2]
max_stops = int(sys.argv[3]) if len(sys.argv) > 3 else 60
RADIUS_KM = float(sys.argv[4]) if len(sys.argv) > 4 else 25.0
stats = {"requests": 0, "bytes": 0, "failed": 0, "retries": 0}
lock = threading.Lock()
trips = {}      # group id -> trip
index = {}
stops = {}      # id -> name

def fetch(stop, when):
    url = B + "?" + urllib.parse.urlencode({**Q, "stationID": stop, "date": when})
    for attempt in range(8):
        try:
            with urllib.request.urlopen(url, timeout=45) as r:
                body = r.read()
            with lock:
                stats["requests"] += 1; stats["bytes"] += len(body)
            return json.loads(body)["departures"]
        except Exception:
            with lock: stats["retries"] += 1
            time.sleep(1.5 * (attempt + 1))
    with lock: stats["failed"] += 1
    return []

def crawl_stop(stop):
    t = f"{day}T03:00:00"; end = f"{day}T27:00"; seen = 0; termini = set()
    last_t = None
    while True:
        deps = fetch(stop, t)
        if not deps: break
        for d in deps:
            r = d.get("route") or {}
            legs = r.get("partialRoutes") or []
            if len(legs) != 1: continue
            st = legs[0]["stations"]
            seq = [(s["id"], s["name"], s["date"], s.get("latitude"), s.get("longitude")) for s in st]
            with lock:
                for i, n, _, la, lo in seq: stops[i] = (n, la, lo)
                # partial lists of one trip share (line, tripCode, stop, time); keep the longest
                keys = [(d.get("lineId"), d.get("tripCode"), q[0], q[2]) for q in seq]
                g = next((index[k] for k in keys if k in index), None)
                if g is None: g = len(trips); trips[g] = None
                if trips[g] is None or len(seq) > len(trips[g]["stops"]):
                    for k in keys: index[k] = g
                    trips[g] = {"line": d.get("lineId"), "short": d.get("shortName"), "name": d.get("lineName"), "type": d.get("type"),
                                  "trip": d.get("tripCode"), "dest": d.get("destination"), "stops": seq}
            import math
            la, lo = seq[-1][3], seq[-1][4]
            if la and math.hypot((la-51.7189)*111.3, (lo-8.7575)*111.3*math.cos(math.radians(51.7))) <= RADIUS_KM:
                termini.add(d.get("destinationID"))
            seen += 1
        lastdep = deps[-1]["departureDate"][:16]
        if lastdep == last_t or lastdep[:10] != day and lastdep[:10] > day: break
        last_t = lastdep
        t = lastdep[:16] + ":00"
        if lastdep[:10] > day: break
    return termini

t0 = time.time()
import math
def near_center(la, lo, km): return la and math.hypot((la-51.7189)*111.3, (lo-8.7575)*111.3*math.cos(math.radians(51.7))) <= km
INTERIOR_KM = float(sys.argv[5]) if len(sys.argv) > 5 else 8.0
todo = ["23207000"]; done = set(); order = []
with cf.ThreadPoolExecutor(2) as ex:
    while len(done) < max_stops:
        # round = up to 3 line termini (completes trips) + up to 3 busy interior stops (finds lines nobody has seen yet)
        batch = []
        while todo and len(batch) < 3:
            s = todo.pop(0)
            if s not in done: batch.append(s)
        passes = {}
        with lock:
            for t in trips.values():
                if t:
                    for q in t["stops"]: passes[q[0]] = passes.get(q[0], 0) + 1
        interior = sorted((s for s in passes if s not in done and s not in batch and near_center(stops[s][1], stops[s][2], INTERIOR_KM)), key=lambda s: -passes[s])
        if INTERIOR_KM > 0: batch += interior[:3]
        if not batch: break
        batch = batch[: max_stops - len(done)]
        done.update(batch)
        for s, res in zip(batch, ex.map(crawl_stop, batch)):
            order.append(s)
            todo += [x for x in res if x and x not in done and x not in todo]
        print(f"stops={len(done)} trips={len(trips)} req={stats['requests']} MB={stats['bytes']/1e6:.1f} t={time.time()-t0:.0f}s", flush=True)
import gzip, datetime
def minute(iso):  # minutes after 00:00 of `day`, local time; the offset suffix is dropped
    dt = datetime.datetime.strptime(iso[:16], "%Y-%m-%dT%H:%M")
    return int((dt - datetime.datetime.strptime(day, "%Y-%m-%d")).total_seconds() // 60)
vals = [t for t in trips.values() if t]
used = sorted({q[0] for t in vals for q in t["stops"]}); idx = {s: i for i, s in enumerate(used)}
with gzip.open(out, "wt") as f:
    f.write(f"PMTT1 {day}\n")
    for s in used:
        n, la, lo = stops[s]; f.write(f"S|{s}|{n.replace('|',' ')}|{la:.5f}|{lo:.5f}\n")
    for t in vals:
        f.write("T|%s|%s|%s|%s|%s|%s\n" % (t["line"], t["short"] or "", (t["name"] or "").replace("|", " "), t["type"], (t["dest"] or "").replace("|", " "),
                ",".join(f"{idx[q[0]]}:{minute(q[2])}" for q in t["stops"])))
trips = {i: t for i, t in enumerate(vals)}
import os
print(json.dumps({**stats, "seconds": round(time.time() - t0), "mergedTrips": len(trips), "stopsKnown": len(stops), "crawledStops": len(order),
"fileBytes": os.path.getsize(out)}))
