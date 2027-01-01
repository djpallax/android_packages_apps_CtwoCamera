# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
"""Takes the noise out of a merged RAW plane. In: the root of the 4 colours and the noise level. Out: the noise, in units of that level."""
from tinygrad import Tensor, nn
TOP = 1.6   # highest coded value
SIG = 25.0  # scale of the noise plane
def conv(a, b, s=1): return nn.Conv2d(a, b, 3, stride=s, padding=1)
def d2s(x, o):  # as DepthToSpace DCR of QNN, in NCHW
    b, c, h, w = x.shape
    return x.reshape(b, 2, 2, o, h, w).permute(0, 3, 4, 1, 5, 2).reshape(b, o, h * 2, w * 2)
class Net:
    def __init__(s, a=32, b=64, c=96):
        s.a, s.b, s.c = a, b, c
        s.i0, s.i1 = conv(5, a), conv(a, a)
        s.d1, s.m0, s.m1 = conv(a, b, 2), conv(b, b), conv(b, b)
        s.d2, s.n0, s.n1, s.n2 = conv(b, c, 2), conv(c, c), conv(c, c), conv(c, c)
        s.u2, s.p0 = conv(c, b * 4), conv(b, b)
        s.u1, s.o0, s.o1 = conv(b, a * 4), conv(a, a), conv(a, 4)
    def __call__(s, x, see=None):
        def t(n, v):
            if see is not None: see[n] = v
            return v
        x = t("i0", s.i0(x).relu()); e1 = t("i1", s.i1(x).relu())
        x = t("d1", s.d1(e1).relu()); x = t("m0", s.m0(x).relu()); e2 = t("m1", s.m1(x).relu())
        x = t("d2", s.d2(e2).relu()); x = t("n0", s.n0(x).relu()); x = t("n1", s.n1(x).relu()); x = t("n2", s.n2(x).relu())
        x = t("a2", d2s(t("u2", s.u2(x).relu()), s.b) + e2); x = t("p0", s.p0(x).relu())
        x = t("a1", d2s(t("u1", s.u1(x).relu()), s.a) + e1); x = t("o0", s.o0(x).relu())
        return t("o1", s.o1(x))
