# Research notes: fast connection search (P1 to P6)

Scripts here produce the data the on-device planner uses. Nothing in `research/` ships in the app except the generated timetables in `app/src/main/assets/timetables`.

| File | Purpose |
|---|---|
| `crawl_day.py` | P4: crawls one day of `departuresinfo` boards (hub, then line termini, then busy interior stops) and writes a PMTT1 timetable. Measures requests, bytes, time. |
| `gtfs_to_pmtt.py` | P4: converts the gtfs.de feeds `nv_free` and `rv_free` (DELFI, CC BY 4.0) into per-day PMTT1 files for the region, mapping GTFS stops to provider stop ids by name and position. Rerun it when the assets run out (14 days from 2026-11-02). |
| `record_routes.py` | P5: records provider `/routes` answers for random stop pairs into `fixtures/routes-*.json`. |
| `fixtures/` | `tt-2026-11-03.gz` (crawled, 40 stops), `tt-gtfs-2026-11-03.gz` (GTFS), `routes-2026-11-03.json` (58 provider answers). Used by `PlannerFixtureTest`. |

## P4 measurements (2026-11-02)

* Crawling one day for 40 stops: 393 to 464 requests, 163 to 202 MB, about 3 minutes when the server is healthy; 11k merged trips, 0.75 MB compressed. A board request is about 0.5 MB whatever the stop, and no query parameter shrinks it (`limit`, `count`, `maxResults`, `size`, `lineStations`, `withRoute` were tried).
* A crawl cannot see lines that touch no crawled stop. Against the 58 recorded provider answers only 48% of the provider's first three connections had all their rides in the crawled timetable. Server was also slow (10 to 35 s, 502) after about 1000 crawl requests.
* `tripCode` is not unique per line and day (724 of 13k codes map to more than one run); trips are therefore merged by shared (line, tripCode, stop, time).
* The provider times are truncated minutes; GTFS seconds must be floored, not rounded.
* GTFS (gtfs.de nv_free + rv_free, 283 MB download, licence CC BY 4.0, attribution DELFI e.V. / gtfs.de) covers the region fully: 16.6k trips per weekday. Decision: GTFS is the base; the on-device crawler stays as a fallback for days outside the bundled window and runs only on unmetered networks while charging.

## P5 result

`PlannerFixtureTest` prints the numbers. On 58 samples (168 provider connections): median planner time 13 ms, max 34 ms; 28% exact match, 72% equal or better (a local connection leaves no earlier, arrives no later, needs no more changes). The plan's 95% exact-match target is not reachable: the provider lists alternatives that are neither faster nor simpler, and picks other equal-arrival variants. That is why the UI treats the local answer as a preview and the provider answer replaces it.
