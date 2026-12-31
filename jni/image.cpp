/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 *
 * Panorama, document and look processing on RGBA images.
 */
#include "engine.h"

#include <algorithm>
#include <cmath>

namespace engine {

namespace {

inline float lum(uint32_t c) {
    return (0.299f * (c & 255) + 0.587f * (c >> 8 & 255) + 0.114f * (c >> 16 & 255)) / 255;
}

inline uint32_t pack(float r, float g, float b) {
    auto q = [](float v) { return uint32_t(std::clamp(v, 0.f, 255.f) + 0.5f); };
    return 0xff000000u | q(b) << 16 | q(g) << 8 | q(r);
}

uint32_t bilinear(const uint32_t* px, int w, int h, int stride, float x, float y) {
    if (!(x >= -0.5f && y >= -0.5f && x <= w - 0.5f && y <= h - 0.5f)) return 0;
    x = std::clamp(x, 0.f, float(w - 1));
    y = std::clamp(y, 0.f, float(h - 1));
    int x0 = int(x), y0 = int(y), x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
    float fx = x - x0, fy = y - y0;
    uint32_t c[4] = {px[size_t(y0) * stride + x0], px[size_t(y0) * stride + x1],
                     px[size_t(y1) * stride + x0], px[size_t(y1) * stride + x1]};
    float k[4] = {(1 - fx) * (1 - fy), fx * (1 - fy), (1 - fx) * fy, fx * fy};
    float o[3] = {};
    for (int i = 0; i < 4; i++)
        for (int j = 0; j < 3; j++) o[j] += k[i] * float(c[i] >> (8 * j) & 255);
    return pack(o[0], o[1], o[2]);
}

void shrinkLuma(const uint32_t* px, int w, int h, int stride, int f, std::vector<float>& o, int& ow, int& oh) {
    ow = w / f;
    oh = h / f;
    o.assign(size_t(ow) * oh, 0);
    for (int y = 0; y < oh; y++)
        for (int x = 0; x < ow; x++) {
            float s = 0;
            for (int k = 0; k < f; k++)
                for (int l = 0; l < f; l++) s += lum(px[size_t(y * f + k) * stride + x * f + l]);
            o[size_t(y) * ow + x] = s / (f * f);
        }
}

// Mean difference of the overlap of b, displaced by (dx, dy), over a.
float overlapCost(const std::vector<float>& a, const std::vector<float>& b, int w, int h, int dx, int dy, int step) {
    int xa = std::max(0, dx), xb = std::min(w, w + dx), ya = std::max(0, dy), yb = std::min(h, h + dy);
    float s = 0, ma = 0, mb = 0;
    int n = 0;
    for (int y = ya; y < yb; y += step)
        for (int x = xa; x < xb; x += step) {
            ma += a[size_t(y) * w + x];
            mb += b[size_t(y - dy) * w + x - dx];
            n++;
        }
    if (!n) return 1e9f;
    float off = (ma - mb) / n;  // tolerate an exposure change
    for (int y = ya; y < yb; y += step)
        for (int x = xa; x < xb; x += step)
            s += std::fabs(a[size_t(y) * w + x] - b[size_t(y - dy) * w + x - dx] - off);
    return s / n;
}

}  // namespace

// -------------------------------------------------------------------- panorama

Panorama::Panorama(int w, int h, float focalPx) : w_(w), h_(h), f_(focalPx) {
    cw_ = std::max(16, int(2 * f_ * std::atan(w / 2.f / f_)) & ~1);
}

void Panorama::project(const uint32_t* px, int stride, std::vector<uint32_t>* out) const {
    out->resize(size_t(cw_) * h_);
    parallel(h_, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < cw_; x++) {
                float t = (x - (cw_ - 1) / 2.f) / f_;
                float sx = f_ * std::tan(t) + (w_ - 1) / 2.f;
                float sy = (y - (h_ - 1) / 2.f) / std::cos(t) + (h_ - 1) / 2.f;
                (*out)[size_t(y) * cw_ + x] = bilinear(px, w_, h_, stride, sx, sy);
            }
    });
}

int Panorama::add(const uint32_t* px, int stride) {
    View v{0, 0, {}};
    project(px, stride, &v.px);
    int f = std::max(1, h_ / 270);
    std::vector<float> g;
    int gw, gh;
    // Skip the rows the projection leaves without image.
    int trim = int((h_ - h_ * std::cos((cw_ - 1) / 2.f / f_)) / 2) + 2;
    shrinkLuma(v.px.data() + size_t(trim) * cw_, cw_, h_ - 2 * trim, cw_, f, g, gw, gh);
    if (views_.empty()) {
        views_.push_back(std::move(v));
        last_ = std::move(g);
        lw_ = gw;
        lh_ = gh;
        return cw_;
    }
    // Exhaustive search on a coarse grid, then refine. At least 35 % must overlap.
    int mx = gw * 65 / 100, my = gh / 10;
    float best = 1e9f;
    int bx = 0, by = 0;
    int ny = 2 * (my / 2) + 1;
    std::vector<float> rowBest(ny, 1e9f);
    std::vector<int> rowX(ny, 0);
    parallel(ny, [&](int a, int b) {
        for (int j = a; j < b; j++)
            for (int dx = -mx; dx <= mx; dx += 2) {
                float c = overlapCost(last_, g, gw, gh, dx, (j - my / 2) * 2, 4);
                if (c < rowBest[j]) { rowBest[j] = c; rowX[j] = dx; }
            }
    });
    for (int j = 0; j < ny; j++)
        if (rowBest[j] < best) { best = rowBest[j]; bx = rowX[j]; by = (j - my / 2) * 2; }
    int cx = bx, cy = by;
    best = 1e9f;
    for (int dy = cy - 2; dy <= cy + 2; dy++)
        for (int dx = cx - 2; dx <= cx + 2; dx++) {
            float c = overlapCost(last_, g, gw, gh, dx, dy, 2);
            if (c < best) { best = c; bx = dx; by = dy; }
        }
    // Refuse featureless or wrong matches: they must beat a clearly wrong position.
    float wrong = overlapCost(last_, g, gw, gh, bx > 0 ? bx - gw / 5 : bx + gw / 5, by, 2);
    if (best > 0.09f || best + 0.002f > wrong * 0.8f) return -1;
    if (std::abs(bx) < gw / 6) return width();  // not enough new content yet
    int dir = bx > 0 ? 1 : -1;
    if (dir_ && dir != dir_) return width();
    dir_ = dir;
    // Full resolution refinement on a sparse grid.
    const View& pv = views_.back();
    int fx = bx * f, fy = by * f;
    float fb = 1e9f;
    int rx = fx, ry = fy;
    for (int dy = fy - f; dy <= fy + f; dy++)
        for (int dx = fx - f; dx <= fx + f; dx++) {
            int xa = std::max(0, dx), xb = std::min(cw_, cw_ + dx);
            int ya = std::max(h_ / 6, h_ / 6 + dy), yb = std::min(h_ * 5 / 6, h_ * 5 / 6 + dy);
            float s = 0;
            int n = 0;
            for (int y = ya; y < yb; y += 9)
                for (int x = xa; x < xb; x += 9) {
                    s += std::fabs(lum(pv.px[size_t(y) * cw_ + x]) - lum(v.px[size_t(y - dy) * cw_ + x - dx]));
                    n++;
                }
            if (n && s / n < fb) { fb = s / n; rx = dx; ry = dy; }
        }
    v.x = pv.x + rx;
    v.y = pv.y + ry;
    views_.push_back(std::move(v));
    last_ = std::move(g);
    return width();
}

int Panorama::width() const {
    if (views_.empty()) return 0;
    return std::abs(views_.back().x - views_.front().x) + cw_;
}

bool Panorama::finish(std::vector<uint32_t>* out, int* ow, int* oh) const {
    if (views_.size() < 2) return false;
    int x0 = 1 << 30, x1 = -(1 << 30), y0 = -(1 << 30), y1 = 1 << 30;
    // The cylinder bends the top and bottom edges: keep only rows every view covers.
    float edge = std::cos((cw_ - 1) / 2.f / f_);
    int trim = int((h_ - h_ * edge) / 2) + 2;
    for (auto& v : views_) {
        x0 = std::min(x0, v.x);
        x1 = std::max(x1, v.x + cw_);
        y0 = std::max(y0, v.y + trim);
        y1 = std::min(y1, v.y + h_ - trim);
    }
    if (y1 - y0 < h_ / 3) return false;
    int W = x1 - x0, H = y1 - y0;
    // Match the brightness of each view to the previous one over their overlap.
    std::vector<float> gain(views_.size(), 1.f);
    for (size_t i = 1; i < views_.size(); i++) {
        const View &a = views_[i - 1], &b = views_[i];
        double sa = 1, sb = 1;
        for (int y = y0; y < y1; y += 8)
            for (int x = std::max(a.x, b.x); x < std::min(a.x, b.x) + cw_; x += 8) {
                sa += lum(a.px[size_t(y - a.y) * cw_ + x - a.x]);
                sb += lum(b.px[size_t(y - b.y) * cw_ + x - b.x]);
            }
        gain[i] = gain[i - 1] * float(std::clamp(sa / sb, 0.8, 1.25));
    }
    double mean = 0;
    for (float g : gain) mean += g;
    mean /= double(gain.size());
    out->assign(size_t(W) * H, 0xff000000u);
    parallel(H, [&](int a, int b) {
        for (int yy = a; yy < b; yy++)
            for (int xx = 0; xx < W; xx++) {
                int X = xx + x0, Y = yy + y0;
                float s[3] = {}, k = 0;
                for (size_t i = 0; i < views_.size(); i++) {
                    const View& v = views_[i];
                    int lx = X - v.x;
                    if (lx < 1 || lx >= cw_ - 1) continue;
                    // Steep weight: a narrow blend near the seam hides it without ghosts.
                    float d = std::min(lx, cw_ - 1 - lx) / float(cw_ / 2);
                    float q = d * d;
                    q = q * q;
                    q = q * q + 1e-9f;
                    uint32_t c = v.px[size_t(Y - v.y) * cw_ + lx];
                    if (!c) continue;
                    float g = q * gain[i] / float(mean);
                    for (int j = 0; j < 3; j++) s[j] += g * float(c >> (8 * j) & 255);
                    k += q;
                }
                if (k > 0) (*out)[size_t(yy) * W + xx] = pack(s[0] / k, s[1] / k, s[2] / k);
            }
    });
    *ow = W;
    *oh = H;
    return true;
}

// -------------------------------------------------------------------- document

bool findPage(const uint32_t* px, int w, int h, int stride, float c[8]) {
    int f = std::max(1, std::max(w, h) / 400);
    std::vector<float> g;
    int gw, gh;
    shrinkLuma(px, w, h, stride, f, g, gw, gh);
    // Otsu threshold.
    int hist[256] = {};
    for (float v : g) hist[std::clamp(int(v * 255), 0, 255)]++;
    double total = double(g.size()), sum = 0, sb = 0, wb = 0, bestV = -1;
    for (int i = 0; i < 256; i++) sum += i * double(hist[i]);
    int th = 128;
    for (int i = 0; i < 256; i++) {
        wb += hist[i];
        if (wb == 0 || wb == total) continue;
        sb += i * double(hist[i]);
        double d = sb / wb - (sum - sb) / (total - wb), v = wb * (total - wb) * d * d;
        if (v > bestV) { bestV = v; th = i; }
    }
    // Largest bright component.
    std::vector<int> label(g.size(), 0), stack;
    int bestLabel = 0, bestCount = 0, next = 0;
    for (size_t s = 0; s < g.size(); s++) {
        if (label[s] || g[s] * 255 <= th) continue;
        int count = 0;
        label[s] = ++next;
        stack.assign(1, int(s));
        while (!stack.empty()) {
            int i = stack.back(), x = i % gw, y = i / gw;
            stack.pop_back();
            count++;
            const int nb[4][2] = {{x - 1, y}, {x + 1, y}, {x, y - 1}, {x, y + 1}};
            for (auto& k : nb) {
                if (k[0] < 0 || k[1] < 0 || k[0] >= gw || k[1] >= gh) continue;
                int j = k[1] * gw + k[0];
                if (!label[j] && g[j] * 255 > th) { label[j] = next; stack.push_back(j); }
            }
        }
        if (count > bestCount) { bestCount = count; bestLabel = next; }
    }
    if (bestCount < gw * gh * 15 / 100) return false;
    float ext[4] = {1e9f, -1e9f, -1e9f, 1e9f};  // min x+y, max x-y, max x+y, min x-y
    float pt[8] = {};
    for (int y = 0; y < gh; y++)
        for (int x = 0; x < gw; x++) {
            if (label[size_t(y) * gw + x] != bestLabel) continue;
            float s = float(x + y), d = float(x - y);
            auto put = [&](int k, float v) { ext[k] = v; pt[2 * k] = float(x); pt[2 * k + 1] = float(y); };
            if (s < ext[0]) put(0, s);
            if (d > ext[1]) put(1, d);
            if (s > ext[2]) put(2, s);
            if (d < ext[3]) put(3, d);
        }
    // The quadrilateral must be convex and mostly filled by the component.
    float area = 0;
    for (int i = 0; i < 4; i++) {
        int j = (i + 1) % 4;
        area += pt[2 * i] * pt[2 * j + 1] - pt[2 * j] * pt[2 * i + 1];
    }
    area = std::fabs(area) / 2;
    if (area < gw * gh * 0.15f || bestCount < area * 0.7f || bestCount > area * 1.15f) return false;
    for (int i = 0; i < 4; i++) {
        c[2 * i] = (pt[2 * i] + 0.5f) * f;
        c[2 * i + 1] = (pt[2 * i + 1] + 0.5f) * f;
    }
    return true;
}

void warpPage(const uint32_t* px, int w, int h, int stride, const float c[8], uint32_t* out, int ow, int oh) {
    // Homography from the unit square to the quadrilateral (Heckbert).
    float x0 = c[0], y0 = c[1], x1 = c[2], y1 = c[3], x2 = c[4], y2 = c[5], x3 = c[6], y3 = c[7];
    float dx1 = x1 - x2, dx2 = x3 - x2, sx = x0 - x1 + x2 - x3;
    float dy1 = y1 - y2, dy2 = y3 - y2, sy = y0 - y1 + y2 - y3;
    float det = dx1 * dy2 - dx2 * dy1;
    if (std::fabs(det) < 1e-6f) det = 1e-6f;
    float g = (sx * dy2 - dx2 * sy) / det, hh = (dx1 * sy - sx * dy1) / det;
    float a = x1 - x0 + g * x1, b = x3 - x0 + hh * x3, d = y1 - y0 + g * y1, e = y3 - y0 + hh * y3;
    parallel(oh, [&](int ya, int yb) {
        for (int y = ya; y < yb; y++)
            for (int x = 0; x < ow; x++) {
                float u = (x + 0.5f) / ow, v = (y + 0.5f) / oh, k = 1 / (g * u + hh * v + 1);
                out[size_t(y) * ow + x] =
                    bilinear(px, w, h, stride, (a * u + b * v + x0) * k, (d * u + e * v + y0) * k) | 0xff000000u;
            }
    });
}

void cleanPage(uint32_t* px, int w, int h, int stride) {
    // Paper brightness: the maximum of each cell, smoothed.
    int f = std::max(8, std::min(w, h) / 40), gw = (w + f - 1) / f, gh = (h + f - 1) / f;
    std::vector<float> m(size_t(gw) * gh, 0), t;
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            float& v = m[size_t(y / f) * gw + x / f];
            v = std::max(v, lum(px[size_t(y) * stride + x]));
        }
    for (int pass = 0; pass < 3; pass++) {
        t = m;
        for (int y = 0; y < gh; y++)
            for (int x = 0; x < gw; x++) {
                float s = 0, n = 0, mx = 0;
                for (int k = std::max(0, y - 1); k <= std::min(gh - 1, y + 1); k++)
                    for (int l = std::max(0, x - 1); l <= std::min(gw - 1, x + 1); l++) {
                        s += t[size_t(k) * gw + l];
                        mx = std::max(mx, t[size_t(k) * gw + l]);
                        n++;
                    }
                m[size_t(y) * gw + x] = pass == 0 ? mx : s / n;
            }
    }
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                float fx = std::clamp((x + 0.5f) / f - 0.5f, 0.f, float(gw - 1));
                float fy = std::clamp((y + 0.5f) / f - 0.5f, 0.f, float(gh - 1));
                int xi = int(fx), yi = int(fy), xj = std::min(xi + 1, gw - 1), yj = std::min(yi + 1, gh - 1);
                fx -= xi;
                fy -= yi;
                float bg = (m[size_t(yi) * gw + xi] * (1 - fx) + m[size_t(yi) * gw + xj] * fx) * (1 - fy) +
                           (m[size_t(yj) * gw + xi] * (1 - fx) + m[size_t(yj) * gw + xj] * fx) * fy;
                float k = 1 / std::max(bg, 0.15f);
                uint32_t& c = px[size_t(y) * stride + x];
                float o[3];
                for (int j = 0; j < 3; j++) {
                    float v = std::min(1.f, float(c >> (8 * j) & 255) / 255 * k);
                    v = std::clamp((v - 0.12f) / 0.78f, 0.f, 1.f);
                    o[j] = v * 255;
                }
                c = pack(o[0], o[1], o[2]);
            }
    });
}

// ------------------------------------------------------------------------ look

void applyLook(uint32_t* px, int w, int h, int stride, const Look& l) {
    parallel(h, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w; x++) {
                uint32_t& c = px[size_t(y) * stride + x];
                float v[3] = {float(c & 255) / 255, float(c >> 8 & 255) / 255, float(c >> 16 & 255) / 255};
                v[0] *= 1 + 0.12f * l.warmth;
                v[2] *= 1 - 0.12f * l.warmth;
                float y0 = 0.2126f * v[0] + 0.7152f * v[1] + 0.0722f * v[2];
                float sat = l.saturation * (1 - l.mono);
                float dx = float(x) / w - 0.5f, dy = float(y) / h - 0.5f;
                float vig = 1 - l.vignette * std::clamp((dx * dx + dy * dy) * 2, 0.f, 1.f);
                for (float& k : v) {
                    k = y0 + (k - y0) * sat;
                    k = (k - 0.5f) * l.contrast + 0.5f;
                    k = (k * (1 - l.fade) + l.fade * 0.5f * (0.3f + k)) * vig;
                }
                c = pack(v[0] * 255, v[1] * 255, v[2] * 255);
            }
    });
}

void Stack::add(const uint32_t* px, int stride, bool lighten) {
    n_++;
    parallel(h_, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w_; x++) {
                uint32_t c = px[size_t(y) * stride + x];
                uint16_t* s = &sum_[(size_t(y) * w_ + x) * 3];
                for (int j = 0; j < 3; j++) {
                    uint16_t v = c >> (8 * j) & 255;
                    s[j] = lighten ? std::max(s[j], v) : uint16_t(s[j] + v);
                }
            }
    });
}

void Stack::finish(uint32_t* out, int stride, bool lighten) const {
    float k = lighten || !n_ ? 1.f : 1.f / n_;
    for (int y = 0; y < h_; y++)
        for (int x = 0; x < w_; x++) {
            const uint16_t* s = &sum_[(size_t(y) * w_ + x) * 3];
            out[size_t(y) * stride + x] = pack(s[0] * k, s[1] * k, s[2] * k);
        }
}

}  // namespace engine
