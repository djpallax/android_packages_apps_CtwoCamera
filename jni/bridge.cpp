/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cstring>
#include <memory>
#include <mutex>

#include "engine.h"
#include "npu.h"

using namespace engine;

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "CtwoCameraNative", __VA_ARGS__)
#define JNI(type, name) \
    extern "C" JNIEXPORT type JNICALL Java_org_lineageos_ctwo_camera_Native_##name

namespace {

struct Burst {
    int w, h;
    std::vector<std::vector<uint16_t>> frames;
    std::vector<float> merged;
    MergeStats stats;
};

/** The network that cleans the merged frames. Without one, the engine does it alone. */
struct Net {
    std::vector<uint8_t> data;
    std::string cache;
    std::mutex use;
} gNet;
constexpr int kNetSide = 512;
constexpr float kNetStrength = 0.9f;  // a little grain looks better than none
constexpr float kNetLeft = 0.083f;    // share of the noise, as variance, that is left

class Pixels {
  public:
    Pixels(JNIEnv* env, jobject bitmap) : env_(env), bitmap_(bitmap) {
        if (AndroidBitmap_getInfo(env, bitmap, &info_) < 0 ||
            info_.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            AndroidBitmap_lockPixels(env, bitmap, &p_) < 0) {
            p_ = nullptr;
        }
    }
    ~Pixels() {
        if (p_) AndroidBitmap_unlockPixels(env_, bitmap_);
    }
    explicit operator bool() const { return p_ != nullptr; }
    uint32_t* px() const { return static_cast<uint32_t*>(p_); }
    int w() const { return int(info_.width); }
    int h() const { return int(info_.height); }
    int stride() const { return int(info_.stride / 4); }

  private:
    JNIEnv* env_;
    jobject bitmap_;
    AndroidBitmapInfo info_{};
    void* p_ = nullptr;
};

std::vector<float> floats(JNIEnv* env, jfloatArray a) {
    std::vector<float> v(a ? env->GetArrayLength(a) : 0);
    if (!v.empty()) env->GetFloatArrayRegion(a, 0, jsize(v.size()), v.data());
    return v;
}

}  // namespace

// ----------------------------------------------------------------------- burst

JNI(void, unwarp)(JNIEnv* env, jclass, jobject bitmap, jfloatArray terms) {
    Pixels p(env, bitmap);
    if (p) unwarp(p.px(), p.w(), p.h(), p.stride(), floats(env, terms));
}

JNI(jfloatArray, compare)(JNIEnv* env, jclass, jobject now, jobject before) {
    Pixels a(env, now), b(env, before);
    if (!a || !b || a.w() != b.w() || a.h() != b.h()) return nullptr;
    Gain g = compare(a.px(), a.stride(), b.px(), b.stride(), a.w(), a.h());
    jfloat v[3] = {g.detail, g.grain, g.recovered};
    jfloatArray out = env->NewFloatArray(3);
    if (out) env->SetFloatArrayRegion(out, 0, 3, v);
    return out;
}

JNI(void, matchColor)(JNIEnv* env, jclass, jobject bitmap, jobject reference) {
    Pixels p(env, bitmap), r(env, reference);
    if (p && r) matchColor(p.px(), p.w(), p.h(), p.stride(), r.px(), r.w(), r.h(), r.stride());
}

JNI(void, threads)(JNIEnv*, jclass, jint most) { setThreads(most); }

JNI(jlong, burstCreate)(JNIEnv*, jclass, jint w, jint h) {
    return reinterpret_cast<jlong>(new Burst{w, h, {}, {}, {}});
}

JNI(jboolean, burstAdd)(JNIEnv* env, jclass, jlong handle, jobject buffer, jint rowStride) {
    auto* b = reinterpret_cast<Burst*>(handle);
    auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    jlong cap = env->GetDirectBufferCapacity(buffer);
    if (!src || rowStride < b->w * 2 || cap < jlong(rowStride) * (b->h - 1) + b->w * 2) return false;
    std::vector<uint16_t> f(size_t(b->w) * b->h);
    parallel(b->h, [&](int y0, int y1) {
        for (int y = y0; y < y1; y++) memcpy(&f[size_t(y) * b->w], src + size_t(y) * rowStride, size_t(b->w) * 2);
    });
    b->frames.push_back(std::move(f));
    return true;
}

JNI(void, network)(JNIEnv* env, jclass, jbyteArray jdata, jstring jcache) {
    std::lock_guard lock(gNet.use);
    gNet.data.resize(env->GetArrayLength(jdata));
    env->GetByteArrayRegion(jdata, 0, jsize(gNet.data.size()), reinterpret_cast<jbyte*>(gNet.data.data()));
    const char* c = env->GetStringUTFChars(jcache, nullptr);
    gNet.cache = c;
    env->ReleaseStringUTFChars(jcache, c);
}

/** params as in Native.kt. Returns {reference, used %, merge ms, develop ms}. */
JNI(jintArray, burstDevelop)(JNIEnv* env, jclass, jlong handle, jfloatArray jparams, jfloatArray jshading,
                             jint sw, jint sh, jobject bitmap) {
    auto* b = reinterpret_cast<Burst*>(handle);
    auto v = floats(env, jparams);
    Pixels out(env, bitmap);
    if (!out || b->frames.empty() || v.size() < 24 || out.w() != b->w || out.h() != b->h) return nullptr;
    RawParams p{};
    std::copy_n(&v[0], 4, p.black);
    p.white = v[4];
    p.noiseS = v[5];
    p.noiseO = v[6];
    p.cfa = int(v[7]);
    std::copy_n(&v[8], 4, p.wb);
    std::copy_n(&v[12], 9, p.ccm);
    p.evGain = v[21];
    p.sharpen = v[22];
    p.localTone = v[23];
    Shading s;
    s.gain = floats(env, jshading);
    if (sw > 1 && sh > 1 && s.gain.size() == size_t(sw) * sh * 4) {
        s.w = sw;
        s.h = sh;
    }
    using clock = std::chrono::steady_clock;
    auto ms = [](clock::duration d) { return int(std::chrono::duration_cast<std::chrono::milliseconds>(d).count()); };
    auto t0 = clock::now();
    int n = int(b->frames.size());
    b->merged = merge(b->frames, b->w, b->h, p, &b->stats);
    b->frames.clear();
    b->frames.shrink_to_fit();
    if (n > 1) {
        p.noiseS = b->stats.noiseS;
        p.noiseO = b->stats.noiseO;
    }
    auto t1 = clock::now();
    float averaged = 1 + (n - 1) * b->stats.usedPct / 100.f;
    // The merged plane stays as it is: it is what goes to the DNG.
    std::vector<float> tidy;
    if (!gNet.data.empty() && n > 1) {
        std::lock_guard lock(gNet.use);
        // Only while it works: open it costs little, and the NPU has its own memory.
        if (auto npu = Npu::open(gNet.data.data(), gNet.data.size(), kNetSide, gNet.cache)) {
            tidy = b->merged;
            // The network would take a defect for a detail, and spread it.
            defects(tidy, b->w, b->h, p, averaged);
            if (clean(*npu, tidy, b->w, b->h, p, b->stats.frames, kNetStrength)) averaged /= kNetLeft;
            else tidy.clear();
        }
    }
    auto t2 = clock::now();
    develop(tidy.empty() ? b->merged : tidy, b->w, b->h, p, s, averaged, out.px(), out.stride());
    auto t3 = clock::now();
    jint r[4] = {b->stats.reference, b->stats.usedPct, ms(t1 - t0), ms(t3 - t1)};
    LOG("%d frames %dx%d, reference %d, used %d%%, merge %d ms, NPU %d ms%s, develop %d ms", n, b->w, b->h, r[0], r[1], r[2],
        ms(t2 - t1), tidy.empty() ? " (not used)" : "", ms(t3 - t2));
    jintArray a = env->NewIntArray(4);
    env->SetIntArrayRegion(a, 0, 4, r);
    return a;
}

/** Copies the merged Bayer plane to a direct buffer of w * h * 2 bytes. */
JNI(jboolean, burstRaw)(JNIEnv* env, jclass, jlong handle, jobject buffer) {
    auto* b = reinterpret_cast<Burst*>(handle);
    auto* dst = static_cast<uint16_t*>(env->GetDirectBufferAddress(buffer));
    if (!dst || b->merged.empty() || env->GetDirectBufferCapacity(buffer) < jlong(b->merged.size() * 2)) return false;
    for (size_t i = 0; i < b->merged.size(); i++) dst[i] = uint16_t(std::clamp(b->merged[i] + 0.5f, 0.f, 65535.f));
    return true;
}

JNI(void, burstDestroy)(JNIEnv*, jclass, jlong handle) { delete reinterpret_cast<Burst*>(handle); }

// -------------------------------------------------------------------- panorama

JNI(jlong, panoCreate)(JNIEnv*, jclass, jint w, jint h, jfloat focalPx) {
    return reinterpret_cast<jlong>(new Panorama(w, h, focalPx));
}

JNI(jint, panoAdd)(JNIEnv* env, jclass, jlong handle, jobject buffer, jint stride) {
    auto* px = static_cast<const uint32_t*>(env->GetDirectBufferAddress(buffer));
    return px ? reinterpret_cast<Panorama*>(handle)->add(px, stride) : -1;
}

JNI(jintArray, panoFinish)(JNIEnv* env, jclass, jlong handle) {
    std::vector<uint32_t> px;
    int w = 0, h = 0;
    if (!reinterpret_cast<Panorama*>(handle)->finish(&px, &w, &h)) return nullptr;
    // createBitmap(int[]) wants ARGB: swap red and blue. Two leading ints hold the size.
    std::vector<jint> out(px.size() + 2);
    out[0] = w;
    out[1] = h;
    for (size_t i = 0; i < px.size(); i++) {
        uint32_t c = px[i];
        out[i + 2] = jint((c & 0xff00ff00u) | (c & 0xff) << 16 | (c >> 16 & 0xff));
    }
    jintArray a = env->NewIntArray(jsize(out.size()));
    if (a) env->SetIntArrayRegion(a, 0, jsize(out.size()), out.data());
    return a;
}

JNI(void, panoDestroy)(JNIEnv*, jclass, jlong handle) { delete reinterpret_cast<Panorama*>(handle); }

// ----------------------------------------------------------------------- stack

JNI(jlong, stackCreate)(JNIEnv*, jclass, jint w, jint h) { return reinterpret_cast<jlong>(new Stack(w, h)); }

JNI(void, stackAdd)(JNIEnv* env, jclass, jlong handle, jobject buffer, jint stride, jboolean lighten) {
    auto* px = static_cast<const uint32_t*>(env->GetDirectBufferAddress(buffer));
    if (px) reinterpret_cast<Stack*>(handle)->add(px, stride, lighten);
}

JNI(jboolean, stackFinish)(JNIEnv* env, jclass, jlong handle, jobject bitmap, jboolean lighten) {
    Pixels p(env, bitmap);
    if (!p) return false;
    reinterpret_cast<Stack*>(handle)->finish(p.px(), p.stride(), lighten);
    return true;
}

JNI(void, stackDestroy)(JNIEnv*, jclass, jlong handle) { delete reinterpret_cast<Stack*>(handle); }

// ---------------------------------------------------------------- page and look

JNI(jfloatArray, findPage)(JNIEnv* env, jclass, jobject buffer, jint w, jint h) {
    auto* px = static_cast<const uint32_t*>(env->GetDirectBufferAddress(buffer));
    float c[8];
    if (!px || !findPage(px, w, h, w, c)) return nullptr;
    jfloatArray a = env->NewFloatArray(8);
    env->SetFloatArrayRegion(a, 0, 8, c);
    return a;
}

JNI(jfloatArray, findPageBitmap)(JNIEnv* env, jclass, jobject bitmap) {
    Pixels p(env, bitmap);
    float c[8];
    if (!p || !findPage(p.px(), p.w(), p.h(), p.stride(), c)) return nullptr;
    jfloatArray a = env->NewFloatArray(8);
    env->SetFloatArrayRegion(a, 0, 8, c);
    return a;
}

JNI(jboolean, scanPage)(JNIEnv* env, jclass, jobject in, jfloatArray jc, jobject out, jboolean clean) {
    auto c = floats(env, jc);
    Pixels a(env, in), b(env, out);
    if (!a || !b || c.size() != 8 || b.stride() != b.w()) return false;
    warpPage(a.px(), a.w(), a.h(), a.stride(), c.data(), b.px(), b.w(), b.h());
    if (clean) cleanPage(b.px(), b.w(), b.h(), b.stride());
    return true;
}

JNI(jboolean, look)(JNIEnv* env, jclass, jobject bitmap, jfloatArray jl) {
    auto l = floats(env, jl);
    Pixels p(env, bitmap);
    if (!p || l.size() != 6) return false;
    applyLook(p.px(), p.w(), p.h(), p.stride(), Look{l[0], l[1], l[2], l[3], l[4], l[5]});
    return true;
}
