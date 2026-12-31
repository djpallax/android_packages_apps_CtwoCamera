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

void parallel(int n, const std::function<void(int, int)>& fn) {
    if (n <= 0) return;
    int t = std::clamp(int(std::thread::hardware_concurrency()), 1, 8);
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
        float v = mgg[i] - mg[i] * mg[i], c = mgp[i] - mg[i] * mp[i];
        gg[i] = c / (v + eps);
        gp[i] = mp[i] - gg[i] * mg[i];
    }
    boxBlur(gg, w, h, r, ca);
    boxBlur(gp, w, h, r, cb);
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

    // Variance of the difference of two 3x3 averaged luma values.
    auto var = [&](float s) {
        // The floor covers quantisation, and cameras that report no read noise.
        return 2 * (p.noiseS * std::max(s, 0.f) + p.noiseO + 1e-7f) / 4 / 9;
    };
    int tx = (gw + kTile - 1) / kTile;
    double used = 0;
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
        std::vector<double> rows(gh, 0.0);
        parallel(gh, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                double u = 0;
                for (int x = 0; x < gw; x++) {
                    size_t i = size_t(y) * gw + x;
                    float e = blur[i];
                    if (e > 1e7f || diff[i] > 1e8f) continue;
                    float k = 1 - e * e / (kReject * var(gref[i]));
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
        stats->reference = ref;
        stats->usedPct = int(n > 1 ? 100 * used / (double(gw) * gh * (n - 1)) : 100);
    }
    return acc;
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
                Y[i] = std::max(l, 0.f);
                U[i] = (r1 - l) * (1 - t);
                V[i] = (b1 - l) * (1 - t);
            }
    });
    cfa = Plane();
    green = Plane();

    // 4. Chroma noise: guided by luma at half resolution, stronger in noisy shots.
    float noise = p.noiseS * 0.1f + p.noiseO;
    int cw = w / 2, ch = h / 2;
    Plane ys, us, vs, ua, ub, va, vb;
    shrink(Y, w, h, 2, ys);
    shrink(U, w, h, 2, us);
    shrink(V, w, h, 2, vs);
    float eps = std::max(noise / std::max(neff, 1.f) * 4, 1e-6f);
    int cr = noise / std::max(neff, 1.f) > 2e-5f ? 6 : 3;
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
                float core = 1.2f * sigma;
                // Below the noise level smooth, above it sharpen.
                float ad = std::fabs(d);
                float k = ad <= core ? -0.6f : amount * (1 - core / ad);
                float lim = 0.35f * soft[i] + 0.002f;
                float l2 = std::max(0.f, l + std::clamp(d * k, -lim, lim));
                float fx = (x - 0.5f) / 2, fy = (y - 0.5f) / 2;
                float u = sample(ua, cw, ch, fx, fy) * l + sample(ub, cw, ch, fx, fy);
                float v = sample(va, cw, ch, fx, fy) * l + sample(vb, cw, ch, fx, fy);
                float tx = (x - 3.5f) / 8, ty = (y - 3.5f) / 8;
                float lg = std::log2(l * gain + 1e-4f);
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
                auto conv = [&](float c) {
                    return uint32_t(lut[int(std::clamp(c * s, 0.f, 1.f) * kLut + 0.5f)]);
                };
                out[size_t(y) * strideOut + x] = 0xff000000u | conv(B) << 16 | conv(G) << 8 | conv(R);
            }
        }
    });
}

}  // namespace engine
