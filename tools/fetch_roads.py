#!/usr/bin/env python3
"""Downloads the roads around every camera, for tools/build_cameras.py.

Source: Overture Maps "transportation/segment" (built from OpenStreetMap), read straight from its public
storage with range requests, so only the parts covering Taiwan are transferred (about half a minute).

Usage:   python3 tools/fetch_roads.py official.csv roads.pkl [release]
Needs:   pip install pyarrow requests shapely
The official CSV is the National Police Agency list, https://data.gov.tw/dataset/7320
"""
import csv, io, pickle, re, sys, time
from concurrent.futures import ThreadPoolExecutor

import pyarrow.compute as pc
import pyarrow.parquet as pq
import requests

BASE = "https://overturemaps-us-west-2.s3.amazonaws.com/"
CELL = 0.03
COLS = ['id', 'geometry', 'subtype', 'class', 'subclass', 'names', 'routes', 'road_flags', 'level_rules',
        'access_restrictions', 'speed_limits', 'connectors', 'bbox']
DRIVE = {'motorway', 'trunk', 'primary', 'secondary', 'tertiary', 'residential', 'unclassified', 'living_street', 'service'}
http = requests.Session()


class Remote(io.RawIOBase):
    """A remote file read piece by piece."""
    def __init__(self, key, size):
        self.url, self.size, self.pos = BASE + key, size, 0

    def readable(self): return True
    def seekable(self): return True
    def tell(self): return self.pos

    def seek(self, off, whence=0):
        self.pos = off if whence == 0 else self.pos + off if whence == 1 else self.size + off
        return self.pos

    def read(self, n=-1):
        if n < 0:
            n = self.size - self.pos
        if n == 0 or self.pos >= self.size:
            return b""
        end = min(self.size, self.pos + n) - 1
        for attempt in range(5):
            try:
                r = http.get(self.url, headers={"Range": f"bytes={self.pos}-{end}"}, timeout=120)
                r.raise_for_status()
                break
            except Exception:
                if attempt == 4:
                    raise
                time.sleep(2)
        self.pos = end + 1
        return r.content

    def readinto(self, b):
        d = self.read(len(b))
        b[:len(d)] = d
        return len(d)


def latest_release():
    t = http.get(BASE + "?list-type=2&prefix=release/&delimiter=/", timeout=60).text
    return sorted(re.findall(r"<Prefix>release/([^<]+)/</Prefix>", t))[-1]


def keys(release):
    prefix = f"release/{release}/theme=transportation/type=segment/"
    t = http.get(BASE + "?list-type=2&prefix=" + prefix, timeout=60).text
    return [(k, int(s)) for k, s in re.findall(r"<Key>([^<]*)</Key>.*?<Size>(\d+)</Size>", t)]


def main(csv_path, out_path, release=None):
    pts = []
    for r in csv.DictReader(io.StringIO(open(csv_path, encoding='utf-8-sig').read())):
        try:
            lat, lon = float(r['Latitude']), float(r['Longitude'])
        except (TypeError, ValueError):
            continue
        if 21 < lat < 27 and 116 < lon < 123:
            pts.append((lat, lon))
    cells = set()
    for lat, lon in pts:
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                cells.add((int(lon / CELL) + dx, int(lat / CELL) + dy))
    x0, x1 = min(p[1] for p in pts) - 0.05, max(p[1] for p in pts) + 0.05
    y0, y1 = min(p[0] for p in pts) - 0.05, max(p[0] for p in pts) + 0.05

    def one(ks):
        k, size = ks
        out = []
        f = pq.ParquetFile(Remote(k, size), pre_buffer=True)
        md = f.metadata
        names = [md.schema.column(i).path for i in range(md.num_columns)]
        ix = {n: names.index('bbox.' + n) for n in ('xmin', 'xmax', 'ymin', 'ymax')}
        for g in range(md.num_row_groups):
            st = {n: md.row_group(g).column(i).statistics for n, i in ix.items()}
            if all(v is not None and v.has_min_max for v in st.values()) and (
                    st['xmax'].max < x0 or st['xmin'].min > x1 or st['ymax'].max < y0 or st['ymin'].min > y1):
                continue
            t = f.read_row_group(g, columns=COLS)
            b = t['bbox'].combine_chunks()
            m = pc.and_(pc.and_(pc.less_equal(b.field('xmin'), x1), pc.greater_equal(b.field('xmax'), x0)),
                        pc.and_(pc.less_equal(b.field('ymin'), y1), pc.greater_equal(b.field('ymax'), y0)))
            for r in t.filter(pc.and_(m, pc.equal(t['subtype'], 'road'))).to_pylist():
                bb = r.pop('bbox')
                if r['class'] in DRIVE and any(
                        (cx, cy) in cells
                        for cx in range(int(bb['xmin'] / CELL), int(bb['xmax'] / CELL) + 1)
                        for cy in range(int(bb['ymin'] / CELL), int(bb['ymax'] / CELL) + 1)):
                    out.append(r)
        return out

    release = release or latest_release()
    rows = []
    with ThreadPoolExecutor(12) as ex:
        for part in ex.map(one, keys(release)):
            rows += part
    pickle.dump(rows, open(out_path, 'wb'))
    print(f"release {release}: {len(rows)} road segments near {len(pts)} cameras -> {out_path}")


if __name__ == '__main__':
    main(*sys.argv[1:4])
