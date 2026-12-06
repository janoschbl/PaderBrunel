#!/usr/bin/env python3
"""P4 (open dataset): turn gtfs.de feeds (DELFI, CC BY 4.0) into per-day PMTT1 timetables for the Padersprinter region.
Usage: gtfs_to_pmtt.py API_STOPS.gz START_DATE DAYS OUT_DIR FEED_DIR [FEED_DIR ...]
API_STOPS is any PMTT1 file written by crawl_day.py/TimetableCrawler: it supplies the provider's stop ids and
names, so GTFS stops can be mapped to them by name and position (the feeds carry no provider ids)."""
import csv, gzip, math, os, re, sys, datetime as dt, collections
api_file, start, days, out_dir, *feeds = sys.argv[1:]
start = dt.date.fromisoformat(start); days = int(days)
dates = [start + dt.timedelta(d) for d in range(-1, days)]          # one day before: its trips run past midnight
BB = (51.40, 52.05, 8.25, 9.25)                                       # region around Paderborn
os.makedirs(out_dir, exist_ok=True)

api = []                                                              # (id, name, lat, lon)
line_names = collections.defaultdict(collections.Counter)             # short name -> provider line name / type
with gzip.open(api_file, "rt") as f:
    f.readline()
    for l in f:
        p = l.rstrip("\n").split("|")
        if p[0] == "S": api.append((p[1], p[2], float(p[3]), float(p[4])))
        elif p[0] == "T": line_names[p[2]][(p[3], p[4])] += 1
cell = 0.002
agrid = collections.defaultdict(list)
for a in api: agrid[(int(a[2] / cell), int(a[3] / cell))].append(a)
def norm(s):
    s = s.lower().replace("hauptbahnhof", "hbf").replace("bahnhof", "bf").replace("straße", "str").replace("strasse", "str").replace("str.", "str")
    return " ".join(sorted(w for w in re.sub(r"[^a-zäöüß0-9]+", " ", s).split()))
def match_api(name, la, lo):
    # the provider's coordinates for one stop vary by up to a few hundred metres between its platforms
    best = None; n = norm(name)
    for dx in range(-3, 4):
        for dy in range(-3, 4):
            for a in agrid.get((int(la / cell) + dx, int(lo / cell) + dy), []):
                d = math.hypot((a[2] - la) * 111320, (a[3] - lo) * 111320 * math.cos(math.radians(la)))
                if d <= 450 and norm(a[1]) == n and (best is None or d < best[0]): best = (d, a)
    return best[1] if best else None

def mins(t):
    h, m, s = t.split(":"); return int(h) * 60 + int(m)   # the provider shows truncated minutes

trips_by_day = {d: [] for d in dates}       # date -> list of (line, short, lineName, type, dest, [(stopKey, minute)])
stop_info = {}                              # stopKey -> (name, lat, lon)
stats = collections.Counter()

for feed in feeds:
    tag = os.path.basename(feed.rstrip("/"))
    stops = {}
    with open(f"{feed}/stops.txt", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            la, lo = float(r["stop_lat"]), float(r["stop_lon"])
            if BB[0] <= la <= BB[1] and BB[2] <= lo <= BB[3]: stops[r["stop_id"]] = (r["stop_name"], la, lo, r["parent_station"])
    key_of = {}; parent_key = {}
    for sid, (name, la, lo, parent) in stops.items():
        group = parent or sid                                           # platforms share their station's identity
        if group not in parent_key:
            pn, pla, plo = (stops[parent][0], stops[parent][1], stops[parent][2]) if parent in stops else (name, la, lo)
            a = match_api(pn, pla, plo)
            if a: parent_key[group] = a[0]; stop_info.setdefault(a[0], (a[1], pla, plo)); stats["mapped"] += 1
            else:
                k = f"g{tag}{group}"; parent_key[group] = k; stop_info.setdefault(k, (pn, pla, plo)); stats["unmapped"] += 1
        key_of[sid] = parent_key[group]
    routes = {r["route_id"]: r for r in csv.DictReader(open(f"{feed}/routes.txt", encoding="utf-8"))}
    # services
    active = collections.defaultdict(set)                             # service -> dates
    wd = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
    if os.path.exists(f"{feed}/calendar.txt"):
        for r in csv.DictReader(open(f"{feed}/calendar.txt", encoding="utf-8")):
            s0 = dt.datetime.strptime(r["start_date"], "%Y%m%d").date(); s1 = dt.datetime.strptime(r["end_date"], "%Y%m%d").date()
            for d in dates:
                if s0 <= d <= s1 and r[wd[d.weekday()]] == "1": active[r["service_id"]].add(d)
    for r in csv.DictReader(open(f"{feed}/calendar_dates.txt", encoding="utf-8")):
        d = dt.datetime.strptime(r["date"], "%Y%m%d").date()
        if d in trips_by_day:
            (active[r["service_id"]].add if r["exception_type"] == "1" else active[r["service_id"]].discard)(d)
    trips = {}
    for r in csv.DictReader(open(f"{feed}/trips.txt", encoding="utf-8")):
        if active.get(r["service_id"]): trips[r["trip_id"]] = (r["route_id"], r["service_id"])
    print(tag, "stops", len(stops), "active trips", len(trips), flush=True)

    cur, rows = None, []
    def flush():
        if cur is None or cur not in trips or not rows: return
        calls = []
        for seq, arr, dep, sid, head in sorted(rows):
            if sid in key_of:
                k = key_of[sid]
                if calls and calls[-1][0] == k: continue
                calls.append((k, mins(dep or arr), mins(arr or dep)))
        if len(calls) < 2: return
        # one time per call: departure, except the last stop where the vehicle arrives
        seq_ = [(k, d) for k, d, _ in calls[:-1]] + [(calls[-1][0], calls[-1][2])]
        for i in range(1, len(seq_)):                                  # keep time monotone
            if seq_[i][1] < seq_[i - 1][1]: seq_[i] = (seq_[i][0], seq_[i - 1][1])
        route = routes[trips[cur][0]]
        short = route["route_short_name"]
        ln, ty = (line_names[short].most_common(1)[0][0] if short in line_names else ("", "2" if route["route_type"] == "2" else "3"))
        dest = rows[0][4] or stop_info.get(seq_[-1][0], ("",))[0]
        stats["trips"] += 1
        for d in active[trips[cur][1]]:
            trips_by_day[d].append(("gtfs:" + route["route_id"], short, ln, ty, dest, seq_))
    with open(f"{feed}/stop_times.txt", encoding="utf-8") as f:
        f.readline()
        for line in f:
            tid = line[:line.index(",")]
            if tid != cur:
                flush(); cur, rows = tid, []
            if tid not in trips: continue
            p = line.rstrip("\n").split(",", 5)
            rows.append((int(p[4]), p[1], p[2], p[3], p[5].strip('"') if len(p) > 5 else ""))
    flush()
    print(tag, "done", dict(stats), flush=True)

import hashlib
index = []
written = {}
for d in dates[1:]:
    todays = list(trips_by_day[d])
    for line, short, ln, ty, dest, seq in trips_by_day[d - dt.timedelta(1)]:   # the after-midnight part of yesterday's trips
        late = [(k, m - 1440) for k, m in seq if m >= 1440]
        if len(late) >= 2: todays.append((line, short, ln, ty, dest, late))
    todays = [t for t in todays if t[5][0][1] < 1700]
    used = sorted({k for t in todays for k, _ in t[5]}); idx = {k: i for i, k in enumerate(used)}
    body = []
    for k in used:
        n, la, lo = stop_info[k]; body.append(f"S|{k}|{n.replace('|', ' ')}|{la:.5f}|{lo:.5f}\n")
    for line, short, ln, ty, dest, seq in sorted(todays, key=lambda t: (t[0], t[5][0][1], t[1])):
        body.append("T|%s|%s|%s|%s|%s|%s\n" % (line, short, ln.replace("|", " "), ty, dest.replace("|", " "), ",".join(f"{idx[k]}:{m}" for k, m in seq)))
    text = "".join(body); h = hashlib.sha1(text.encode()).hexdigest()[:8]
    name = f"timetable-{h}.tt"   # not .gz: the Android build unpacks .gz assets
    if h not in written:
        with gzip.GzipFile(f"{out_dir}/{name}", "wb", mtime=0) as f: f.write(("PMTT1 *\n" + text).encode())
        written[h] = (len(todays), len(used), os.path.getsize(f"{out_dir}/{name}") // 1024)
    index.append(f"{d} {name}\n")
    print(d, name, written[h], flush=True)
open(f"{out_dir}/index.txt", "w").write("".join(index))
print("distinct files", len(written), "total KB", sum(v[2] for v in written.values()))
