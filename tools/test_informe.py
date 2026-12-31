# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0

import math, unittest
from informe import analyse
def rec(n=300, step=33_333_333, drop=(), focus=lambda i: 1.0, exp=lambda i: 10_000_000, w=0.1):
    f=[{"k":"f","t":i*step,"iso":100,"exp":exp(i),"focus":focus(i),"phys":"2"} for i in range(n) if i not in drop]
    g=[{"k":"g","t":i*2_500_000,"v":[w,0,0]} for i in range(n*step//2_500_000)]
    return {"f":f,"g":g,"a":[],"mark":[],"audio":[],"note":[]}
class T(unittest.TestCase):
    def test_clean(self):
        r=analyse(rec()); self.assertEqual((r["lost"],r["events"]),(0,[])); self.assertAlmostEqual(r["fps"],30,1)
        self.assertAlmostEqual(r["blur_deg"],math.degrees(0.1)*0.01,3)
    def test_drops(self):
        r=analyse(rec(drop=(50,51,120))); self.assertEqual(r["lost"],3); self.assertEqual(len(r["events"]),2)
    def test_hunting(self):
        r=analyse(rec(focus=lambda i:1+(0.2*(i//3%2) if 60<=i<90 else 0))); self.assertTrue(any("foco" in e[1] for e in r["events"]))
    def test_slow_focus_is_fine(self):
        self.assertEqual(analyse(rec(focus=lambda i:1+i*0.03))["events"],[])
    def test_exposure_and_mark(self):
        d=rec(exp=lambda i:10_000_000 if i<100 else 20_000_000); d["mark"]=[{"t":100*33_333_333},{"t":250*33_333_333}]
        r=analyse(d); self.assertIn("+1.0 EV",r["events"][0][1]); self.assertTrue(r["marks"][0][1]); self.assertFalse(r["marks"][1][1])
    def test_short(self): self.assertIsNone(analyse(rec(n=2)))
unittest.main()
