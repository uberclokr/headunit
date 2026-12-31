#!/usr/bin/env python3
"""Overture Maps places -> Helm offline search index (SQLite FTS5).

    build_places_db.py <REGION> <out.db>      REGION: OREGON | OR_WA_ID | US_CA

Pulls straight from Overture's public S3 bucket (no key, no account) with
DuckDB bbox pushdown, so even the US+Canada extract downloads only the North
American row groups. Auto-targets the newest monthly release. Measured on
2026-12-16.0: Oregon 352k places / 29 MB; US+CA 23.1M places / ~1.9 GB
(83 B/place: microdegree int coords, FTS5 detail=none).

Schema-drift warning: Overture renames columns across major releases (the
2026-09 release replaced `categories` with `taxonomy`). When a new release
breaks the SELECT below, fix it here — it fails on the workstation, never on
the truck. License: CDLA-Permissive 2.0 (no attribution callback needed).
"""
import duckdb, sqlite3, os, re, sys, time, urllib.request

REGION, OUT = sys.argv[1], sys.argv[2]
FILTERS = {
    "OREGON":   "bbox.xmin > -124.70 AND bbox.xmax < -116.45 AND bbox.ymin > 41.99 AND bbox.ymax < 46.30",
    "OR_WA_ID": "bbox.xmin > -124.90 AND bbox.xmax < -111.04 AND bbox.ymin > 41.99 AND bbox.ymax < 49.01",
    "US_CA":    "bbox.xmin > -170 AND bbox.xmax < -50 AND bbox.ymin > 24 AND bbox.ymax < 83 "
                "AND addresses[1].country IN ('US','CA')",
}
if REGION not in FILTERS:
    sys.exit(f"unknown region {REGION!r} — one of {list(FILTERS)}")

LIST_URL = ("https://overturemaps-us-west-2.s3.us-west-2.amazonaws.com/"
            "?list-type=2&prefix=release/&delimiter=/")
releases = re.findall(r"<Prefix>release/([\d.-]+)/</Prefix>",
                      urllib.request.urlopen(LIST_URL).read().decode())
RELEASE = sorted(releases)[-1]
SRC = f"s3://overturemaps-us-west-2/release/{RELEASE}/theme=places/type=place/*"
print(f"building {REGION} from Overture {RELEASE}", flush=True)

if os.path.exists(OUT):
    os.remove(OUT)
t0 = time.time()
# Create the schema with sqlite3, NOT through DuckDB's sqlite extension:
# DuckDB maps INTEGER -> BIGINT, and "BIGINT PRIMARY KEY" is not a rowid
# alias in SQLite — ids stay NULL and the external-content FTS indexes
# nothing. Only the literal spelling "INTEGER PRIMARY KEY" aliases rowid.
pre = sqlite3.connect(OUT)
pre.execute("""CREATE TABLE place(
  id INTEGER PRIMARY KEY, name TEXT NOT NULL, cat TEXT,
  lat INTEGER, lon INTEGER, city TEXT, region TEXT, conf INTEGER)""")
pre.commit(); pre.close()

con = duckdb.connect()
con.execute("INSTALL httpfs; LOAD httpfs; INSTALL sqlite; LOAD sqlite; "
            "SET s3_region='us-west-2';")
con.execute(f"ATTACH '{OUT}' AS s (TYPE sqlite)")
con.execute(f"""
INSERT INTO s.place(name,cat,lat,lon,city,region,conf)
SELECT names.primary, taxonomy.primary,
       CAST(bbox.ymin*1000000 AS INTEGER), CAST(bbox.xmin*1000000 AS INTEGER),
       addresses[1].locality, addresses[1].region,
       CAST(coalesce(confidence,0)*100 AS INTEGER)
FROM read_parquet('{SRC}', hive_partitioning=1)
WHERE {FILTERS[REGION]} AND names.primary IS NOT NULL
""")
con.execute("DETACH s")
print(f"extract done in {time.time()-t0:.0f}s — indexing", flush=True)

s = sqlite3.connect(OUT)
s.executescript("""
PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
CREATE VIRTUAL TABLE place_fts USING fts5(
  name, city, content='place', content_rowid='id',
  tokenize='unicode61', detail='none', columnsize=0);
INSERT INTO place_fts(place_fts) VALUES('rebuild');
INSERT INTO place_fts(place_fts) VALUES('optimize');
CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
""")
n = s.execute("SELECT count(*) FROM place").fetchone()[0]
s.execute("INSERT INTO meta VALUES('region',?),('release',?),('places',?),"
          "('built',datetime('now'))", (REGION, RELEASE, str(n)))
s.commit()
s.execute("VACUUM")
s.commit()

# Self-check: ids must be real (rowid-aliased) and the FTS must actually
# match — guards both the DuckDB DDL trap above and future schema drift.
ids = s.execute("SELECT min(id), max(id) FROM place").fetchone()
fts = s.execute("SELECT count(*) FROM place_fts JOIN place p ON p.id = place_fts.rowid "
                "WHERE place_fts MATCH '\"main\"*' LIMIT 1").fetchone()[0]
s.close()
if ids[0] is None or fts == 0:
    sys.exit(f"SELF-CHECK FAILED (ids={ids}, fts_main={fts}) — index is broken, not shipping")
print(f"{REGION}: {n:,} places, {os.path.getsize(OUT)/1e9:.2f} GB, "
      f"total {time.time()-t0:.0f}s — self-check OK")
