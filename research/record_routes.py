#!/usr/bin/env python3
"""P5 fixtures: record provider /routes answers for random stop pairs, slimmed to what the planner comparison needs.
Usage: record_routes.py TIMETABLE.gz OUT.json [N] [SEED]"""
import gzip, json, math, random, sys, time, urllib.parse, urllib.request, concurrent.futures as cf
tt, out = sys.argv[1], sys.argv[2]; n = int(sys.argv[3]) if len(sys.argv) > 3 else 50; random.seed(int(sys.argv[4]) if len(sys.argv) > 4 else 7)
stops, calls = {}, {}
day = None
with gzip.open(tt, "rt") as f:
    for line in f:
        p = line.rstrip("\n").split("|")
        if p[0].startswith("PMTT1"): day = p[0].split()[1]
        elif p[0] == "S": stops[len(stops)] = (p[1], p[2], float(p[3]), float(p[4]))
        elif p[0] == "T":
            for c in p[6].split(","): calls[int(c.split(":")[0])] = calls.get(int(c.split(":")[0]), 0) + 1
def km(a, b): return math.hypot((a[2]-b[2])*111.3, (a[3]-b[3])*111.3*math.cos(math.radians(51.7)))
cands = [i for i, c in calls.items() if c >= 25 and km(stops[i], (0, 0, 51.7189, 8.7575)) < 18]
print(len(cands), "candidate stops")
Q = {"tenant": "pader", "bundleIdentifier": "de.ivanto.padersprinter", "appVersion": "Android 15---8.7.8-9872"}
def ask(job):
    a, b, hhmm = job
    q = {**Q, "originType": "stop", "originID": stops[a][0], "destinationType": "stop", "destinationID": stops[b][0], "dateType": "0",
         "date": f"{day}T{hhmm}:00", "maxChanges": "2", "showWalkway": "true", "interchange": "true", "indoor360": "false"}
    for attempt in range(4):
        try:
            with urllib.request.urlopen("https://service.ivanto.de/srs/api/v1/routes?" + urllib.parse.urlencode(q), timeout=60) as r:
                routes = json.load(r)["routes"]
            slim = []
            for x in routes:
                if x.get("impossible"): continue
                rides = [(p["shortName"], p["stations"][0]["id"], p["departureDate"][11:16], p["stations"][-1]["id"], p["arrivalDate"][11:16])
                         for p in x["partialRoutes"] if p.get("clazz") != "walkway"]
                slim.append({"changes": x["changes"], "dep": x["departureDate"][11:16], "arr": x["arrivalDate"][11:16], "rides": rides,
                             "walkOnly": not rides})
            return {"from": stops[a][0], "to": stops[b][0], "fromName": stops[a][1], "toName": stops[b][1], "at": hhmm, "routes": slim}
        except Exception as e:
            time.sleep(1 + attempt)
    return None
jobs = []
while len(jobs) < n:
    a, b = random.sample(cands, 2)
    if km(stops[a], stops[b]) < 1.5: continue
    jobs.append((a, b, f"{random.randint(6, 20):02d}:{random.choice(['00','10','20','30','40','50'])}"))
with cf.ThreadPoolExecutor(2) as ex: res = [r for r in ex.map(ask, jobs) if r]
json.dump({"day": day, "samples": res}, open(out, "w"), separators=(",", ":"))
print(len(res), "samples recorded")
