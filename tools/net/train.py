# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
"""Trains the network: train.py steps net.safetensors

The clean pictures are bursts merged by the engine (export.cpp, in d/) and halved, which leaves next to
no noise; the noise is added by the model of the sensors. Scenes that are also in v/ never take part."""
import os, sys, time, glob, math, numpy as np
from tinygrad import Tensor, TinyJit, nn, dtypes, Device
from tinygrad.nn.state import get_parameters, get_state_dict, safe_save
from net import Net, TOP, SIG
steps = int(sys.argv[1]); out = sys.argv[2]; B, C = 24, 128; rng = np.random.default_rng(1)
def load(f):
    a = np.memmap(f, np.float32, "r"); gw, gh = int(a[0]), int(a[1]); return np.array(a[4:]).reshape(5, gh, gw), float(a[2]), float(a[3])
def halve(p, q):  # with each colour where a sensor would have it
    def axis(v, off):
        v = np.moveaxis(v, off[1], 0); n = v.shape[0] // 2 - 1
        r = (v[0:2*n:2] + v[1:2*n+1:2]) / 2 if not off[0] else (v[0:2*n:2] + 2 * v[1:2*n+1:2] + v[2:2*n+2:2]) / 4
        return np.moveaxis(r, 0, off[1])
    return axis(axis(p, (q // 2, 0)), (q % 2, 1))
ims = []
for f in sorted(glob.glob("d/*.f32")):
    if os.path.exists(f"v/{os.path.basename(f)[:-4]}.1"): continue
    a, S, O = load(f); g = np.stack([halve(a[q], q) for q in range(4)]); ims.append(np.clip(g, 0, 1).astype(np.float32))
H, W = min(i.shape[1] for i in ims), min(i.shape[2] for i in ims); data = Tensor(np.stack([i[:, :H, :W] for i in ims])).realize(); N = len(ims); print("scenes", N, H, W, flush=True); del ims
net = Net(); par = get_parameters(net); print("parameters", sum(int(np.prod(p.shape)) for p in par), flush=True); opt = nn.optim.AdamW(par, lr=1e-3, weight_decay=1e-4)
yy, xx = Tensor.arange(C).reshape(1, 1, C, 1), Tensor.arange(C).reshape(1, 1, 1, C)
@TinyJit
def step(n, y, x, gain, S, c, frames, lr):
    Tensor.training = True; opt.lr.assign(lr); opt.zero_grad()
    clean = (data[n.reshape(B, 1, 1, 1), Tensor.arange(4).reshape(1, 4, 1, 1), y.reshape(B, 1, 1, 1) + yy, x.reshape(B, 1, 1, 1) + xx] * gain).clip(0, 1)
    neff = frames.interpolate((C, C), mode="linear"); sig = 0.5 * (S / neff).sqrt(); noisy = clean + Tensor.randn(B, 4, C, C) * ((S * clean + S * c) / neff).sqrt()
    e = (noisy + c).clip(0, 9).sqrt().clip(0, TOP); t = (e - (clean + c).sqrt().clip(0, TOP)) / sig
    r = net((e / TOP).cat(sig * SIG, dim=1)); loss = (((r - t) ** 2 + 1e-4).sqrt()).mean(); loss.backward(); opt.step(); return loss.realize(), (t.abs().mean()).realize()
t0 = time.time(); ac = []
for i in range(steps):
    lr = 1e-3 * min(1, (i + 1) / 300) * (0.5 * (1 + math.cos(math.pi * i / steps)) * .99 + .01)
    col = np.exp(rng.uniform(-.35, .35, (B, 4, 1, 1))); col[:, 2] = col[:, 1]; gain = col * np.exp(rng.uniform(np.log(.1), np.log(2.5), (B, 1, 1, 1)))
    S = np.exp(rng.uniform(np.log(5e-5), np.log(6e-3), (B, 1, 1, 1))); c = np.exp(rng.uniform(np.log(.003), np.log(1.), (B, 1, 1, 1))); m = rng.uniform(1, 8, (B, 1, 1, 1)); mp = np.clip(m + rng.normal(0, 1.5, (B, 1, 9, 9)) * (rng.random((B, 1, 1, 1)) < .5), 1, 8)
    f = lambda a: Tensor(a.astype(np.float32)); l, z = step(Tensor(rng.integers(0, N, B).astype(np.int32)), Tensor(rng.integers(0, H - C, B).astype(np.int32)), Tensor(rng.integers(0, W - C, B).astype(np.int32)), f(gain), f(S), f(c), f(mp), Tensor([lr], dtype=dtypes.float32))
    if i % 50 == 0: ac.append(l.item() / z.item())
    if i in (20, 100, 200) or i % 500 == 0 or i == steps - 1: print(f"{i} {np.mean(ac[-10:]):.4f} of the noise left, {time.time()-t0:.0f} s", flush=True)
    if (i + 1) % 2000 == 0 or i == steps - 1: safe_save(get_state_dict(net), out)
