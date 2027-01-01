# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
"""Turns the network into integers for the NPU: pack.py net.safetensors clean.net. Weights of 8 bits per channel, activations of 16."""
import sys, glob, struct, numpy as np
from tinygrad import Tensor
from tinygrad.nn.state import load_state_dict, safe_load
from net import Net, TOP, SIG
def pack(net, xs, f):
    top, low = {}, {}
    for x in xs:
        see = {}; net(Tensor(x), see)
        for k, v in see.items(): a = v.numpy(); top[k] = max(top.get(k, 0), float(a.max())); low[k] = min(low.get(k, 0), float(a.min()))
    out = [b"CNET", struct.pack("<ifi", 5, 1 / 65535, 18)]; sc = {"in": 1 / 65535}; ch = {"in": 5}; idx = {"in": 0}; n = [0]
    def scale(k, signed=False):
        if signed: m = min(max(top[k], -low[k]) * 1.15, 12); return 2 * m / 65535, 32768
        return max(top[k] * 1.15, 1e-3) / 65535, 0
    def op(k, kind, a, b, c, s, relu, e):
        n[0] += 1; idx[k] = n[0]; ch[k] = c; sc[k] = e[0]; out.append(struct.pack("<6ifi", kind, idx[a], idx[b], c, s, relu, e[0], e[1]))
    def conv(k, a, s=1, relu=1, last=False):
        m = getattr(net, k); w = m.weight.numpy(); b = m.bias.numpy(); c = w.shape[0]; e = scale(k, last); op(k, 0, a, a, c, s, relu, e)
        sw = np.maximum(np.abs(w).reshape(c, -1).max(1), 1e-6) / 127; q = np.clip(np.round(w / sw[:, None, None, None]), -127, 127).astype(np.int8)
        bi = np.clip(np.round(b / (sw * sc[a])), -2**31 + 1, 2**31 - 1).astype(np.int32); out.extend([sw.astype("<f4").tobytes(), bi.astype("<i4").tobytes(), q.transpose(2, 3, 1, 0).tobytes()])
    def d2s(k, a): op(k, 1, a, a, ch[a] // 4, 1, 0, (sc[a], 0))
    conv("i0", "in"); conv("i1", "i0"); conv("d1", "i1", 2); conv("m0", "d1"); conv("m1", "m0"); conv("d2", "m1", 2); conv("n0", "d2"); conv("n1", "n0"); conv("n2", "n1")
    conv("u2", "n2"); d2s("s2", "u2"); op("a2", 2, "s2", "m1", net.b, 1, 0, scale("a2")); conv("p0", "a2"); conv("u1", "p0"); d2s("s1", "u1"); op("a1", 2, "s1", "i1", net.a, 1, 0, scale("a1")); conv("o0", "a1"); conv("o1", "o0", 1, 0, True)
    assert n[0] == 18, n; open(f, "wb").write(b"".join(out)); print({k: (round(low[k], 2), round(top[k], 2)) for k in top})
def samples(fs, T=512, each=2, seed=3):
    r = np.random.default_rng(seed)
    for f in fs[::4]:
        a = np.fromfile(f, np.float32); gw, gh, S, O = int(a[0]), int(a[1]), float(a[2]), float(a[3]); a = a[4:].reshape(5, gh, gw); c = O / S
        for _ in range(each):
            y, x = r.integers(0, gh - T), r.integers(0, gw - T); q = a[:, y:y+T, x:x+T]; e = np.clip(np.sqrt(np.clip(q[:4] + c, 0, 9)), 0, TOP)
            yield np.concatenate([e / TOP, np.clip(.5 * np.sqrt(S / q[4:5]) * SIG, 0, 1)]).astype(np.float32)[None]
if __name__ == "__main__":
    net = Net()
    if sys.argv[1] != "-": load_state_dict(net, safe_load(sys.argv[1]), verbose=False)
    fs = sorted(glob.glob("d/*.f32")); pack(net, samples(fs), sys.argv[2])
    x = next(samples(fs[-1:], each=1)); y = net(Tensor(x)).numpy()  # a case to compare on the phone
    open(sys.argv[2] + ".case", "wb").write(np.round(np.clip(x[0], 0, 1) * 65535).astype("<u2").transpose(1, 2, 0).tobytes() + y[0].transpose(1, 2, 0).astype("<f4").tobytes())
