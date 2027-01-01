# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
"""Measures on real noise: validate.py net.safetensors

Each burst is merged in two halves over the same reference (v/ID.1 and v/ID.2, and the first frame alone in
v/ID.3). One half is cleaned and compared with the other, whose noise is its own: 1 is as good as doing
nothing, 0 is perfect."""
import sys, glob, os, numpy as np
from tinygrad import Tensor, TinyJit
from tinygrad.nn.state import load_state_dict, safe_load
from net import Net, TOP, SIG
def load(f):
    a = np.fromfile(f, np.float32); gw, gh = int(a[0]), int(a[1]); return a[4:].reshape(5, gh, gw), float(a[2]), float(a[3])
net = Net(); load_state_dict(net, safe_load(sys.argv[1]), verbose=False); f = TinyJit(lambda x: net(x).realize())
def clean(a, S, O, T=512, M=32):
    c = O / S; n = a[4:5]; sig = .5 * np.sqrt(S / n); e = np.clip(np.sqrt(np.clip(a[:4] + c, 0, 9)), 0, TOP); x = np.concatenate([e / TOP, np.clip(sig * SIG, 0, 1)]).astype(np.float32)
    _, h, w = x.shape; P = np.pad(x, ((0, 0), (M, T), (M, T)), mode="reflect"); r = np.zeros((4, h, w), np.float32); s = T - 2 * M
    for y in range(0, h, s):
        for z in range(0, w, s):
            o = f(Tensor(P[None, :, y:y+T, z:z+T].copy())).numpy()[0][:, M:-M, M:-M]; v = r[:, y:y+s, z:z+s]; v[:] = o[:, :v.shape[1], :v.shape[2]]
    return np.maximum(e - sig * r, 0) ** 2 - c
if __name__ == "__main__":
    tot = []
    for p in sorted(glob.glob("v/*.1")):
        i = p[2:-2]; A, S, O = load(p); B, _, _ = load(f"v/{i}.2"); Z, _, _ = load(f"v/{i}.3"); nb = B[4] - 1; ok = (nb > 2.5) & (A[4] > 2) & (A[:4].max(0) < .9) & (A[:4].min(0) > -.05); b = (B[:4] * B[4] - Z[:4]) / np.maximum(nb, .1)
        L = clean(A, S, O); sg = np.sqrt(S * np.clip(L, 0, 1) + O); k = ok[None] / sg ** 2; n = ok.sum() * 4
        before, after = (k * (A[:4] - b) ** 2).sum() / n, (k * (L - b) ** 2).sum() / n; nB = (ok / np.maximum(nb, .1)).sum() * 4 / n
        # The noise of B: its share of what A and B differ, by the frames in each.
        ra = (ok / A[4]).sum() * 4 / n; rb = before * nB / (ra + nB); q = (after - rb) / (before - rb); tot.append(q)
        print(f"{i} S {S:.5f} frames {A[4][ok].mean():.1f}: {q:.3f} of the error left ({10*np.log10(1/max(q,1e-3)):.1f} dB less); bias {((L-b)*ok).sum()/n/np.maximum((b*ok).sum()/n,1e-6)*100:+.2f} %", flush=True)
    print("mean", np.mean(tot))
