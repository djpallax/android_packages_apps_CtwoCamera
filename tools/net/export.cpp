/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
// Merges a burst for the network: export FOLDER PARAMS OUT HALF
// HALF: 0 all the frames, 1 the even ones, 2 the first and the odd ones, 3 only the first.
// PARAMS has w h frames sw sh, and then the 24 params of Native.burstDevelop.
// prepare.sh builds and runs it.
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <string>

#include "../../jni/engine.h"

using namespace engine;

int main(int argc, char** argv) {
    if (argc < 5) return 2;
    std::string dir = argv[1];
    int half = atoi(argv[4]), w, h, n, sw, sh;
    std::ifstream t(argv[2]);
    t >> w >> h >> n >> sw >> sh;
    float p[24];
    for (auto& x : p) t >> x;
    if (!t) return 1;
    RawParams r{};
    std::copy_n(p, 4, r.black);
    r.white = p[4];
    r.noiseS = p[5];
    r.noiseO = p[6];
    r.cfa = int(p[7]);
    std::ifstream f(dir + "/burst.raw", std::ios::binary);
    std::vector<std::vector<uint16_t>> frames;
    for (int i = 0; i < n; i++) {
        std::vector<uint16_t> x(size_t(w) * h);
        if (!f.read(reinterpret_cast<char*>(x.data()), std::streamsize(x.size() * 2))) return 1;
        if (i && (half == 3 || (half && i % 2 != half - 1))) continue;
        frames.push_back(std::move(x));
    }
    MergeStats s;
    auto a = merge(frames, w, h, r, &s);
    // Planes of R, G, G and B from 0 to 1, and the frames averaged in each place.
    static const int order[4][4] = {{0, 1, 2, 3}, {1, 0, 3, 2}, {2, 3, 0, 1}, {3, 2, 1, 0}};
    const int gw = w / 2, gh = h / 2;
    const size_t area = size_t(gw) * gh;
    std::vector<float> o(area * 5);
    for (int y = 0; y < gh; y++)
        for (int x = 0; x < gw; x++) {
            size_t i = size_t(y) * gw + x;
            for (int q = 0; q < 4; q++) {
                int k = order[r.cfa & 3][q];
                o[i + q * area] = (a[size_t(2 * y + k / 2) * w + 2 * x + k % 2] - r.black[k]) / (r.white - r.black[k]);
            }
            o[i + 4 * area] = s.frames[i];
        }
    std::ofstream out(argv[3], std::ios::binary);
    float head[4] = {float(gw), float(gh), s.noiseS, s.noiseO};
    out.write(reinterpret_cast<char*>(head), 16);
    out.write(reinterpret_cast<char*>(o.data()), std::streamsize(o.size() * 4));
    return out ? 0 : 1;
}
