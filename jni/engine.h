/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
#pragma once

#include <cstdint>
#include <functional>
#include <vector>

namespace engine {

/** The most cores to use, or 0 for all. */
void setThreads(int most);

/** Runs fn(begin, end) over [0, n) on the available cores. */
void parallel(int n, const std::function<void(int, int)>& fn);

struct RawParams {
    float black[4];    // per 2x2 position
    float white;
    float noiseS, noiseO;  // variance = S * signal + O, signal in 0..1
    int cfa;           // SENSOR_INFO_COLOR_FILTER_ARRANGEMENT (0..3)
    float wb[4];       // R, Gr, Gb, B
    float ccm[9];      // row major, camera to linear sRGB
    float evGain;      // brightness removed at capture time to protect highlights
    float sharpen;     // 0..1
    float localTone;   // 0..1
};

/** Lens shading gains: w * h cells of R, Gr, Gb, B. Empty when w is 0. */
struct Shading {
    int w = 0, h = 0;
    std::vector<float> gain;
};

struct MergeStats {
    float noiseS = 0, noiseO = 0;  // as measured, at least what the sensor declares
    int reference = 0;
    int usedPct = 0;
    std::vector<float> frames;  // averaged in each 2x2 quad: the noise left is that much less
};

/**
 * Merges w x h Bayer frames. The sharpest one is the reference; the others are
 * aligned per tile and averaged only where they agree with it.
 */
std::vector<float> merge(const std::vector<std::vector<uint16_t>>& frames, int w, int h,
                         const RawParams& p, MergeStats* stats);

/** Brings the pixels far from all their neighbours of the same colour back to them. neff: averaged frames. */
void defects(std::vector<float>& raw, int w, int h, const RawParams& p, float neff);

/** Develops a Bayer plane to RGBA (R in the low byte). neff: averaged frames. */
void develop(const std::vector<float>& raw, int w, int h, const RawParams& p, const Shading& s,
             float neff, uint32_t* out, int strideOut);

/**
 * Straightens what the lens bends. c: how far to look, as a share of the distance to the centre, in
 * powers 4, 6, 8... of that distance (1 is the corner).
 */
void unwarp(uint32_t* px, int w, int h, int stride, const std::vector<float>& c);

/** What a picture gained over another of the same scene and size. */
struct Gain {
    float detail;     // of the areas with some texture, 1 is the same
    float grain;      // of the flattest areas, 1 is the same
    float recovered;  // share of the picture that was blown and no longer is
};
Gain compare(const uint32_t* now, int stride, const uint32_t* before, int strideBefore, int w, int h);

/**
 * Gives the picture the colours of ref, a small version of the same scene. The colour and, partly, the brightness
 * change by one smooth rule for the whole picture: things that moved in between do not matter.
 */
void matchColor(uint32_t* px, int w, int h, int stride, const uint32_t* ref, int rw, int rh, int rstride);

/** Sweep panorama, fed with upright RGBA frames. */
class Panorama {
  public:
    Panorama(int w, int h, float focalPx);
    /** Returns the swept width in pixels, or -1 when the frame could not be matched. */
    int add(const uint32_t* px, int stride);
    bool finish(std::vector<uint32_t>* out, int* w, int* h) const;
    int width() const;

  private:
    struct View {
        int x, y;
        std::vector<uint32_t> px;
    };
    void project(const uint32_t* px, int stride, std::vector<uint32_t>* out) const;
    int w_, h_, cw_;
    float f_;
    int dir_ = 0;
    std::vector<View> views_;
    std::vector<float> last_;
    int lw_ = 0, lh_ = 0;
};

/** Finds a bright page. corners: x, y of TL, TR, BR, BL. False when unsure. */
bool findPage(const uint32_t* px, int w, int h, int stride, float corners[8]);
/** Warps the quadrilateral to a w x h rectangle. */
void warpPage(const uint32_t* px, int w, int h, int stride, const float corners[8], uint32_t* out,
              int ow, int oh);
/** Evens out shadows and whitens the paper. */
void cleanPage(uint32_t* px, int w, int h, int stride);

/** Final look, the same formula as the preview shader. */
struct Look {
    float saturation = 1, contrast = 1, warmth = 0, fade = 0, vignette = 0, mono = 0;
};
void applyLook(uint32_t* px, int w, int h, int stride, const Look& l);

/** Averages same sized RGBA frames (multiple exposure, light trails when lighten is set). */
class Stack {
  public:
    Stack(int w, int h) : w_(w), h_(h), sum_(size_t(w) * h * 3) {}
    void add(const uint32_t* px, int stride, bool lighten);
    void finish(uint32_t* out, int stride, bool lighten) const;

  private:
    int w_, h_, n_ = 0;
    std::vector<uint16_t> sum_;
};

}  // namespace engine
