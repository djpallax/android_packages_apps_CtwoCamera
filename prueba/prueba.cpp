// SPDX-FileCopyrightText: The LineageOS Project
// SPDX-License-Identifier: Apache-2.0

// Pruebas del motor en la PC: sinteticas (con verificacion) y con rafagas RAW reales.
#include "../jni/engine.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <random>
#include <string>
using namespace engine;
static int bad = 0;
#define CHECK(c, ...) do { bool ok_ = (c); printf("%s ", ok_ ? "OK  " : "MAL "); printf(__VA_ARGS__); puts(""); if (!ok_) bad++; } while (0)
static double now() { return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count(); }
static void ppm(const std::string& f, const uint32_t* p, int w, int h) {
    FILE* o = fopen(f.c_str(), "wb"); fprintf(o, "P6\n%d %d\n255\n", w, h);
    std::vector<uint8_t> r(w * 3);
    for (int y = 0; y < h; y++) { for (int x = 0; x < w; x++) for (int j = 0; j < 3; j++) r[x * 3 + j] = p[size_t(y) * w + x] >> (8 * j); fwrite(r.data(), 1, r.size(), o); }
    fclose(o);
}
static RawParams params(float S, float O) {
    RawParams p{}; for (auto& b : p.black) b = 64; p.white = 1023; p.noiseS = S; p.noiseO = O; p.cfa = 0;
    for (auto& k : p.wb) k = 1; for (int i = 0; i < 9; i += 4) p.ccm[i] = 1; p.evGain = 1; p.sharpen = 0.4f; p.localTone = 0.7f; return p;
}
static float scene(float x, float y) { return 0.35f + 0.12f * std::sin(x * 0.05f) * std::cos(y * 0.043f) + ((int(x / 37) + int(y / 41)) & 1 ? 0.08f : 0); }
static void synthMerge() {
    int w = 1024, h = 768; RawParams p = params(4e-4f, 2e-6f); std::mt19937 rng(1); std::normal_distribution<float> N;
    std::vector<std::vector<uint16_t>> fr; std::vector<float> truth(size_t(w) * h);
    int sh[8][2] = {{0,0},{6,-4},{-10,8},{14,2},{-22,-16},{30,12},{4,40},{-60,20}};
    for (int k = 0; k < 8; k++) { std::vector<uint16_t> f(size_t(w) * h);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = scene(x + sh[k][0], y + sh[k][1]); if (!k) truth[size_t(y) * w + x] = s;
            // un objeto que se mueve: no debe dejar fantasma
            int ox = 300 + k * 40; if (x > ox && x < ox + 60 && y > 300 && y < 360) s = 0.9f;
            if (!k && x > 300 && x < 360 && y > 300 && y < 360) truth[size_t(y) * w + x] = 0.9f;
            s += std::sqrt(p.noiseS * s + p.noiseO) * N(rng); f[size_t(y) * w + x] = uint16_t(std::clamp(s * 959 + 64, 0.f, 1023.f) + 0.5f); }
        fr.push_back(f); }
    auto err = [&](const std::vector<float>& m, int x0, int x1, int y0, int y1) { double e = 0; int n = 0; for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) { double d = (m[size_t(y) * w + x] - 64) / 959 - truth[size_t(y) * w + x]; e += d * d; n++; } return std::sqrt(e / n); };
    MergeStats st; auto one = merge({fr[0]}, w, h, p, &st); double a = err(one, 128, 896, 420, 700);
    double t = now(); auto all = merge(fr, w, h, p, &st); t = now() - t;
    // La referencia puede ser otra: si no es la 0, se compara contra su escena.
    if (st.reference) for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { truth[size_t(y) * w + x] = scene(x + sh[st.reference][0], y + sh[st.reference][1]); int ox = 300 + st.reference * 40; if (x > ox && x < ox + 60 && y > 300 && y < 360) truth[size_t(y) * w + x] = 0.9f; }
    double b = err(all, 128, 896, 420, 700), g = err(all, 290, 700, 295, 365);
    CHECK(b < a * 0.5, "fusion: ruido %.5f -> %.5f (%.1fx), referencia %d, usado %d%%, %.0f ms", a, b, a / b, st.reference, st.usedPct, t * 1e3);
    CHECK(g < a * 1.6, "fusion: objeto en movimiento sin fantasma (error %.5f)", g);
}
static void synthNoNoise() {
    int w = 256, h = 192; RawParams p = params(0, 0); std::vector<std::vector<uint16_t>> fr(3, std::vector<uint16_t>(size_t(w) * h, 60)); MergeStats st; auto m = merge(fr, w, h, p, &st); bool ok = true; for (float v : m) ok &= std::isfinite(v); std::vector<uint32_t> o(size_t(w) * h); develop(m, w, h, p, {}, 3, o.data(), w);
    CHECK(ok, "ruido cero y cuadros mas oscuros que el negro: sin valores invalidos");
}
static void synthDevelop() {
    int w = 512, h = 384; RawParams p = params(1e-5f, 1e-7f); std::vector<float> raw(size_t(w) * h);
    for (int cfa = 0; cfa < 4; cfa++) {
        p.cfa = cfa; p.sharpen = 0; static const int ord[4][4] = {{0,1,2,3},{1,0,3,2},{2,3,0,1},{3,2,1,0}}; int ch[4]; for (int c = 0; c < 4; c++) ch[ord[cfa][c]] = c;
        float col[4] = {0.5f, 0.25f, 0.25f, 0.1f};
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) raw[size_t(y) * w + x] = 64 + 959 * col[ch[(y & 1) * 2 + (x & 1)]];
        std::vector<uint32_t> o(size_t(w) * h); develop(raw, w, h, p, {}, 8, o.data(), w);
        uint32_t c = o[size_t(h / 2) * w + w / 2], e = o[0]; int r = c & 255, g = c >> 8 & 255, b = c >> 16 & 255;
        CHECK(r > g + 30 && g > b + 25, "revelado cfa %d: naranja %d,%d,%d", cfa, r, g, b);
        CHECK(std::abs(int(e & 255) - r) < 6 && std::abs(int(e >> 16 & 255) - b) < 6, "revelado cfa %d: esquina igual al centro", cfa);
    }
    p.cfa = 0; p.wb[0] = 2; p.wb[3] = 1.7f; for (auto& v : raw) v = 1023;
    std::vector<uint32_t> o(size_t(w) * h); develop(raw, w, h, p, {}, 1, o.data(), w); uint32_t c = o[size_t(h / 2) * w + w / 2];
    CHECK((c & 255) == (c >> 8 & 255) && (c & 255) == (c >> 16 & 255) && (c & 255) > 240, "quemado queda blanco neutro (%d,%d,%d)", c & 255, c >> 8 & 255, c >> 16 & 255);
}
static uint32_t tex(float x, float y) { auto n = [](int a, int b) { uint32_t k = uint32_t(a) * 374761393u + uint32_t(b) * 668265263u; k = (k ^ (k >> 13)) * 1274126177u; return (k >> 16 & 255) / 255.f; };
    int a = int(std::floor(x / 24)), b = int(std::floor(y / 24)); float v = 60 + 150 * n(a, b); return 0xff000000u | uint32_t(v * 0.8f) << 16 | uint32_t(v) << 8 | uint32_t(255 - v); }
static void synthPano() {
    int w = 720, h = 960; float f = 800; Panorama pano(w, h, f); std::vector<uint32_t> im(size_t(w) * h); int last = 0; double t = now(); int n = 0;
    for (float yaw = 0; yaw <= 1.6f; yaw += 0.05f, n++) { for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float a = std::atan((x - (w - 1) / 2.f) / f), c = std::cos(a); im[size_t(y) * w + x] = tex((a + yaw) * f + 5000, (y - (h - 1) / 2.f) * c + 4000 + 6 * std::sin(yaw * 3)); }
        last = pano.add(im.data(), w); if (last < 0) break; }
    double per = (now() - t) / n * 1e3; std::vector<uint32_t> o; int ow = 0, oh = 0; bool ok = last > 0 && pano.finish(&o, &ow, &oh);
    float want = 2 * f * std::atan(w / 2.f / f) + 1.55f * f; CHECK(ok && std::fabs(ow - want) < want * 0.08f, "panoramica: ancho %d (esperado cerca de %.0f), alto %d, %.0f ms por cuadro", ow, want, oh, per);
    if (ok) { double e = 0; int k = 0; float best = 1e9f; // alinea y mide contra la textura real
        for (int dy = -20; dy <= 20; dy++) for (int dx = -3; dx <= 3; dx++) { double s = 0; int m = 0; for (int y = oh / 4; y < oh * 3 / 4; y += 11) for (int x = 60; x < ow - 60; x += 11) { uint32_t c = o[size_t(y) * ow + x], r = tex(x - std::atan(w / 2.f / f) * f + 5000 + dx, y - oh / 2.f + 4000 + dy); s += std::abs(int(c >> 8 & 255) - int(r >> 8 & 255)); m++; } if (s / m < best) best = float(s / m); }
        e = best; (void)k; CHECK(e < 14, "panoramica: diferencia media con la escena real %.1f de 255", e); ppm("pano.ppm", o.data(), ow, oh); }
    Panorama flat(w, h, f); std::fill(im.begin(), im.end(), 0xff808080u); flat.add(im.data(), w); CHECK(flat.add(im.data(), w) == -1, "panoramica: rechaza pared lisa");
}
static void synthPage() {
    int w = 1200, h = 1600; std::vector<uint32_t> im(size_t(w) * h, 0xff303840u); float q[8] = {220, 260, 980, 330, 1060, 1390, 150, 1300};
    auto in = [&](float x, float y) { for (int i = 0; i < 4; i++) { int j = (i + 1) % 4; if ((q[2*j]-q[2*i])*(y-q[2*i+1]) - (q[2*j+1]-q[2*i+1])*(x-q[2*i]) < 0) return false; } return true; };
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) if (in(x, y)) { float s = 0.95f - 0.35f * x / w; uint32_t v = uint32_t(235 * s); if (y % 40 < 6 && x % 90 < 60 && x > 330 && x < 900 && y > 450 && y < 1200) v = 40; im[size_t(y) * w + x] = 0xff000000u | v << 16 | v << 8 | v; }
    float c[8]; bool ok = findPage(im.data(), w, h, w, c); float e = 0; if (ok) for (int i = 0; i < 8; i++) e = std::max(e, std::fabs(c[i] - q[i])); CHECK(ok && e < 14, "documento: esquinas con error maximo %.1f px", e);
    if (ok) { std::vector<uint32_t> o(size_t(800) * 1100); warpPage(im.data(), w, h, w, c, o.data(), 800, 1100); cleanPage(o.data(), 800, 1100, 800); int white = 0, dark = 0; for (auto v : o) { if ((v & 255) > 235) white++; if ((v & 255) < 90) dark++; } CHECK(white > 800 * 1100 * 0.75 && dark > 8000, "documento: papel blanco %d%%, tinta %d px", white * 100 / (800 * 1100), dark); ppm("doc.ppm", o.data(), 800, 1100); }
    std::fill(im.begin(), im.end(), 0xff707070u); CHECK(!findPage(im.data(), w, h, w, c), "documento: no inventa una hoja donde no hay");
}
// --- DNG sin comprimir de DngCreator
struct Dng { std::vector<uint8_t> f; bool be; int w = 0, h = 0; std::vector<uint32_t> o, n; std::vector<uint16_t> px;
    uint16_t u16(size_t p) { return be ? f[p] << 8 | f[p + 1] : f[p] | f[p + 1] << 8; } uint32_t u32(size_t p) { return be ? uint32_t(u16(p)) << 16 | u16(p + 2) : u16(p) | uint32_t(u16(p + 2)) << 16; }
    bool load(const std::string& path) { std::ifstream i(path, std::ios::binary); f.assign(std::istreambuf_iterator<char>(i), {}); if (f.size() < 16) return false; be = f[0] == 'M'; size_t d = u32(4); int e = u16(d);
        for (int k = 0; k < e; k++) { size_t p = d + 2 + 12 * k; int tag = u16(p), ty = u16(p + 2); uint32_t c = u32(p + 4); uint32_t v = (ty == 3 ? 2 : 4) * c <= 4 ? p + 8 : u32(p + 8); auto val = [&](uint32_t j) { return ty == 3 ? u16(v + 2 * j) : u32(v + 4 * j); };
            if (tag == 256) w = val(0); if (tag == 257) h = val(0); if (tag == 273) for (uint32_t j = 0; j < c; j++) o.push_back(val(j)); if (tag == 279) for (uint32_t j = 0; j < c; j++) n.push_back(val(j)); }
        px.reserve(size_t(w) * h); for (size_t s = 0; s < o.size(); s++) for (uint32_t b = 0; b + 1 < n[s]; b += 2) px.push_back(u16(o[s] + b)); return px.size() >= size_t(w) * h; } };
int main(int c, char** v) {
    if (c < 3) { synthMerge(); synthNoNoise(); synthDevelop(); synthPano(); synthPage(); printf("fallas: %d\n", bad); return bad; }
    // prueba SALIDA CFA S O wbR wbB evGain archivos... ; matriz por la variable CCM
    RawParams p = params(atof(v[3]), atof(v[4])); p.cfa = atoi(v[2]); p.wb[0] = atof(v[5]); p.wb[3] = atof(v[6]); p.evGain = atof(v[7]);
    if (getenv("CCM")) sscanf(getenv("CCM"), "%f,%f,%f,%f,%f,%f,%f,%f,%f", p.ccm, p.ccm+1, p.ccm+2, p.ccm+3, p.ccm+4, p.ccm+5, p.ccm+6, p.ccm+7, p.ccm+8);
    std::vector<std::vector<uint16_t>> fr; int w = 0, h = 0; for (int i = 8; i < c; i++) { Dng d; if (!d.load(v[i])) { printf("no lee %s\n", v[i]); return 1; } w = d.w; h = d.h; fr.push_back(d.px); }
    std::vector<uint32_t> o(size_t(w) * h); MergeStats st; double t = now(); auto one = merge({fr[0]}, w, h, p, &st); develop(one, w, h, p, {}, 1, o.data(), w); double t1 = now(); ppm(std::string(v[1]) + "-1.ppm", o.data(), w, h);
    double t2 = now(); auto m = merge(fr, w, h, p, &st); double t3 = now(); develop(m, w, h, p, {}, 1 + (fr.size() - 1) * st.usedPct / 100.f, o.data(), w); double t4 = now(); ppm(std::string(v[1]) + "-n.ppm", o.data(), w, h);
    printf("%s %dx%d: 1 cuadro %.0f ms; %zu cuadros fusion %.0f + revelado %.0f ms; ref %d usado %d%%\n", v[1], w, h, (t1 - t) * 1e3, fr.size(), (t3 - t2) * 1e3, (t4 - t3) * 1e3, st.reference, st.usedPct);
}
