#!/usr/bin/env python3
"""Draw smooth strokes on the phone screen.

Library use:
    from draw import Stroke, send
    send([Stroke([(300,900),(400,800),(520,820)], ms=500)])

A stroke is a list of control points; the curve is a Catmull-Rom spline
through them, sampled densely, played back as one finger gesture.
Coordinates are screen pixels (1080x2340).
"""
import math, os, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import phone


class Stroke:
    def __init__(self, pts, ms=500, step=14):
        self.pts, self.ms, self.step = list(pts), ms, step

    def dense(self):
        p = self.pts
        if len(p) < 3:
            seg = p
            if len(p) == 2:
                d = math.dist(p[0], p[1]); n = max(2, int(d / self.step))
                seg = [(p[0][0] + (p[1][0] - p[0][0]) * i / n, p[0][1] + (p[1][1] - p[0][1]) * i / n) for i in range(n + 1)]
            return [[round(x, 1), round(y, 1)] for x, y in seg]
        q = [p[0]] + p + [p[-1]]
        out = []
        for i in range(1, len(q) - 2):
            p0, p1, p2, p3 = q[i - 1], q[i], q[i + 1], q[i + 2]
            d = math.dist(p1, p2); n = max(2, int(d / self.step))
            for k in range(n):
                t = k / n; t2, t3 = t * t, t * t * t
                out.append([round(0.5 * ((2 * p1[j]) + (-p0[j] + p2[j]) * t +
                                         (2 * p0[j] - 5 * p1[j] + 4 * p2[j] - p3[j]) * t2 +
                                         (-p0[j] + 3 * p1[j] - 3 * p2[j] + p3[j]) * t3), 1) for j in (0, 1)])
        out.append([round(p[-1][0], 1), round(p[-1][1], 1)])
        return out


def send(strokes, batch=8):
    """Send strokes to the phone in batches; returns the last reply."""
    res = None
    guard = globals().get("guard")
    for i in range(0, len(strokes), batch):
        if guard: guard()
        part = strokes[i:i + batch]
        paths = [{"pts": s.dense(), "ms": s.ms} for s in part]
        budget = sum(s.ms for s in part) + 600 * len(part) + 5000
        res = phone.call("/cmd", {"op": "paths", "paths": paths, "ui": False, "settle": 50,
                                  "timeout": min(budget, 100000)}, timeout=budget / 1000 + 20)
        if not res.get("ok"):
            print("ERROR while drawing:", res.get("error")); break
    return res


def ellipse(cx, cy, rx, ry, a0=0, a1=360, n=14, rot=0):
    pts = []
    c, s = math.cos(math.radians(rot)), math.sin(math.radians(rot))
    for i in range(n + 1):
        a = math.radians(a0 + (a1 - a0) * i / n)
        x, y = rx * math.cos(a), ry * math.sin(a)
        pts.append((cx + x * c - y * s, cy + x * s + y * c))
    return pts


guard = None  # optional callback, called before each batch of strokes
