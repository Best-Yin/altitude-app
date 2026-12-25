#!/usr/bin/env python3
"""Builds cameras.json: the official camera list, each camera placed on its road.

For every camera this finds the road it stands on in a road map, decides which direction(s) of travel it
watches, and traces that road backwards from the camera. The app warns only while the car is on one of those
traced approach lines and driving along it, instead of guessing from a straight line and a compass word.

Inputs:  the official CSV (National Police Agency, data.gov.tw dataset 7320) and the road extract made by
         tools/fetch_roads.py (Overture Maps transportation segments, which come from OpenStreetMap).
Usage:   python3 tools/build_cameras.py official.csv roads.pkl [cameras.json] [report.md]
"""
import csv, io, json, math, pickle, re, sys, collections, datetime
import shapely.wkb

TRACE_M = 2100          # how far back along the road to trace (the app's longest warning distance is 2000)
SEARCH_M = 120          # how far from the stated coordinates a camera's road may be
KY = 110540.0
COMPASS = {'北': 0, '東北': 45, '東': 90, '東南': 135, '南': 180, '西南': 225, '西': 270, '西北': 315}
CN = {'一': '1', '二': '2', '三': '3', '四': '4', '五': '5', '六': '6', '八': '8', '十': '10'}
MINOR = {'alley', 'parking_aisle', 'driveway'}


def adiff(a, b):
    return abs(((a - b + 540) % 360) - 180)


# ---------- official list ----------

def read_official(path):
    text = open(path, encoding='utf-8-sig').read()
    rows = list(csv.DictReader(io.StringIO(text)))
    cams, seen = [], set()
    for r in rows:
        try:
            lat, lon = float(r['Latitude']), float(r['Longitude'])
        except (TypeError, ValueError):
            continue
        if not (21 < lat < 27 and 116 < lon < 123):
            continue
        direct = (r['direct'] or '').strip()
        limit = (r['limit'] or '').strip()
        key = (round(lat, 5), round(lon, 5), direct)
        if key in seen:
            continue
        seen.add(key)
        cams.append({'lat': round(lat, 6), 'lon': round(lon, 6), 'limit': int(limit) if limit.isdigit() else None,
                     'direct': direct, 'addr': (r['CityName'] or '').strip() + (r['Address'] or '').strip(),
                     'section': 1 if '區間' in direct or '區間' in (r['Address'] or '') else 0})
    cams.sort(key=lambda c: (c['lat'], c['lon']))
    return cams


def wanted_direction(direct, addr):
    """('both'|'toward'|'unknown', compass degrees or None) from the official direction wording."""
    t = re.sub(r'[（(][^）)]*[）)]', '', direct).replace(' ', '')
    t = re.sub(r'區間測速|車道|方向', '', t)
    if re.search(r'雙向|南北向?$|東西向?$|\d', t) or not t:
        if not t:
            m = re.search(r'[（(]往([東西南北])[）)]', addr)
            if m:
                return 'toward', COMPASS[m.group(1)]
            return 'unknown', None
        return 'both', None
    d = '(東北|東南|西南|西北|北|東|南|西)'
    m = re.fullmatch(d + '[向往至到]' + d, t)
    if m:
        return 'toward', COMPASS[m.group(2)]
    m = re.fullmatch('往' + d, t)
    if m:
        return 'toward', COMPASS[m.group(1)]
    m = re.fullmatch('(北上|南下|東行|西行)', t)
    if m:
        return 'toward', {'北上': 0, '南下': 180, '東行': 90, '西行': 270}[m.group(1)]
    m = re.fullmatch(d + '向', t)
    if m:
        return 'lane', COMPASS[m.group(1)]   # "南向": the southbound lanes (checked against the data, see report)
    return 'unknown', None


# ---------- road map ----------

class Seg:
    __slots__ = ('i', 'pts', 'cls', 'sub', 'name', 'refs', 'fwd', 'bwd', 'bridge', 'conns', 'closed', 'speed', 'routes')


def load_roads(path):
    rows = pickle.load(open(path, 'rb'))
    segs = []
    for r in rows:
        g = shapely.wkb.loads(r['geometry'])
        if g.geom_type != 'LineString':
            continue
        s = Seg()
        s.i = len(segs)
        s.pts = list(g.coords)
        s.cls, s.sub = r['class'], r['subclass']
        s.name = (r['names'] or {}).get('primary') or ''
        s.refs, s.routes = set(), ''
        for x in r['routes'] or []:
            net, ref = (x.get('network') or '').lower(), x.get('ref')
            s.routes += (x.get('name') or '')
            if not ref:
                continue
            kind = ('freeway' if 'freeway' in net else 'prov' if 'prov' in net or 'express' in net
                    else 'county' if 'county' in net or 'city' in net else 'local')
            s.refs.add((kind, ref))
        s.fwd = s.bwd = True
        s.closed = False
        rules = r['access_restrictions'] or []
        reopened = any(a['access_type'] == 'allowed' for a in rules)
        for a in rules:
            w = a['when'] or {}
            modes = w.get('mode') or []
            if a['access_type'] != 'denied' or (modes and not {'car', 'motor_vehicle', 'vehicle'} & set(modes)) or w.get('using'):
                continue
            if w.get('heading') == 'backward':
                s.bwd = False
            elif w.get('heading') == 'forward':
                s.fwd = False
            elif not w.get('during') and not modes and not reopened:
                s.closed = True
        b = sum(x['between'][1] - x['between'][0] if x.get('between') else 1.0
                for x in r['road_flags'] or [] if 'is_bridge' in (x.get('values') or []))
        s.bridge = b > 0.5
        s.speed = None
        for x in r['speed_limits'] or []:
            if x.get('max_speed') and x['max_speed'].get('unit') == 'km/h':
                s.speed = x['max_speed']['value']
        s.conns = sorted((c['at'], c['connector_id']) for c in r['connectors'] or [])
        segs.append(s)
    grid = collections.defaultdict(list)
    at = collections.defaultdict(list)
    for s in segs:
        xs, ys = [p[0] for p in s.pts], [p[1] for p in s.pts]
        for cx in range(int(min(xs) / CELL), int(max(xs) / CELL) + 1):
            for cy in range(int(min(ys) / CELL), int(max(ys) / CELL) + 1):
                grid[(cx, cy)].append(s.i)
        for a, cid in s.conns:
            at[cid].append((s.i, a))
    return segs, grid, at


CELL = 0.002


class Local:
    """Metres east/north of a reference point."""
    def __init__(self, lon, lat):
        self.lon, self.lat, self.kx = lon, lat, 111320.0 * math.cos(math.radians(lat))

    def xy(self, p):
        return ((p[0] - self.lon) * self.kx, (p[1] - self.lat) * KY)

    def ll(self, p):
        return (self.lon + p[0] / self.kx, self.lat + p[1] / KY)


def lengths(xy):
    out = [0.0]
    for a, b in zip(xy, xy[1:]):
        out.append(out[-1] + math.hypot(b[0] - a[0], b[1] - a[1]))
    return out


def project(xy, cum, p):
    """Closest point on the line: (distance, position along it in metres)."""
    best = (1e18, 0.0)
    for i in range(len(xy) - 1):
        ax, ay = xy[i]
        dx, dy = xy[i + 1][0] - ax, xy[i + 1][1] - ay
        l2 = dx * dx + dy * dy
        t = 0 if l2 == 0 else max(0, min(1, ((p[0] - ax) * dx + (p[1] - ay) * dy) / l2))
        d = math.hypot(p[0] - ax - t * dx, p[1] - ay - t * dy)
        if d < best[0]:
            best = (d, cum[i] + t * math.sqrt(l2))
    return best


def point_at(xy, cum, pos):
    pos = max(0.0, min(cum[-1], pos))
    for i in range(len(xy) - 1):
        if pos <= cum[i + 1] or i == len(xy) - 2:
            l = cum[i + 1] - cum[i]
            t = 0 if l == 0 else (pos - cum[i]) / l
            return (xy[i][0] + t * (xy[i + 1][0] - xy[i][0]), xy[i][1] + t * (xy[i + 1][1] - xy[i][1]))


def between(xy, cum, a, b):
    """The line from position a to position b (a may exceed b: then it runs backwards)."""
    lo, hi = min(a, b), max(a, b)
    out = [point_at(xy, cum, lo)] + [xy[i] for i in range(len(xy)) if lo < cum[i] < hi] + [point_at(xy, cum, hi)]
    return out if a <= b else out[::-1]


def bearing_xy(a, b):
    return (math.degrees(math.atan2(b[0] - a[0], b[1] - a[1])) + 360) % 360


def travel_bearing(xy, cum, pos, dirn, span=25):
    """Compass bearing of travel at a position, direction +1 along the geometry or -1 against it."""
    a, b = point_at(xy, cum, pos - span), point_at(xy, cum, pos + span)
    if a == b:
        return None
    br = bearing_xy(a, b)
    return br if dirn > 0 else (br + 180) % 360


def simplify(pts, tol):
    if len(pts) < 3:
        return pts
    keep = [False] * len(pts)
    keep[0] = keep[-1] = True
    stack = [(0, len(pts) - 1)]
    while stack:
        a, b = stack.pop()
        ax, ay = pts[a]
        dx, dy = pts[b][0] - ax, pts[b][1] - ay
        l = math.hypot(dx, dy)
        far, idx = 0, -1
        for i in range(a + 1, b):
            px, py = pts[i][0] - ax, pts[i][1] - ay
            d = abs(px * dy - py * dx) / l if l else math.hypot(px, py)
            if d > far:
                far, idx = d, i
        if far > tol:
            keep[idx] = True
            stack += [(a, idx), (idx, b)]
    return [p for p, k in zip(pts, keep) if k]


class Matcher:
    def __init__(self, segs, grid, at):
        self.segs, self.grid, self.at = segs, grid, at

    def near(self, lon, lat, radius):
        n = int(radius / (CELL * 100000)) + 1
        cx, cy = int(lon / CELL), int(lat / CELL)
        seen = set()
        for dx in range(-n, n + 1):
            for dy in range(-n, n + 1):
                seen.update(self.grid.get((cx + dx, cy + dy), ()))
        return [self.segs[i] for i in seen]

    # ----- which road -----

    def ref_in(self, s, addr):
        for kind, ref in s.refs:
            r = re.escape(ref)
            if kind == 'freeway':
                if re.search(r'國道?' + r + r'(?![0-9甲])號?', addr) or (not ref.isdigit() and re.search('國道?' + r, addr)):
                    return True
            elif kind == 'prov':
                if re.search(r'[台臺]' + r + r'(?![0-9甲乙丙丁戊己庚])', addr):
                    return True
            elif kind == 'county':
                if re.search(r'(?<![0-9台臺國])' + r + r'(?![0-9甲乙丙])(線|縣道|市道)|[縣市]道?' + r + r'(?![0-9甲乙丙])', addr):
                    return True
            elif len(ref) >= 2 and ref in addr:
                return True
        return False

    def name_in(self, s, addr):
        n = s.name
        if len(n) < 2:
            return False
        if n in addr:
            return True
        base = re.sub(r'[一二三四五六七八九十0-9]+段$', '', n)
        return len(base) >= 3 and base in addr

    def candidates(self, cam, loc):
        addr = cam['addr']
        for z, d in CN.items():
            addr = addr.replace('國道' + z + '號', '國道' + d + '號')
        freeway = '國道' in addr or re.search(r'國\d', addr)
        ramp = '匝道' in addr or '交流道' in addr
        below = re.search(r'高架下|橋下|下方|下橋|平面', addr)
        raised = re.search(r'高架|快速|國道', addr) and not below
        out = []
        for s in self.near(cam['lon'], cam['lat'], SEARCH_M):
            if s.closed:
                continue
            xy = [loc.xy(p) for p in s.pts]
            cum = lengths(xy)
            d, pos = project(xy, cum, (0, 0))
            if d > SEARCH_M:
                continue
            named = self.name_in(s, addr) or self.ref_in(s, addr)
            if d > (SEARCH_M if named else 80):
                continue
            score = d - (45 if named else 0)
            score += 60 if s.cls == 'service' or s.sub in MINOR else 12 if s.cls in ('residential', 'living_street') else 0
            if freeway and not ramp:
                score += 0 if s.cls == 'motorway' and s.sub != 'link' else 90
            if ramp:
                score -= 25 if s.sub == 'link' else 0
            if below and s.bridge:
                score += 40
            if raised and (s.bridge or s.cls in ('motorway', 'trunk')):
                score -= 15
            out.append({'s': s, 'xy': xy, 'cum': cum, 'd': d, 'pos': pos, 'named': named, 'score': score})
        out.sort(key=lambda c: c['score'])
        return out

    def same_road(self, a, b):
        return (a.name and a.name == b.name) or bool(a.refs & b.refs)

    # ----- which direction(s) -----

    def options(self, best, cands):
        """Each direction of travel past the camera on this road: (candidate, direction, bearing)."""
        opts = []
        for c in cands:
            if c is not best and not (self.same_road(c['s'], best['s']) and c['d'] - best['d'] < 45
                                      and c['s'].cls == best['s'].cls and c['s'].sub == best['s'].sub):
                continue
            for dirn in (1, -1):
                if (dirn > 0 and not c['s'].fwd) or (dirn < 0 and not c['s'].bwd):
                    continue
                b = travel_bearing(c['xy'], c['cum'], c['pos'], dirn)
                if b is None or any(adiff(o[2], b) < 50 for o in opts):
                    continue  # one option per direction: the nearest carriageway
                opts.append((c, dirn, b))
        return opts

    def route_way(self, s):
        """The direction a numbered route's own name gives this carriageway (北上, 南下...), as a compass word."""
        m = re.search(r'[（(]\s*(北上|南下|東行|西行|向北|向南|向東|向西|北向|南向|東向|西向|往北|往南|往東|往西)', s.routes)
        return {'上': '北', '下': '南'}.get(m.group(1)[1], m.group(1).strip('向往行上下')) if m else None

    def directions(self, cam, cands, loc):
        """(road candidate, [(candidate, direction, bearing)], how the direction was settled)."""
        kind, want = wanted_direction(cam['direct'], cam['addr'])
        best = cands[0]
        if kind in ('toward', 'lane'):
            # At a junction the address names both roads: take the one that runs the stated way.
            def fit(c):
                o = self.options(c, cands)
                return min((adiff(x[2], want) for x in o), default=180)
            pool = [c for c in cands if c['score'] <= best['score'] + 60 and c['s'].sub not in MINOR and c['s'].cls != 'service']
            if pool:
                best = min(pool, key=lambda c: c['score'] + (90 if fit(c) > 60 else fit(c) * 0.5))
        opts = self.options(best, cands)
        if not opts:
            return best, [], 'none'
        if kind in ('toward', 'lane') and len(opts) > 1:
            word = next(k for k, v in COMPASS.items() if v == want)
            named = [o for o in opts if self.route_way(o[0]['s']) == word]
            if len(named) == 1 and len(word) == 1:
                return best, named, 'route'            # the route's own direction name settles it
            ranked = sorted(opts, key=lambda o: adiff(o[2], want))
            if adiff(ranked[0][2], want) <= 70 and adiff(ranked[1][2], want) - adiff(ranked[0][2], want) >= 40:
                return best, [ranked[0]], kind
            # the road bends here: judge by the way it runs over the last two kilometres
            trend = []
            for o in opts:
                lines = self.trace(o[0], o[1], loc)
                if lines:
                    trend.append((adiff(bearing_xy(lines[0][0], lines[0][-1]), want), o))
            trend.sort(key=lambda t: t[0])
            if len(trend) > 1 and trend[0][0] <= 60 and trend[1][0] - trend[0][0] >= 50:
                return best, [trend[0][1]], 'trend'
            return best, opts, 'unclear'
        if len(opts) == 1:
            return best, opts, 'oneway' if kind != 'both' else 'both'
        return best, opts, kind if kind == 'both' else 'unknown'

    # ----- trace the approach -----

    def trace(self, c, dirn, loc):
        """Lines (lists of local xy, far end first) that lead along the road to the camera."""
        done = []

        def walk(s, xy, cum, dirn, pos, back, dist, depth):
            end = 0.0 if dirn > 0 else cum[-1]
            piece = between(xy, cum, pos, end)          # runs backwards, away from the camera
            plen = abs(pos - end)
            if dist + plen >= TRACE_M or depth > 60:
                cut = pos - (TRACE_M - dist) * dirn
                done.append(back + between(xy, cum, pos, max(0.0, min(cum[-1], cut)))[1:])
                return
            back = back + piece[1:]
            dist += plen
            node = [cid for a, cid in s.conns if (a <= 1e-6 if dirn > 0 else a >= 1 - 1e-6)]
            leave = travel_bearing(xy, cum, end, dirn)
            options = []
            for cid in node:
                for j, a in self.at[cid]:
                    t = self.segs[j]
                    if j == s.i or t.closed or t.sub in MINOR or (t.cls == 'service' and s.cls != 'service'):
                        continue
                    txy = [loc.xy(p) for p in t.pts]
                    tcum = lengths(txy)
                    tpos = a * tcum[-1]
                    for d2 in (1, -1):
                        if (d2 > 0 and (a <= 1e-6 or not t.fwd)) or (d2 < 0 and (a >= 1 - 1e-6 or not t.bwd)):
                            continue
                        arrive = travel_bearing(txy, tcum, tpos - 12 * d2, d2, 12)
                        if arrive is None or leave is None:
                            continue
                        options.append((adiff(arrive, leave), self.same_road(s, t), t, txy, tcum, d2, tpos))
            same = sorted([o for o in options if o[1] and o[0] <= 70], key=lambda o: o[0])
            pick = same[:2] if same else sorted([o for o in options if o[0] <= 30], key=lambda o: o[0])[:1]
            if len(pick) == 2 and (len(done) >= 2 or pick[1][0] - pick[0][0] > 40):
                pick = pick[:1]
            if not pick:
                done.append(back)
                return
            for _, _, t, txy, tcum, d2, tpos in pick:
                walk(t, txy, tcum, d2, tpos, back, dist, depth + 1)

        import sys as _s
        _s.setrecursionlimit(10000)
        walk(c['s'], c['xy'], c['cum'], dirn, c['pos'], [point_at(c['xy'], c['cum'], c['pos'])], 0.0, 0)
        return [p[::-1] for p in done if len(p) >= 2][:3]

    # ----- another road running alongside -----

    def clearance(self, line, own, loc):
        """Smallest gap (m) to a different road running the same way beside the last 600 m of the approach."""
        cum = lengths(line)
        gap = 999.0
        pos = cum[-1]
        while pos > max(0, cum[-1] - 600):
            p = point_at(line, cum, pos)
            b = travel_bearing(line, cum, pos, 1, 15)
            lon, lat = loc.ll(p)
            for s in self.near(lon, lat, 45):
                if s.closed or s.sub in MINOR or s.cls == 'service' or any(self.same_road(s, o) for o in own) or s in own:
                    continue
                if not s.name and not s.refs and s.cls in ('residential', 'unclassified'):
                    continue
                xy = [loc.xy(q) for q in s.pts]
                c2 = lengths(xy)
                d, at = project(xy, c2, p)
                if d >= gap or d > 45:
                    continue
                for dirn in (1, -1):
                    if (dirn > 0 and not s.fwd) or (dirn < 0 and not s.bwd):
                        continue
                    b2 = travel_bearing(xy, c2, at, dirn, 15)
                    if b is not None and b2 is not None and adiff(b, b2) <= 25:
                        gap = d
            pos -= 40
        return gap


def build(csv_path, roads_path, out_path, report_path):
    cams = read_official(csv_path)
    m = Matcher(*load_roads(roads_path))
    out, stats, notes = [], collections.Counter(), []
    for cam in cams:
        loc = Local(cam['lon'], cam['lat'])
        cands = m.candidates(cam, loc)
        paths, how, heading = [], 'none', None
        if cands:
            best, picks, how = m.directions(cam, cands, loc)
            for c, dirn, b in picks:
                for line in m.trace(c, dirn, loc):
                    gap = m.clearance(line, {c['s'], best['s']}, loc)
                    line = simplify(line, 3.0)
                    flat = []
                    for p in line:
                        flat += [round(p[1] / KY * 1e5), round(p[0] / loc.kx * 1e5)]
                    paths.append({'p': flat, 'w': int(max(8, min(30, gap / 2 if gap < 999 else 30)))})
            if len(picks) == 1:
                heading = round(picks[0][2])
            stats['road named in the address' if best['named'] else 'nearest road only'] += 1
            stats['direction: ' + how] += 1
            if not best['named'] and best['d'] > 35:
                notes.append(f"- {cam['addr']}｜{cam['direct']}｜最近道路「{best['s'].name or best['s'].cls}」距離 {best['d']:.0f} 公尺")
            if best['s'].speed and cam['limit'] and abs(best['s'].speed - cam['limit']) >= 20:
                stats['map speed limit differs by 20+'] += 1
        else:
            stats['no road within %d m' % SEARCH_M] += 1
            notes.append(f"- {cam['addr']}｜{cam['direct']}｜{SEARCH_M} 公尺內找不到道路")
        if not paths:
            k, want = wanted_direction(cam['direct'], cam['addr'])
            heading = want if k == 'toward' else None
        out.append([cam['lat'], cam['lon'], cam['limit'], heading, cam['addr'], cam['section'],
                    [[q['w']] + q['p'] for q in paths]])
    body = {'updated': datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%S.000Z'),
            'source': 'https://data.gov.tw/dataset/7320', 'roads': 'Overture Maps / OpenStreetMap contributors',
            'count': len(out), 'fields': ['lat', 'lon', 'limit', 'heading', 'address', 'section', 'approach'],
            'cams': out}
    json.dump(body, open(out_path, 'w', encoding='utf-8'), ensure_ascii=False, separators=(',', ':'))
    lines = ['# 測速點道路比對報告', '', f"- 官方資料筆數：{len(out)}", f"- 有接近路線的：{sum(1 for c in out if c[6])}",
             f"- 接近路線總數：{sum(len(c[6]) for c in out)}", '']
    lines += [f"- {k}：{v}" for k, v in sorted(stats.items())]
    lines += ['', '## 需要人工確認的點', ''] + notes
    open(report_path, 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
    print('\n'.join(lines[:14 + len(stats)]))
    return out


if __name__ == '__main__':
    a = sys.argv[1:]
    build(a[0], a[1], a[2] if len(a) > 2 else 'cameras.json', a[3] if len(a) > 3 else 'docs/camera-roads.md')
