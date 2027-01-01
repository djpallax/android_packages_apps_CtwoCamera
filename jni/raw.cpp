/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 *
 * Burst merge and development of Bayer frames.
 */
#include "engine.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <thread>

namespace engine {

static std::atomic<int> gThreads{0};

void setThreads(int most) { gThreads = most; }

void parallel(int n, const std::function<void(int, int)>& fn) {
    if (n <= 0) return;
    int t = std::clamp(int(std::thread::hardware_concurrency()), 1, 8);
    if (int most = gThreads) t = std::min(t, most);
    int step = std::max(1, n / (t * 4));
    std::atomic<int> next{0};
    auto work = [&] {
        for (int a; (a = next.fetch_add(step)) < n;) fn(a, std::min(n, a + step));
    };
    std::vector<std::thread> th;
    for (int k = 1; k < t; k++) th.emplace_back(work);
    work();
    for (auto& x : th) x.join();
}

namespace {

constexpr int kTile = 16;     // luma pixels (32 raw)
constexpr int kSearch = 4;    // luma pixels around the coarse shift
constexpr int kCoarse = 8;
constexpr int kCoarseSearch = 12;
constexpr float kReject = 9;  // the weight reaches 0 at 3 sigma

using Plane = std::vector<float>;

// Half resolution luma: mean of each 2x2 quad, black removed, 0..1.
void luma(const std::vector<uint16_t>& raw, int w, int h, const RawParams& p, Plane& g) {
    int gw = w / 2, gh = h / 2;
    g.resize(size_t(gw) * gh);
    float black = p.black[0] + p.black[1] + p.black[2] + p.black[3];
    float k = 1 / (4 * p.white - black);
    parallel(gh, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            const uint16_t* r0 = &raw[size_t(2 * y) * w];
            const uint16_t* r1 = r0 + w;
            float* o = &g[size_t(y) * gw];
            for (int x = 0; x < gw; x++)
                o[x] = (float(r0[2 * x] + r0[2 * x + 1] + r1[2 * x] + r1[2 * x + 1]) - black) * k;
        }
    });
}

void shrink(const Plane& in, int w, int h, int f, Plane& out) {
    int ow = w / f, oh = h / f;
    out.assign(size_t(ow) * oh, 0);
    parallel(oh, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int k = 0; k < f; k++) {
                const float* r = &in[size_t(y * f + k) * w];
                float* o = &out[size_t(y) * ow];
                for (int x = 0; x < ow; x++)
                    for (int l = 0; l < f; l++) o[x] += r[x * f + l];
            }
    });
    for (auto& v : out) v /= f * f;
}

float cost(const Plane& a, const Plane& b, int w, int h, int x0, int y0, int tw, int th, int dx, int dy) {
    int xa = std::max({x0, -dx, 0}), xb = std::min({x0 + tw, w - dx, w});
    int ya = std::max({y0, -dy, 0}), yb = std::min({y0 + th, h - dy, h});
    if (xb <= xa || yb <= ya || (xb - xa) * (yb - ya) * 2 < tw * th) return 1e30f;
    float s = 0;
    for (int y = ya; y < yb; y++) {
        const float* pa = &a[size_t(y) * w];
        const float* pb = &b[size_t(y + dy) * w + dx];
        for (int x = xa; x < xb; x++) s += std::fabs(pa[x] - pb[x]);
    }
    return s / float((xb - xa) * (yb - ya));
}

struct Shift { int x, y; };

std::vector<Shift> align(const Plane& ref, const Plane& cref, const Plane& alt, int gw, int gh) {
    Plane calt;
    shrink(alt, gw, gh, kCoarse, calt);
    int cw = gw / kCoarse, ch = gh / kCoarse;
    constexpr int side = 2 * kCoarseSearch + 1;
    std::vector<float> costs(side * side);
    parallel(side * side, [&](int a, int b) {
        for (int i = a; i < b; i++)
            costs[i] = cost(cref, calt, cw, ch, cw / 8, ch / 8, cw * 3 / 4, ch * 3 / 4,
                            i % side - kCoarseSearch, i / side - kCoarseSearch);
    });
    int bi = int(std::min_element(costs.begin(), costs.end()) - costs.begin());
    Shift g{(bi % side - kCoarseSearch) * kCoarse, (bi / side - kCoarseSearch) * kCoarse};
    int tx = (gw + kTile - 1) / kTile, ty = (gh + kTile - 1) / kTile;
    std::vector<Shift> d(size_t(tx) * ty);
    parallel(ty, [&](int a, int b) {
        for (int j = a; j < b; j++)
            for (int i = 0; i < tx; i++) {
                float best = 1e30f;
                Shift s = g;
                for (int dy = g.y - kSearch; dy <= g.y + kSearch; dy++)
                    for (int dx = g.x - kSearch; dx <= g.x + kSearch; dx++) {
                        float c = cost(ref, alt, gw, gh, i * kTile, j * kTile, kTile, kTile, dx, dy);
                        if (c < best) { best = c; s = {dx, dy}; }
                    }
                d[size_t(j) * tx + i] = s;
            }
    });
    return d;
}

float sharpness(const Plane& g, int w, int h) {
    double s = 0;
    for (int y = h / 4; y < h * 3 / 4; y += 2)
        for (int x = w / 4; x < w * 3 / 4; x += 2) {
            size_t i = size_t(y) * w + x;
            // A 2 pixel step favours real edges over noise.
            float dx = g[i + 2] - g[i - 2], dy = g[i + 2 * w] - g[i - 2 * w];
            s += dx * dx + dy * dy;
        }
    return float(s);
}

// Slot of R, Gr, Gb, B inside a 2x2 quad for each CFA arrangement.
constexpr int kOrder[4][4] = {{0, 1, 2, 3}, {1, 0, 3, 2}, {2, 3, 0, 1}, {3, 2, 1, 0}};

float srgb(float x) {
    x = std::clamp(x, 0.f, 1.f);
    return x <= 0.0031308f ? 12.92f * x : 1.055f * std::pow(x, 1 / 2.4f) - 0.055f;
}

// Mean over a (2r+1)^2 window, clamped at the borders.
void boxBlur(const Plane& in, int w, int h, int r, Plane& out) {
    Plane tmp(in.size());
    out.resize(in.size());
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            const float* i = &in[size_t(y) * w];
            float* o = &tmp[size_t(y) * w];
            double s = 0;
            for (int x = -r; x <= r; x++) s += i[std::clamp(x, 0, w - 1)];
            for (int x = 0; x < w; x++) {
                o[x] = float(s / (2 * r + 1));
                s += i[std::min(x + r + 1, w - 1)] - i[std::max(x - r, 0)];
            }
        }
    });
    parallel(w, [&](int a, int b) {
        std::vector<double> s(b - a, 0.0);
        for (int y = -r; y <= r; y++) {
            const float* i = &tmp[size_t(std::clamp(y, 0, h - 1)) * w];
            for (int x = a; x < b; x++) s[x - a] += i[x];
        }
        for (int y = 0; y < h; y++) {
            float* o = &out[size_t(y) * w];
            const float* p = &tmp[size_t(std::min(y + r + 1, h - 1)) * w];
            const float* m = &tmp[size_t(std::max(y - r, 0)) * w];
            for (int x = a; x < b; x++) {
                o[x] = float(s[x - a] / (2 * r + 1));
                s[x - a] += p[x] - m[x];
            }
        }
    });
}

// Coefficients of a guided filter: out = a * guide + b.
void guided(const Plane& g, const Plane& p, int w, int h, int r, float eps, Plane& ca, Plane& cb) {
    size_t n = g.size();
    Plane gg(n), gp(n), mg, mp, mgg, mgp;
    for (size_t i = 0; i < n; i++) { gg[i] = g[i] * g[i]; gp[i] = g[i] * p[i]; }
    boxBlur(g, w, h, r, mg);
    boxBlur(p, w, h, r, mp);
    boxBlur(gg, w, h, r, mgg);
    boxBlur(gp, w, h, r, mgp);
    for (size_t i = 0; i < n; i++) {
        float v = std::max(mgg[i] - mg[i] * mg[i], 0.f), c = mgp[i] - mg[i] * mp[i];
        gg[i] = c / (v + eps);
        gp[i] = mp[i] - gg[i] * mg[i];
    }
    boxBlur(gg, w, h, r, ca);
    boxBlur(gp, w, h, r, cb);
}

/** How much noise shows, 0 to 1, from its variance over a brightness. Under 1 % nobody sees it. */
float shows(float var, float l) {
    float rel = std::sqrt(var) / std::max(l, 1e-4f);
    return std::clamp((rel - 0.012f) / 0.05f, 0.f, 1.f);
}

// Separable B3 spline with holes: the next level of an undecimated wavelet.
void spline(const Plane& in, int w, int h, int step, Plane& tmp, Plane& out) {
    tmp.resize(in.size());
    out.resize(in.size());
    constexpr float k0 = 6 / 16.f, k1 = 4 / 16.f, k2 = 1 / 16.f;
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            const float* i = &in[size_t(y) * w];
            float* o = &tmp[size_t(y) * w];
            auto at = [&](int x) { return i[std::clamp(x, 0, w - 1)]; };
            int m = std::min(2 * step, w);
            auto edge = [&](int x) {
                o[x] = k0 * i[x] + k1 * (at(x - step) + at(x + step)) + k2 * (at(x - 2 * step) + at(x + 2 * step));
            };
            for (int x = 0; x < m; x++) edge(x);
            for (int x = m; x < w - m; x++)
                o[x] = k0 * i[x] + k1 * (i[x - step] + i[x + step]) + k2 * (i[x - 2 * step] + i[x + 2 * step]);
            for (int x = std::max(m, w - m); x < w; x++) edge(x);
        }
    });
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            auto row = [&](int v) { return &tmp[size_t(std::clamp(v, 0, h - 1)) * w]; };
            const float *c = row(y), *u = row(y - step), *d = row(y + step), *u2 = row(y - 2 * step), *d2 = row(y + 2 * step);
            float* o = &out[size_t(y) * w];
            for (int x = 0; x < w; x++) o[x] = k0 * c[x] + k1 * (u[x] + d[x]) + k2 * (u2[x] + d2[x]);
        }
    });
}

/**
 * Removes the grain the merge left in the luma. In each band, what does not stand out from the
 * noise of the sensor is faded, and what does is left alone. var(x, y, l): variance of the noise.
 */
template <typename F>
void denoise(Plane& Y, int w, int h, F var) {
    constexpr int kBands = 4, kBlock = 32;
    // How much of the noise each band holds after the demosaic, and what is kept of it.
    constexpr float kHolds[kBands] = {0.30f, 0.11f, 0.030f, 0.008f};
    constexpr float kKeep[kBands] = {0.15f, 0.15f, 0.25f, 0.40f};
    // And how much what stands out is brought forward: the lens and the demosaic soften it.
    constexpr float kLift[kBands] = {1.3f, 0.9f, 0.4f, 0.f};
    Plane low = Y, next, tmp, band(Y.size()), power(Y.size()), energy, floor;
    std::fill(Y.begin(), Y.end(), 0.f);
    for (int j = 0; j < kBands; j++) {
        spline(low, w, h, 1 << j, tmp, next);
        parallel(h, [&](int a, int b) {
            for (size_t i = size_t(a) * w; i < size_t(b) * w; i++) {
                band[i] = low[i] - next[i];
                power[i] = band[i] * band[i];
            }
        });
        // The flattest blocks tell how far the model is from this shot.
        int bw = w / kBlock, bh = h / kBlock;
        std::vector<float> ratio(size_t(bw) * bh, 1e9f);
        parallel(bh, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < bw; x++) {
                    float e = 0, l = 0;
                    for (int v = 0; v < kBlock; v++)
                        for (int u = 0; u < kBlock; u++) {
                            size_t i = size_t(y * kBlock + v) * w + x * kBlock + u;
                            e += power[i];
                            l += next[i];
                        }
                    l /= kBlock * kBlock;
                    // Blown and black areas have no noise to measure.
                    ratio[size_t(y) * bw + x] = l > 0.9f || l < 2e-3f ? 1e9f
                        : e / (kBlock * kBlock) / var(x * kBlock + kBlock / 2, y * kBlock + kBlock / 2, l);
                }
        });
        size_t at = ratio.size() / 10;
        std::nth_element(ratio.begin(), ratio.begin() + at, ratio.end());
        float holds = std::clamp(ratio[at], kHolds[j] / 3, kHolds[j] * 2.5f);
#ifdef TUNING
        fprintf(stderr, "band %d measured %.4f used %.4f\n", j, ratio[at], holds);
#endif
        boxBlur(power, w, h, 2, energy);
        parallel(h, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < w; x++) {
                    size_t i = size_t(y) * w + x;
                    float v = var(x, y, next[i]), n = 1.5f * holds * v;
                    // A running sum can end up just below zero next to something bright.
                    float k = std::max(0.f, 1 - n / (std::max(energy[i], 0.f) + 1e-12f));
                    float keep = 1 + (kKeep[j] - 1) * shows(v, next[i]);
                    Y[i] += band[i] * (keep + (1 - keep) * k) * (1 + kLift[j] * k * k);
                }
        });
        if (j == 1) floor = next;
        std::swap(low, next);
    }
    parallel(h, [&](int a, int b) {
        // Bringing detail forward must not draw black rims and points where the area around is not black.
        for (size_t i = size_t(a) * w; i < size_t(b) * w; i++) Y[i] = std::max(Y[i] + low[i], 0.4f * std::max(floor[i], 0.f));
    });
}

float sample(const Plane& a, int w, int h, float x, float y) {
    x = std::clamp(x, 0.f, float(w - 1));
    y = std::clamp(y, 0.f, float(h - 1));
    int x0 = int(x), y0 = int(y), x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    float fx = x - x0, fy = y - y0;
    return (a[size_t(y0) * w + x0] * (1 - fx) + a[size_t(y0) * w + x1] * fx) * (1 - fy) +
           (a[size_t(y1) * w + x0] * (1 - fx) + a[size_t(y1) * w + x1] * fx) * fy;
}

}  // namespace

std::vector<float> merge(const std::vector<std::vector<uint16_t>>& frames, int w, int h,
                         const RawParams& p, MergeStats* stats) {
    int n = int(frames.size()), gw = w / 2, gh = h / 2;
    if (!n) return {};
    // Pick the sharpest of the first frames, close to the moment of the shot.
    int ref = 0;
    Plane gref, g;
    float best = -1;
    for (int i = 0; i < std::min(n, 5); i++) {
        luma(frames[i], w, h, p, g);
        float s = sharpness(g, gw, gh);
        if (s > best * 1.03f) { best = s; ref = i; gref = g; }
    }
    Plane acc(size_t(w) * h), wsum(size_t(gw) * gh, 1.f), cref;
    for (size_t i = 0; i < acc.size(); i++) acc[i] = frames[ref][i];
    shrink(gref, gw, gh, kCoarse, cref);

    int tx = (gw + kTile - 1) / kTile;
    double used = 0;
    float noiseS = p.noiseS, noiseO = p.noiseO;
    bool measured = false;
    // Variance of the difference of two 3x3 averaged luma values.
    auto var = [&](float s) {
        // The floor covers quantisation, and cameras that report no read noise.
        return 2 * (noiseS * std::max(s, 0.f) + noiseO + 1e-7f) / 4 / 9;
    };
    Plane diff, blur;
    for (int f = 0; f < n; f++) {
        if (f == ref) continue;
        const auto& alt = frames[f];
        luma(alt, w, h, p, g);
        auto d = align(gref, cref, g, gw, gh);
        diff.assign(size_t(gw) * gh, 1e9f);
        parallel(gh, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < gw; x++) {
                    Shift s = d[size_t(y / kTile) * tx + x / kTile];
                    int xx = x + s.x, yy = y + s.y;
                    if (xx < 0 || yy < 0 || xx >= gw || yy >= gh) continue;
                    diff[size_t(y) * gw + x] = g[size_t(yy) * gw + xx] - gref[size_t(y) * gw + x];
                }
        });
        boxBlur(diff, gw, gh, 1, blur);
        if (!measured) {
            // What cameras declare can be far off. The calmest tiles hold nothing but noise:
            // take them at several levels of light, and fit the two terms.
            measured = true;
            constexpr int kBlock = 32, kLevels = 5;
            std::vector<std::pair<float, float>> t;
            for (int y = kBlock; y + 2 * kBlock <= gh; y += kBlock)
                for (int x = kBlock; x + 2 * kBlock <= gw; x += kBlock) {
                    float e = 0, l = 0;
                    for (int v = 0; v < kBlock; v += 2)
                        for (int u = 0; u < kBlock; u += 2) {
                            size_t i = size_t(y + v) * gw + x + u;
                            float c = std::min(std::fabs(blur[i]), 1.f);
                            e += c * c;
                            l += gref[i];
                        }
                    constexpr float n = kBlock * kBlock / 4;
                    if (l / n < 0.9f) t.push_back({l / n, e / n * 4 * 9 / 2});
                }
            if (t.size() >= 100) {
                std::sort(t.begin(), t.end());
                double ll = 0, l1 = 0, one = 0, le = 0, e1 = 0;
                for (int b = 0; b < kLevels; b++) {
                    std::vector<float> e;
                    size_t from = t.size() * b / kLevels, to = t.size() * (b + 1) / kLevels;
                    for (size_t i = from; i < to; i++) e.push_back(t[i].second);
                    std::nth_element(e.begin(), e.begin() + e.size() / 10, e.end());
                    double v = e[e.size() / 10] * 1.2, l = std::max(t[(from + to) / 2].first, 0.f);
                    double k = 1 / (v * v + 1e-14);  // relative errors
                    ll += k * l * l; l1 += k * l; one += k; le += k * l * v; e1 += k * v;
                }
                double det = ll * one - l1 * l1;
                double S = det > 1e-9 * ll * one ? (le * one - e1 * l1) / det : 0, O = one > 0 ? (e1 - S * l1) / one : 0;
                if (S < 0) { S = 0; O = e1 / one; }
                if (O < 0) { O = 0; S = ll > 0 ? le / ll : 0; }
                // Movement can only make it look noisier than it is, so less than declared is to be
                // believed: in the dark the main camera declares over ten times what it has, and
                // frames that did not match passed for noise.
                noiseS = std::clamp(float(S), 0.1f * p.noiseS, 2 * p.noiseS);
                noiseO = std::clamp(float(O), 0.02f * p.noiseO, 4 * p.noiseO + p.noiseS * 0.015f);
            }
#ifdef TUNING
            fprintf(stderr, "noise S %.2e -> %.2e  O %.2e -> %.2e\n", p.noiseS, noiseS, p.noiseO, noiseO);
#endif
        }
        std::vector<double> rows(gh, 0.0);
        parallel(gh, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                double u = 0;
                for (int x = 0; x < gw; x++) {
                    size_t i = size_t(y) * gw + x;
                    float e = blur[i];
                    if (e > 1e7f || diff[i] > 1e8f) continue;
                    // The cleaner the reference, the less it is worth risking a double edge.
                    float v = var(gref[i]), few = 0.2f + 0.8f * shows(v * 18, gref[i]);
                    float k = 1 - e * e / (kReject * few * v);
                    if (!(k > 0)) continue;
                    Shift s = d[size_t(y / kTile) * tx + x / kTile];
                    int sx = 2 * (x + s.x), sy = 2 * (y + s.y);
                    for (int q = 0; q < 4; q++)
                        acc[size_t(2 * y + q / 2) * w + 2 * x + q % 2] +=
                            k * alt[size_t(sy + q / 2) * w + sx + q % 2];
                    wsum[i] += k;
                    u += k;
                }
                rows[y] = u;
            }
        });
        for (double u : rows) used += u;
    }
    parallel(h & ~1, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < gw * 2; x++) acc[size_t(y) * w + x] /= wsum[size_t(y / 2) * gw + x / 2];
    });
    if (stats) {
        stats->noiseS = noiseS;
        stats->noiseO = noiseO;
        stats->reference = ref;
        stats->usedPct = int(n > 1 ? 100 * used / (double(gw) * gh * (n - 1)) : 100);
        stats->frames = std::move(wsum);
    }
    return acc;
}

void defects(std::vector<float>& raw, int w, int h, const RawParams& p, float neff) {
    const std::vector<float> in = raw;
    parallel(h - 4, [&](int a, int b) {
        for (int y = a + 2; y < b + 2; y++)
            for (int x = 2; x < w - 2; x++) {
                size_t i = size_t(y) * w + x;
                // The second furthest on each side: two defects can touch.
                float lo = 1e9f, hi = -1e9f, lo2 = 1e9f, hi2 = -1e9f;
                for (int v = -2; v <= 2; v += 2)
                    for (int u = -2; u <= 2; u += 2) {
                        if (!u && !v) continue;
                        float c = in[i + ptrdiff_t(v) * w + u];
                        if (c < lo) { lo2 = lo; lo = c; } else if (c < lo2) lo2 = c;
                        if (c > hi) { hi2 = hi; hi = c; } else if (c > hi2) hi2 = c;
                    }
                if (in[i] >= lo2 && in[i] <= hi2) continue;
                float black = p.black[(y & 1) * 2 + (x & 1)], range = p.white - black;
                float v = (p.noiseS * std::max((hi2 - black) / range, 0.f) + p.noiseO) / std::max(neff, 1.f);
                float room = 0.6f * (hi2 - lo2) + 2 * std::sqrt(v) * range;
                raw[i] = std::clamp(in[i], lo2 - room, hi2 + room);
            }
    });
}

void develop(const std::vector<float>& raw, int w, int h, const RawParams& p, const Shading& sh,
             float neff, uint32_t* out, int strideOut) {
    const size_t n = size_t(w) * h;
    const int* q = kOrder[p.cfa & 3];
    int channel[4];  // quad slot -> R, Gr, Gb, B
    for (int c = 0; c < 4; c++) channel[q[c]] = c;
    float wbMin = std::min({p.wb[0], p.wb[1], p.wb[2], p.wb[3]});
    if (wbMin <= 0) wbMin = 1;

    // 1. White balanced linear Bayer. Saturated channels all clip at the same value.
    Plane cfa(n);
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                int s = (y & 1) * 2 + (x & 1), c = channel[s];
                float v = (raw[size_t(y) * w + x] - p.black[s]) / (p.white - p.black[s]);
                float k = p.wb[c] / wbMin;
                if (sh.w > 1 && sh.h > 1) {
                    float fx = float(x) * (sh.w - 1) / (w - 1), fy = float(y) * (sh.h - 1) / (h - 1);
                    int x0 = std::min(int(fx), sh.w - 2), y0 = std::min(int(fy), sh.h - 2);
                    fx -= x0;
                    fy -= y0;
                    const float* g = &sh.gain[(size_t(y0) * sh.w + x0) * 4 + c];
                    k *= (g[0] * (1 - fx) + g[4] * fx) * (1 - fy) +
                         (g[size_t(sh.w) * 4] * (1 - fx) + g[size_t(sh.w) * 4 + 4] * fx) * fy;
                }
                // Clip before shading so blown areas stay neutral.
                cfa[size_t(y) * w + x] = std::min(v, 1.f) * k;
                if (v >= 0.985f) cfa[size_t(y) * w + x] = std::max(cfa[size_t(y) * w + x], 1.f);
            }
    });

    // Pixels far from all their neighbours of the same colour are defects.
    {
        Plane fixed = cfa;
        parallel(h - 4, [&](int a, int b) {
            for (int y = a + 2; y < b + 2; y++)
                for (int x = 2; x < w - 2; x++) {
                    size_t i = size_t(y) * w + x;
                    // The second furthest on each side: two defects can touch.
                    float lo = 1e9f, hi = -1e9f, lo2 = 1e9f, hi2 = -1e9f;
                    for (int v = -2; v <= 2; v += 2)
                        for (int u = -2; u <= 2; u += 2) {
                            if (!u && !v) continue;
                            float c = cfa[i + ptrdiff_t(v) * w + u];
                            if (c < lo) { lo2 = lo; lo = c; } else if (c < lo2) lo2 = c;
                            if (c > hi) { hi2 = hi; hi = c; } else if (c > hi2) hi2 = c;
                        }
                    // In a clean picture a lone point is more likely a detail.
                    float v = (p.noiseS * std::max(hi2, 0.f) + p.noiseO) / std::max(neff, 1.f);
                    float room = (0.6f * (hi2 - lo2) + 2 * std::sqrt(v)) * (1 - shows(v * 2, (hi2 + lo2) / 2));
                    fixed[i] = std::clamp(cfa[i], lo2 - room, hi2 + room);
                }
        });
        cfa = std::move(fixed);
    }

    // 2. Green, interpolated along the direction with the smaller gradient.
    auto at = [&](int x, int y) -> float {
        // Mirroring keeps the Bayer phase.
        if (x < 0) x = -x;
        if (y < 0) y = -y;
        if (x >= w) x = 2 * (w - 1) - x;
        if (y >= h) y = 2 * (h - 1) - y;
        return cfa[size_t(y) * w + x];
    };
    auto isGreen = [&](int x, int y) {
        int c = channel[(y & 1) * 2 + (x & 1)];
        return c == 1 || c == 2;
    };
    Plane green(n);
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                float c = at(x, y);
                if (isGreen(x, y)) { green[size_t(y) * w + x] = c; continue; }
                float l = at(x - 1, y), r = at(x + 1, y), u = at(x, y - 1), d = at(x, y + 1);
                float lh = 2 * c - at(x - 2, y) - at(x + 2, y), lv = 2 * c - at(x, y - 2) - at(x, y + 2);
                float dh = std::fabs(l - r) + std::fabs(lh), dv = std::fabs(u - d) + std::fabs(lv);
                float gh = std::clamp((l + r) / 2 + lh / 4, std::min(l, r), std::max(l, r));
                float gv = std::clamp((u + d) / 2 + lv / 4, std::min(u, d), std::max(u, d));
                float e = 1e-5f, wh = dv * dv + e, wv = dh * dh + e;
                green[size_t(y) * w + x] = (gh * wh + gv * wv) / (wh + wv);
            }
    });

    // 3. Red and blue from colour differences, then the colour matrix.
    auto gAt = [&](int x, int y) -> float {
        if (x < 0) x = -x;
        if (y < 0) y = -y;
        if (x >= w) x = 2 * (w - 1) - x;
        if (y >= h) y = 2 * (h - 1) - y;
        return green[size_t(y) * w + x];
    };
    Plane Y(n), U(n), V(n);
    const float clip = 1.f;
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                size_t i = size_t(y) * w + x;
                int c = channel[(y & 1) * 2 + (x & 1)];
                auto D = [&](int dx, int dy) { return at(x + dx, y + dy) - gAt(x + dx, y + dy); };
                float g = green[i], R, B;
                if (c == 1 || c == 2) {
                    float hd = (D(-1, 0) + D(1, 0)) / 2, vd = (D(0, -1) + D(0, 1)) / 2;
                    R = g + (c == 1 ? hd : vd);
                    B = g + (c == 1 ? vd : hd);
                } else {
                    float x4 = (D(-1, -1) + D(1, -1) + D(-1, 1) + D(1, 1)) / 4;
                    R = c == 0 ? cfa[i] : g + x4;
                    B = c == 3 ? cfa[i] : g + x4;
                }
                // Fade to neutral where a channel is blown.
                float m = std::max({R, g, B});
                float t = std::clamp((m - 0.9f * clip) / (0.25f * clip), 0.f, 1.f);
                float r1 = p.ccm[0] * R + p.ccm[1] * g + p.ccm[2] * B;
                float g1 = p.ccm[3] * R + p.ccm[4] * g + p.ccm[5] * B;
                float b1 = p.ccm[6] * R + p.ccm[7] * g + p.ccm[8] * B;
                float l = 0.2126f * r1 + 0.7152f * g1 + 0.0722f * b1;
                Y[i] = l;  // the noise goes both ways: clipping it here would lift the blacks
                U[i] = (r1 - l) * (1 - t);
                V[i] = (b1 - l) * (1 - t);
            }
    });
    cfa = Plane();
    green = Plane();

    // Shading lifts the noise along with the corners.
    Plane lift8;
    int sw8 = w / 8 + 1, sh8 = h / 8 + 1;
    lift8.assign(size_t(sw8) * sh8, 1.f);
    if (sh.w > 1 && sh.h > 1) {
        Plane g(size_t(sh.w) * sh.h);
        for (size_t i = 0; i < g.size(); i++) g[i] = (sh.gain[i * 4 + 1] + sh.gain[i * 4 + 2]) / 2;
        for (int y = 0; y < sh8; y++)
            for (int x = 0; x < sw8; x++)
                lift8[size_t(y) * sw8 + x] = sample(g, sh.w, sh.h, float(x) * (sh.w - 1) / (sw8 - 1), float(y) * (sh.h - 1) / (sh8 - 1));
    }
    float many = std::max(neff, 1.f);
    denoise(Y, w, h, [&](int x, int y, float l) {
        float k = lift8[size_t(y / 8) * sw8 + x / 8];
        return (p.noiseS * std::max(l, 0.f) * k + p.noiseO * k * k + 1e-9f) / many;
    });

    // 4. Chroma noise: guided by luma at half resolution, stronger in noisy shots.
    float noise = p.noiseS * 0.1f + p.noiseO;
    int cw = w / 2, ch = h / 2;
    Plane ys, us, vs, ua, ub, va, vb;
    shrink(Y, w, h, 2, ys);
    shrink(U, w, h, 2, us);
    shrink(V, w, h, 2, vs);
    float eps = std::max(noise / std::max(neff, 1.f) * 4, 1e-6f);
    // What shows is the noise after the brightness it gets.
    float shown = noise / many * p.evGain * p.evGain;
    int cr = std::clamp(int(2 * std::sqrt(shown / 2e-5f)), 3, 14);
    guided(ys, us, cw, ch, cr, eps, ua, ub);
    guided(ys, vs, cw, ch, cr, eps, va, vb);

    // 5. Brightness and local tone. Percentiles ignore the brightest 0.5 %.
    std::vector<float> hist;
    for (size_t i = 0; i < ys.size(); i += 37) hist.push_back(ys[i]);
    std::sort(hist.begin(), hist.end());
    auto pct = [&](double k) { return std::max(hist[size_t((hist.size() - 1) * k)], 1e-5f); };
    float hi = pct(0.995) * p.evGain, mid = pct(0.5) * p.evGain;
    // Lift dim scenes, but keep a night scene looking like night.
    float lift = std::clamp(std::sqrt(0.16f / mid), 1.f, 1.8f);
    float gain = p.evGain * std::min(lift, std::max(1.f, 4.f / hi));
    int lw = w / 8, lh = h / 8;
    Plane logs, small, la, lb;
    shrink(ys, cw, ch, 4, small);
    logs.resize(small.size());
    for (size_t i = 0; i < small.size(); i++) logs[i] = std::log2(small[i] * gain + 1e-4f);
    guided(logs, logs, lw, lh, std::max(4, lw / 48), 0.4f, la, lb);
    float top = std::log2(hi / p.evGain * gain + 1e-4f);  // stops over display white
    // Compress only what does not fit: 1 leaves the tone untouched.
    float squeeze = 1 - std::clamp(p.localTone, 0.f, 1.f) * std::clamp((top + 0.6f) / 6.f, 0.f, 0.45f);
    const float pivot = std::log2(0.18f);
    float white = std::exp2(std::max(0.f, (top - pivot) * squeeze + pivot));
    float w2 = std::max(white * white, 1.f);

    // 6. Sharpening on luma, limited by the noise left after the merge.
    Plane soft;
    boxBlur(Y, w, h, 1, soft);
    float amount = std::clamp(p.sharpen, 0.f, 1.f) * 1.6f;
    constexpr int kLut = 4096;
    std::vector<uint8_t> lut(kLut + 1);
    for (int i = 0; i <= kLut; i++) {
        float x = float(i) / kLut;
        float s = srgb(x);
        s = s + 0.10f * (s - 0.5f) * 4 * s * (1 - s);  // mild contrast around the middle
        // Deeper shadows and fuller midtones, fitted to the camera's own JPEG of the same scene.
        s += (s < 0.335f ? 1.8f : 1.9f * (1 - s)) * s * (1 - s) * (s - 0.335f);
        lut[i] = uint8_t(std::clamp(s, 0.f, 1.f) * 255 + 0.5f);
    }
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            for (int x = 0; x < w; x++) {
                size_t i = size_t(y) * w + x;
                float l = Y[i], d = l - soft[i];
                float sigma = std::sqrt((p.noiseS * std::max(soft[i], 0.f) + p.noiseO) / std::max(neff, 1.f));
                float core = 0.5f * sigma;  // most of it is gone by now
                // Below the noise level smooth, above it sharpen.
                float ad = std::fabs(d);
                float k = ad <= core ? -0.6f * shows(sigma * sigma, soft[i]) : amount * (1 - core / ad);
                float lim = 0.35f * soft[i] + 0.002f;
                // Nor does this darken past a share of what is around.
                float l2 = std::max(0.f, l + std::clamp(d * k, -lim, lim));
                if (x && y && x < w - 1 && y < h - 1) {
                    // Where noise shows, no point ends up beyond all its neighbours: those were the dark specks and rims.
                    float lo = 1e9f, hi = -1e9f;
                    for (int v = -1; v <= 1; v++)
                        for (int u = -1; u <= 1; u++) {
                            if (!u && !v) continue;
                            float c = Y[i + ptrdiff_t(v) * w + u];
                            lo = std::min(lo, c);
                            hi = std::max(hi, c);
                        }
                    l2 += (std::clamp(l2, lo, hi) - l2) * shows(sigma * sigma * 4, soft[i]);
                }
                float fx = (x - 0.5f) / 2, fy = (y - 0.5f) / 2;
                float u = sample(ua, cw, ch, fx, fy) * l + sample(ub, cw, ch, fx, fy);
                float v = sample(va, cw, ch, fx, fy) * l + sample(vb, cw, ch, fx, fy);
                // The eye forgives less detail in the colour, but not where there is no noise to hide.
                float even = 0.2f + 0.8f * shows(sigma * sigma * 4, soft[i]);
                u = U[i] + (u - U[i]) * even;
                v = V[i] + (v - V[i]) * even;
                // What the sharpening darkens keeps its hue instead of gaining colour.
                float dim = l > 1e-5f ? std::min(1.f, l2 / l) : 0.f;
                u *= dim;
                v *= dim;
                float tx = (x - 3.5f) / 8, ty = (y - 3.5f) / 8;
                float lg = std::log2(std::max(l * gain, 0.f) + 1e-4f);
                float base = sample(la, lw, lh, tx, ty) * lg + sample(lb, lw, lh, tx, ty);
                float g = gain * std::exp2((base - pivot) * (squeeze - 1));
                float R = (l2 + u) * g, B = (l2 + v) * g;
                float G = (l2 - (0.2126f * u + 0.0722f * v) / 0.7152f) * g;
                float L = l2 * g;
                // Extended Reinhard on luma keeps the hue; the scene white lands on 1.
                float m = std::max(L, 1e-6f);
                float k2 = L > 0.18f ? (0.18f + (1 - 0.18f) * ((m - 0.18f) / (1 - 0.18f)) *
                                        (1 + (m - 0.18f) / w2) / (1 + (m - 0.18f) / (1 - 0.18f) * 0.999f)) / m
                                     : 1;
                // The formula above only applies with headroom; plain scenes stay linear.
                float mixv = std::clamp((white - 1) * 2, 0.f, 1.f);
                float s = 1 + (k2 - 1) * mixv;
                // In this order something that is not a number ends up black, not out of the table.
                auto conv = [&](float c) {
                    return uint32_t(lut[int(std::min(std::max(0.f, c * s), 1.f) * kLut + 0.5f)]);
                };
                out[size_t(y) * strideOut + x] = 0xff000000u | conv(B) << 16 | conv(G) << 8 | conv(R);
            }
        }
    });
}

Gain compare(const uint32_t* now, int stride, const uint32_t* before, int strideBefore, int w, int h) {
    constexpr int kBlock = 32;
    int bw = (w - 2) / kBlock, bh = (h - 2) / kBlock;
    struct Tile { float now, before; int back; };
    std::vector<Tile> t(size_t(std::max(bw, 0)) * std::max(bh, 0));
    if (t.empty()) return {1, 1, 0};
    auto light = [](uint32_t c) { return float((c & 255) * 77 + (c >> 8 & 255) * 150 + (c >> 16 & 255) * 29) / 256; };
    parallel(bh, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < bw; x++) {
                Tile& o = t[size_t(y) * bw + x];
                auto fine = [&](const uint32_t* px, int s) {
                    float e = 0;
                    for (int v = 0; v < kBlock; v++) {
                        const uint32_t* p = px + size_t(1 + y * kBlock + v) * s + 1 + x * kBlock;
                        for (int u = 0; u < kBlock; u++, p++) {
                            float d = light(p[0]) - (light(p[-1]) + light(p[1]) + light(p[-s]) + light(p[s])) / 4;
                            e += d * d;
                        }
                    }
                    return std::sqrt(e / (kBlock * kBlock));
                };
                o.now = fine(now, stride);
                o.before = fine(before, strideBefore);
                o.back = 0;
                for (int v = 0; v < kBlock; v += 4)
                    for (int u = 0; u < kBlock; u += 4) {
                        int xx = 1 + x * kBlock + u, yy = 1 + y * kBlock + v;
                        o.back += light(before[size_t(yy) * strideBefore + xx]) > 250 && light(now[size_t(yy) * stride + xx]) < 238;
                    }
            }
    });
    int64_t back = 0;
    for (const Tile& x : t) back += x.back;
    std::sort(t.begin(), t.end(), [](const Tile& a, const Tile& b) { return a.now + a.before < b.now + b.before; });
    auto ratio = [&](size_t from, size_t to) {
        std::vector<float> r;
        for (size_t i = from; i < to; i++) r.push_back((t[i].now + 0.05f) / (t[i].before + 0.05f));
        if (r.empty()) return 1.f;
        std::nth_element(r.begin(), r.begin() + r.size() / 2, r.end());
        return r[r.size() / 2];
    };
    return {ratio(t.size() / 2, t.size()), ratio(0, t.size() / 10), float(back) / (t.size() * 64)};
}

void unwarp(uint32_t* px, int w, int h, int stride, const std::vector<float>& c) {
    std::vector<uint32_t> from(size_t(w) * h);
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++) std::copy_n(px + size_t(y) * stride, w, &from[size_t(y) * w]);
    });
    float cx = (w - 1) / 2.f, cy = (h - 1) / 2.f, r2 = 4.f / (float(w) * w + float(h) * h);
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                float dx = x - cx, dy = y - cy, q = (dx * dx + dy * dy) * r2, k = 0;
                for (size_t i = c.size(); i--;) k = (k + c[i]) * q;
                k *= q;
                if (std::fabs(k) * (std::fabs(dx) + std::fabs(dy)) < 0.05f) continue;
                float sx = std::clamp(x + dx * k, 1.f, w - 3.f), sy = std::clamp(y + dy * k, 1.f, h - 3.f);
                int x0 = int(sx), y0 = int(sy);
                auto cubic = [](float t, float* o) {
                    o[0] = ((-0.5f * t + 1) * t - 0.5f) * t;
                    o[1] = (1.5f * t - 2.5f) * t * t + 1;
                    o[2] = ((-1.5f * t + 2) * t + 0.5f) * t;
                    o[3] = (0.5f * t - 0.5f) * t * t;
                };
                float wx[4], wy[4], s[3] = {};
                cubic(sx - x0, wx);
                cubic(sy - y0, wy);
                for (int v = 0; v < 4; v++) {
                    const uint32_t* p = &from[size_t(y0 + v - 1) * w + x0 - 1];
                    for (int u = 0; u < 4; u++) {
                        float g = wx[u] * wy[v];
                        s[0] += g * (p[u] & 255);
                        s[1] += g * (p[u] >> 8 & 255);
                        s[2] += g * (p[u] >> 16 & 255);
                    }
                }
                auto put = [](float v) { return uint32_t(std::clamp(v, 0.f, 255.f) + 0.5f); };
                px[size_t(y) * stride + x] = 0xff000000u | put(s[2]) << 16 | put(s[1]) << 8 | put(s[0]);
            }
    });
}

void matchColor(uint32_t* px, int w, int h, int stride, const uint32_t* ref, int rw, int rh, int rstride) {
    // Colour differences, and how much of each term of the picture makes them in the reference.
    constexpr int kTerms = 6;
    struct Point { float x[kTerms], u, v, l0, l; };
    auto split = [](float r, float g, float b, float* l, float* u, float* v) {
        *l = 0.299f * r + 0.587f * g + 0.114f * b;
        *u = r - *l;
        *v = b - *l;
    };
    auto terms = [](float l, float u, float v, float* x) {
        x[0] = u; x[1] = v; x[2] = u * (l - 0.5f); x[3] = v * (l - 0.5f); x[4] = l * (1 - l); x[5] = l * (1 - l) * (l - 0.5f);
    };
    std::vector<Point> pts(size_t(rw) * rh);
    parallel(rh, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < rw; x++) {
                int x0 = int(int64_t(x) * w / rw), x1 = std::max(int(int64_t(x + 1) * w / rw), x0 + 1);
                int y0 = int(int64_t(y) * h / rh), y1 = std::max(int(int64_t(y + 1) * h / rh), y0 + 1);
                int64_t s[3] = {};
                for (int v = y0; v < y1; v++)
                    for (int u = x0; u < x1; u++) {
                        uint32_t c = px[size_t(v) * stride + u];
                        s[0] += c & 255; s[1] += c >> 8 & 255; s[2] += c >> 16 & 255;
                    }
                float k = 1 / (255.f * (x1 - x0) * (y1 - y0)), l, u, v;
                Point& p = pts[size_t(y) * rw + x];
                split(s[0] * k, s[1] * k, s[2] * k, &l, &u, &v);
                terms(l, u, v, p.x);
                p.l0 = l;
                uint32_t c = ref[size_t(y) * rstride + x];
                split((c & 255) / 255.f, (c >> 8 & 255) / 255.f, (c >> 16 & 255) / 255.f, &p.l, &p.u, &p.v);
            }
    });
    // The same for the brightness, with a curve that leaves black and white where they are.
    double la = 0, lb = 0;
    for (int round = 0; round < 6; round++) {
        double aa = 1e-4 * double(pts.size()), bb = aa * 0.1, ab = 0, ay = 0, by = 0;
        for (const Point& p : pts) {
            double e = la * p.x[4] + lb * p.x[5] - (p.l - p.l0), k = 1 / (1 + e * e / (0.06 * 0.06));
            aa += k * p.x[4] * p.x[4]; bb += k * p.x[5] * p.x[5]; ab += k * p.x[4] * p.x[5];
            ay += k * p.x[4] * (p.l - p.l0); by += k * p.x[5] * (p.l - p.l0);
        }
        double det = aa * bb - ab * ab;
        la = (ay * bb - by * ab) / det;
        lb = (by * aa - ay * ab) / det;
    }
    float ca = std::clamp(float(la), -0.6f, 0.6f), cb = std::clamp(float(lb), -1.f, 1.f);
    // Then area by area: the contrast the camera gave to each, as a line from our brightness to its
    // own. Not where it lost what we have: blown lights and blocked shadows stay ours.
    Plane ours(pts.size()), wanted(pts.size()), ka, kb;
    for (size_t i = 0; i < pts.size(); i++) {
        const Point& p = pts[i];
        float o = std::clamp(p.l0 + ca * p.x[4] + cb * p.x[5], 0.f, 1.f);
        float lost = std::clamp((p.l - 0.90f) / 0.08f, 0.f, 1.f) * (o < p.l);
        lost = std::max(lost, std::clamp((0.05f - p.l) / 0.04f, 0.f, 1.f) * (o > p.l));
        ours[i] = o;
        wanted[i] = p.l + (o - p.l) * lost;
    }
    guided(ours, wanted, rw, rh, std::max(3, rw / 40), 4e-4f, ka, kb);
    // Least squares, leaning towards no change; each round trusts less what did not fit.
    double m[2][kTerms] = {{1}, {0, 1}};
    for (int round = 0; round < 6; round++) {
        double A[2][kTerms][kTerms + 1] = {};
        for (const Point& p : pts)
            for (int c = 0; c < 2; c++) {
                double e = -(c ? p.v : p.u);
                for (int i = 0; i < kTerms; i++) e += m[c][i] * p.x[i];
                double k = 1 / (1 + e * e / (0.03 * 0.03));
                for (int i = 0; i < kTerms; i++) {
                    for (int j = 0; j < kTerms; j++) A[c][i][j] += k * p.x[i] * p.x[j];
                    A[c][i][kTerms] += k * p.x[i] * (c ? p.v : p.u);
                }
            }
        for (int c = 0; c < 2; c++) {
            auto& a = A[c];
            double lean = 2e-4 * double(pts.size());
            for (int i = 0; i < kTerms; i++) {
                a[i][i] += lean;
                if (i == c) a[i][kTerms] += lean;
            }
            for (int i = 0; i < kTerms; i++) {  // positive definite: no pivoting needed
                for (int r = 0; r < kTerms; r++) {
                    if (r == i) continue;
                    double f = a[r][i] / a[i][i];
                    for (int j = i; j <= kTerms; j++) a[r][j] -= f * a[i][j];
                }
            }
            for (int i = 0; i < kTerms; i++) m[c][i] = a[i][kTerms] / a[i][i];
        }
    }
    // The line around middle grey, so that limiting its slope does not move the brightness much.
    for (size_t i = 0; i < kb.size(); i++) kb[i] += ka[i] * ours[i] - ours[i];
    for (size_t i = 0; i < kb.size(); i++) kb[i] -= (std::clamp(ka[i], 0.5f, 2.2f) - 1) * (ours[i] - 0.5f);
    Plane lift;
    boxBlur(kb, rw, rh, 1, lift);
    auto shift = [&](float x, float y) { return sample(lift, rw, rh, x, y); };
    float f[2][kTerms];
    for (int c = 0; c < 2; c++) for (int i = 0; i < kTerms; i++) f[c][i] = float(m[c][i]);
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                uint32_t& c = px[size_t(y) * stride + x];
                float l, u, v, t[kTerms];
                split((c & 255) / 255.f, (c >> 8 & 255) / 255.f, (c >> 16 & 255) / 255.f, &l, &u, &v);
                terms(l, u, v, t);
                u = v = 0;
                for (int i = 0; i < kTerms; i++) { u += f[0][i] * t[i]; v += f[1][i] * t[i]; }
                l = std::clamp(l + ca * t[4] + cb * t[5], 0.f, 1.f);
                float rx = (x + 0.5f) * rw / w - 0.5f, ry = (y + 0.5f) * rh / h - 0.5f;
                l = std::clamp(sample(ka, rw, rh, rx, ry), 0.5f, 2.2f) * (l - 0.5f) + 0.5f + shift(rx, ry);
                auto put = [](float k) { return uint32_t(std::clamp(k, 0.f, 1.f) * 255 + 0.5f); };
                c = 0xff000000u | put(l + v) << 16 | put(l - (0.299f * u + 0.114f * v) / 0.587f) << 8 | put(l + u);
            }
    });
}

}  // namespace engine
