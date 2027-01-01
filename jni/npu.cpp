/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
#include "npu.h"

#include <dlfcn.h>
#include <unistd.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fstream>
#include <mutex>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "CtwoCamera", __VA_ARGS__)
#else
#define LOG(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

#include "engine.h"
#include "qnn_abi.h"

namespace engine {

using namespace qnn;

namespace {

constexpr char kMagic[4] = {'C', 'N', 'E', 'T'};
enum : int32_t { kConv = 0, kDepthToSpace = 1, kAdd = 2 };

struct Reader {
    const uint8_t* p;
    const uint8_t* end;
    bool ok = true;
    template <typename T>
    T get() {
        T v{};
        if (size_t(end - p) < sizeof(T)) { ok = false; return v; }
        memcpy(&v, p, sizeof(T));
        p += sizeof(T);
        return v;
    }
    const uint8_t* skip(size_t n) {
        if (size_t(end - p) < n) { ok = false; return nullptr; }
        const uint8_t* q = p;
        p += n;
        return q;
    }
};

uint64_t hash(const uint8_t* d, size_t n) {
    uint64_t h = 1469598103934665603ull;
    for (size_t i = 0; i < n; i++) h = (h ^ d[i]) * 1099511628211ull;
    return h;
}

}  // namespace

struct Npu::State {
    void* lib = nullptr;
    const Interface* api = nullptr;
    Handle backend = nullptr, device = nullptr, context = nullptr, graph = nullptr;
    Tensor in, out;
    // What the tensors point to has to stay where it is.
    std::deque<std::string> names;
    std::deque<std::vector<uint32_t>> dims;
    std::deque<std::vector<ScaleZero>> scales;

    template <typename... A>
    Error call(Slot s, A... a) const { return reinterpret_cast<Error (*)(A...)>(api->call[s])(a...); }

    Tensor tensor(const std::string& name, uint32_t kind, uint32_t type, std::vector<uint32_t> d) {
        Tensor t;
        t.name = names.emplace_back(name).c_str();
        t.kind = kind;
        t.type = type;
        t.rank = uint32_t(d.size());
        t.dims = dims.emplace_back(std::move(d)).data();
        return t;
    }

    Tensor activation(const std::string& name, uint32_t kind, uint32_t side, uint32_t ch, float scale, int zero) {
        Tensor t = tensor(name, kind, kUnsigned16, {1, side, side, ch});
        t.quant.defined = 1;
        t.quant.encoding = 0;
        t.quant.one = {scale, -zero};
        return t;
    }

    Tensor fixed(const std::string& name, uint32_t type, std::vector<uint32_t> d, const void* data, size_t size) {
        Tensor t = tensor(name, kStatic, type, std::move(d));
        t.data = const_cast<void*>(data);
        t.size = uint32_t(size);
        return t;
    }

    void perChannel(Tensor& t, int axis, std::vector<ScaleZero> v) {
        auto& kept = scales.emplace_back(std::move(v));
        t.quant.defined = 1;
        t.quant.encoding = 1;
        t.quant.axis = {axis, uint32_t(kept.size()), kept.data()};
    }

    bool add(Tensor& t) { return call(kGraphTensor, graph, &t) == 0; }
};

Npu::Npu() : s(new State) {}

Npu::~Npu() {
    if (s->context) s->call(kContextFree, s->context, Handle(nullptr));
    if (s->device) s->call(kDeviceFree, s->device);
    if (s->backend) s->call(kBackendFree, s->backend);
    // The library stays: it keeps threads and a session with the DSP.
}

std::unique_ptr<Npu> Npu::open(const uint8_t* data, size_t size, int side, const std::string& cache) {
    Reader r{data, data + size};
    const uint8_t* magic = r.skip(4);
    if (!magic || memcmp(magic, kMagic, 4)) return nullptr;
    std::unique_ptr<Npu> n(new Npu);
    State& s = *n->s;
    n->side = side;
    n->inputs = r.get<int32_t>();
    n->inScale = r.get<float>();
    int ops = r.get<int32_t>();

    s.lib = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_LOCAL);
    if (!s.lib) {
        LOG("no NPU: %s", dlerror());
        return nullptr;
    }
    auto providers = reinterpret_cast<Error (*)(const Interface***, uint32_t*)>(dlsym(s.lib, "QnnInterface_getProviders"));
    const Interface** list = nullptr;
    uint32_t count = 0;
    if (!providers || providers(&list, &count) || !count || list[0]->core[0] != 2) return nullptr;
    s.api = list[0];
    const char* build = "";
    s.call(kBackendBuildId, &build);

#define CHECK(x, what) if (Error e = (x)) { LOG("NPU: %s failed, 0x%llx", what, (unsigned long long)e); return nullptr; }
    CHECK(s.call(kBackendCreate, Handle(nullptr), Handle(nullptr), &s.backend), "backend");
    CHECK(s.call(kDeviceCreate, Handle(nullptr), Handle(nullptr), &s.device), "device");

    // Compiling takes a moment: what comes out is good for this network, size and runtime.
    uint64_t key = hash(data, size) ^ hash(reinterpret_cast<const uint8_t*>(build), strlen(build)) * 31 ^ uint64_t(side);
    bool loaded = false;
    std::vector<char> kept;
    if (!cache.empty()) {
        std::ifstream f(cache, std::ios::binary);
        uint64_t k = 0;
        if (f.read(reinterpret_cast<char*>(&k), 8) && k == key) kept.assign(std::istreambuf_iterator<char>(f), {});
        if (kept.size() > 8) {
            loaded = !s.call(kContextLoad, s.backend, s.device, Handle(nullptr), (const void*)kept.data(),
                             uint64_t(kept.size() - 8), &s.context, Handle(nullptr));
            loaded = loaded && !s.call(kGraphRetrieve, s.context, "net", &s.graph);
            if (!loaded && s.context) {
                s.call(kContextFree, s.context, Handle(nullptr));
                s.context = nullptr;
            }
        }
    }
    if (!loaded) {
        CHECK(s.call(kContextCreate, s.backend, s.device, Handle(nullptr), &s.context), "context");
        Optimize hard;
        GraphOption option;
        option.custom = &hard;
        const GraphOption* options[] = {&option, nullptr};
        CHECK(s.call(kGraphCreate, s.context, "net", options, &s.graph), "graph");
    }

    struct Node { Tensor t; uint32_t side, ch; float scale; int zero; };
    std::vector<Node> nodes;
    nodes.push_back({s.activation("in", kWrite, side, n->inputs, n->inScale, 0), uint32_t(side), uint32_t(n->inputs), n->inScale, 0});
    if (!loaded && !s.add(nodes[0].t)) return nullptr;
    static uint32_t pads[4] = {1, 1, 1, 1}, strides[2][2] = {{1, 1}, {2, 2}};
    for (int i = 0; i < ops && r.ok; i++) {
        int kind = r.get<int32_t>(), a = r.get<int32_t>(), b = r.get<int32_t>(), ch = r.get<int32_t>();
        int stride = r.get<int32_t>(), relu = r.get<int32_t>();
        float scale = r.get<float>();
        int zero = r.get<int32_t>();
        if (!r.ok || a < 0 || b < 0 || a > i || b > i || ch < 1 || ch > 1024 || stride < 1 || stride > 2) return nullptr;
        const Node from = nodes[a];
        std::string id = std::to_string(i);
        bool last = i == ops - 1;
        uint32_t at = kind == kDepthToSpace ? from.side * 2 : from.side / stride;
        const uint8_t *bias = nullptr, *weight = nullptr;
        std::vector<ScaleZero> sw(ch), sb(ch);
        if (kind == kConv) {
            for (auto& x : sw) x = {r.get<float>(), 0};
            for (int c = 0; c < ch; c++) sb[c] = {sw[c].scale * from.scale, 0};
            bias = r.skip(size_t(ch) * 4);
            weight = r.skip(size_t(9) * from.ch * ch);
            if (!r.ok) return nullptr;
        }
        Tensor out = s.activation("t" + id, last ? kRead : kNative, at, ch, scale, zero);
        if (!loaded) {
            Param param[2];
            std::vector<Tensor> in = {from.t};
            Tensor res = out, before;
            const char* type = "Conv2d";
            int params = 2;
            if (kind == kConv) {
                Tensor w = s.fixed("w" + id, kSigned8, {3, 3, from.ch, uint32_t(ch)}, weight, size_t(9) * from.ch * ch);
                s.perChannel(w, 3, std::move(sw));
                Tensor c = s.fixed("b" + id, kSigned32, {uint32_t(ch)}, bias, size_t(ch) * 4);
                s.perChannel(c, 0, std::move(sb));
                Tensor st = s.fixed("s" + id, kUint32, {2}, strides[stride - 1], 8);
                Tensor pa = s.fixed("p" + id, kUint32, {2, 2}, pads, 16);
                if (!s.add(w) || !s.add(c) || !s.add(st) || !s.add(pa)) return nullptr;
                in.push_back(w);
                in.push_back(c);
                param[0].kind = param[1].kind = 1;
                param[0].name = "stride";
                param[0].tensor = st;
                param[1].name = "pad_amount";
                param[1].tensor = pa;
            } else if (kind == kDepthToSpace) {
                type = "DepthToSpace";
                params = 1;
                param[0].name = "block_size";
                Tensor bs = s.fixed("z" + id, kUint32, {2}, strides[1], 8);
                if (!s.add(bs)) return nullptr;
                param[0].kind = 1;
                param[0].tensor = bs;
            } else {
                type = "ElementWiseAdd";
                params = 0;
                in.push_back(nodes[b].t);
            }
            if (relu) {
                before = s.activation("c" + id, kNative, at, ch, scale, zero);
                if (!s.add(before)) return nullptr;
            }
            if (!s.add(res)) return nullptr;
            auto node = [&](const std::string& name, const char* type, int params, Param* p, std::vector<Tensor>& in, Tensor* to) {
                Op op;
                op.name = s.names.emplace_back(name).c_str();
                op.package = "qti.aisw";
                op.type = type;
                op.params = uint32_t(params);
                op.param = params ? p : nullptr;
                op.inputs = uint32_t(in.size());
                op.input = in.data();
                op.outputs = 1;
                op.output = to;
                Error e = s.call(kGraphNode, s.graph, op);
                if (e) LOG("NPU: node %s failed, 0x%llx", name.c_str(), (unsigned long long)e);
                return !e;
            };
            if (!node("n" + id, type, params, param, in, relu ? &before : &res)) return nullptr;
            std::vector<Tensor> mid = {before};
            if (relu && !node("r" + id, "Relu", 0, nullptr, mid, &res)) return nullptr;
            out = res;
        }
        nodes.push_back({out, at, uint32_t(ch), scale, zero});
    }
    if (!r.ok || nodes.size() != size_t(ops) + 1 || nodes.back().side != uint32_t(side)) return nullptr;
    const Node& end = nodes.back();
    n->outputs = int(end.ch);
    n->outScale = end.scale;
    n->outZero = end.zero;
    s.in = nodes[0].t;
    s.out = end.t;
    if (!loaded) {
        CHECK(s.call(kGraphFinalize, s.graph, Handle(nullptr), Handle(nullptr)), "finalize");
        if (!cache.empty()) {
            uint64_t need = 0, wrote = 0;
            if (!s.call(kContextSize, s.context, &need) && need) {
                // The numbers of the tensors go too, a kept network knows them by that.
                std::vector<char> bin(need);
                if (!s.call(kContextBinary, s.context, (void*)bin.data(), need, &wrote)) {
                    std::string part = cache + ".part";
                    std::ofstream f(part, std::ios::binary);
                    uint32_t ids[2] = {s.in.id, s.out.id};
                    f.write(reinterpret_cast<char*>(&key), 8);
                    f.write(bin.data(), std::streamsize(wrote));
                    f.write(reinterpret_cast<char*>(ids), 8);
                    f.close();
                    if (!f || rename(part.c_str(), cache.c_str())) unlink(part.c_str());
                }
            }
        }
    } else {
        uint32_t ids[2];
        memcpy(ids, kept.data() + kept.size() - 8, 8);
        s.in.id = ids[0];
        s.out.id = ids[1];
    }
#undef CHECK
    LOG("NPU ready: runtime %s, %s", build, loaded ? "kept network" : "network compiled");
    return n;
}

bool Npu::run(const uint16_t* in, uint16_t* out) {
    Tensor a = s->in, b = s->out;
    a.data = const_cast<uint16_t*>(in);
    a.size = uint32_t(size_t(side) * side * inputs * 2);
    b.data = out;
    b.size = uint32_t(size_t(side) * side * outputs * 2);
    Error e = s->call(kGraphExecute, s->graph, (const Tensor*)&a, 1u, &b, 1u, Handle(nullptr), Handle(nullptr));
    if (e) LOG("NPU: run failed, 0x%llx", (unsigned long long)e);
    return !e;
}

// The network sees the root of the signal, where the noise is the same in light and shade, and the
// level of that noise in a fifth plane. It answers how many times that level each value is off.
bool clean(Npu& npu, std::vector<float>& raw, int w, int h, const RawParams& p,
           const std::vector<float>& frames, float strength) {
    constexpr float kTop = 1.6f, kLevel = 25.f;
    constexpr int kEdge = 32;  // what a pixel can see around it
    const int gw = w / 2, gh = h / 2, side = npu.side, step = side - 2 * kEdge;
    if (npu.inputs != 5 || npu.outputs != 4 || step <= 0 || frames.size() != size_t(gw) * gh || p.noiseS <= 0) return false;
    const float lift = p.noiseO / p.noiseS;
    // R, G, G, B of each arrangement, as places in the 2x2 quad.
    static const int order[4][4] = {{0, 1, 2, 3}, {1, 0, 3, 2}, {2, 3, 0, 1}, {3, 2, 1, 0}};
    const int* place = order[p.cfa & 3];
    auto mirror = [](int v, int n) { return v < 0 ? -v : v >= n ? 2 * n - 2 - v : v; };
    std::vector<float> res = raw;
    std::vector<uint16_t> in(size_t(side) * side * 5), out(size_t(side) * side * 4);
    for (int ty = 0; ty < gh; ty += step)
        for (int tx = 0; tx < gw; tx += step) {
            parallel(side, [&](int from, int to) {
                for (int y = from; y < to; y++)
                    for (int x = 0; x < side; x++) {
                        // The last tile looks past the border by more than the margin.
                        int sy = std::clamp(mirror(ty + y - kEdge, gh), 0, gh - 1);
                        int sx = std::clamp(mirror(tx + x - kEdge, gw), 0, gw - 1);
                        uint16_t* q = &in[(size_t(y) * side + x) * 5];
                        for (int c = 0; c < 4; c++) {
                            int k = place[c];
                            float v = (raw[size_t(2 * sy + k / 2) * w + 2 * sx + k % 2] - p.black[k]) / (p.white - p.black[k]);
                            v = std::min(std::sqrt(std::max(v + lift, 0.f)), kTop) / kTop;
                            q[c] = uint16_t(std::clamp(v / npu.inScale + 0.5f, 0.f, 65535.f));
                        }
                        float level = 0.5f * std::sqrt(p.noiseS / std::max(frames[size_t(sy) * gw + sx], 1.f));
                        q[4] = uint16_t(std::clamp(level * kLevel / npu.inScale + 0.5f, 0.f, 65535.f));
                    }
            });
            if (!npu.run(in.data(), out.data())) return false;
            parallel(std::min(step, gh - ty), [&](int from, int to) {
                for (int y = from; y < to; y++)
                    for (int x = 0; x < std::min(step, gw - tx); x++) {
                        const uint16_t* q = &out[(size_t(y + kEdge) * side + x + kEdge) * 4];
                        size_t g = size_t(ty + y) * gw + tx + x;
                        float level = 0.5f * std::sqrt(p.noiseS / std::max(frames[g], 1.f));
                        for (int c = 0; c < 4; c++) {
                            int k = place[c];
                            float range = p.white - p.black[k];
                            float& v = res[size_t(2 * (ty + y) + k / 2) * w + 2 * (tx + x) + k % 2];
                            float s = (v - p.black[k]) / range;
                            // Blown light has nothing to clean, and its colour must stay that way.
                            if (s >= 0.99f) continue;
                            float e = std::min(std::sqrt(std::max(s + lift, 0.f)), kTop);
                            float d = std::max(e - strength * level * (int(q[c]) - npu.outZero) * npu.outScale, 0.f);
                            v = p.black[k] + (d * d - lift) * range;
                        }
                    }
            });
        }
    raw.swap(res);
    return true;
}

}  // namespace engine
