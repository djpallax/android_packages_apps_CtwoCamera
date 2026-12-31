#!/usr/bin/env python3
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
"""Resume el registro .jsonl que CtwoCamera graba con cada video y senala los momentos dudosos."""
import json
import math
import sys
from statistics import median


def load(path):
    out = {"f": [], "g": [], "a": [], "mark": [], "audio": [], "note": []}
    broken = 0
    for line in open(path, encoding="utf-8"):
        try:
            e = json.loads(line)
            out[e["k"]].append(e)
        except (ValueError, KeyError):
            broken += 1
    # The callbacks do not promise order.
    for k in ("f", "g", "a"):
        out[k].sort(key=lambda e: e.get("t", 0))
    return out, broken


def rms(rows):
    return math.sqrt(sum(sum(c * c for c in r["v"]) for r in rows) / len(rows)) if rows else 0.0


def analyse(d):
    f = [x for x in d["f"] if "t" in x]
    if len(f) < 3:
        return None
    t0 = f[0]["t"]
    s = lambda t: (t - t0) / 1e9
    gaps = [b["t"] - a["t"] for a, b in zip(f, f[1:])]
    step = median(gaps)
    events = []
    lost = 0
    for a, g in zip(f, gaps):
        if g > 1.5 * step:
            n = round(g / step) - 1
            lost += n
            events.append((s(a["t"]), f"faltan {n} cuadros"))
    # Focus hunting: the lens reverses direction several times within a second.
    turns, last = [], 0
    for a, b in zip(f, f[1:]):
        m = b.get("focus", 0) - a.get("focus", 0)
        if abs(m) > 0.02:
            if last and m * last < 0:
                turns.append(b["t"])
            last = m
    i = 0
    while i + 3 < len(turns):
        if turns[i + 3] - turns[i] < 1e9:
            events.append((s(turns[i]), "el foco va y viene"))
            end = turns[i] + 1e9
            while i < len(turns) and turns[i] < end:
                i += 1
        else:
            i += 1
    for a, b in zip(f, f[1:]):
        ea, eb = a.get("iso", 0) * a.get("exp", 0), b.get("iso", 0) * b.get("exp", 0)
        if ea and eb and abs(math.log2(eb / ea)) > 0.35:
            events.append((s(b["t"]), f"salto de exposicion de {math.log2(eb / ea):+.1f} EV"))
        if a.get("phys") != b.get("phys"):
            events.append((s(b["t"]), f"cambio de lente {a.get('phys')} -> {b.get('phys')}"))
        if b.get("thermal", 0) >= 2 and a.get("thermal", 0) < 2:
            events.append((s(b["t"]), f"temperatura: nivel {b['thermal']}"))
    # Blur of a hand held frame: angular speed by exposure, in degrees.
    blur, j = [], 0
    g = d["g"]
    for x in f:
        a, b = x["t"], x["t"] + x.get("exp", 0)
        while j < len(g) and g[j]["t"] < a:
            j += 1
        k = j
        while k < len(g) and g[k]["t"] <= b:
            k += 1
        near = g[max(0, j - 1):k + 1]
        if near:
            blur.append(math.degrees(rms(near)) * x.get("exp", 0) / 1e9)
    marks = []
    for m in d["mark"]:
        w = [e for e in events if abs(e[0] - s(m["t"])) < 1.5]
        marks.append((s(m["t"]), [e[1] for e in w]))
    return {
        "frames": len(f), "seconds": s(f[-1]["t"]), "fps": 1e9 / step, "lost": lost,
        "jitter_ms": max(abs(x - step) for x in gaps) / 1e6, "gyro_dps": math.degrees(rms(g)),
        "blur_deg": median(blur) if blur else None, "events": sorted(events), "marks": marks,
    }


def main():
    for path in sys.argv[1:]:
        d, broken = load(path)
        r = analyse(d)
        print(f"== {path}")
        if r is None:
            print("   sin cuadros suficientes")
            continue
        print(f"   {r['frames']} cuadros en {r['seconds']:.1f} s, {r['fps']:.2f} fps, faltan {r['lost']}, "
              f"variacion maxima {r['jitter_ms']:.1f} ms")
        b = "sin giroscopio" if r["blur_deg"] is None else f"{r['blur_deg']:.3f} grados por cuadro"
        print(f"   movimiento de la mano {r['gyro_dps']:.1f} grados/s; borroneo sin estabilizar: {b}")
        if broken:
            print(f"   {broken} lineas ilegibles")
        for t, e in r["events"][:60]:
            print(f"   {t:7.2f} s  {e}")
        for t, e in r["marks"]:
            print(f"   MARCA {t:.2f} s: {', '.join(e) if e else 'nada raro en los datos; mirar la imagen'}")


if __name__ == "__main__":
    main()
