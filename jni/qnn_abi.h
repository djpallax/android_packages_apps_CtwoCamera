/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
#pragma once

// The part of the binary interface of the QNN runtime that npu.cpp needs, described for
// interoperability: core API 2, as found in libQnnHtp.so of the firmware.

#include <cstdint>

namespace engine::qnn {

enum : uint32_t { kUint32 = 0x0132, kSigned8 = 0x0308, kSigned32 = 0x0332, kUnsigned16 = 0x0416 };
enum : uint32_t { kWrite = 0, kRead = 1, kNative = 3, kStatic = 4 };
constexpr uint32_t kNone = 0x7FFFFFFF;

struct ScaleZero { float scale; int32_t zero; };

struct Quant {
    uint32_t defined = kNone, encoding = kNone;
    union {
        ScaleZero one;
        struct { int32_t axis; uint32_t count; ScaleZero* each; } axis;
        uint64_t room[4];
    };
    Quant() : room{} {}
};

struct Tensor {
    uint32_t version = 1;
    alignas(8) uint32_t id = 0;
    const char* name = nullptr;
    uint32_t kind = kNative, format = 0, type = 0;
    Quant quant;
    uint32_t rank = 0;
    uint32_t* dims = nullptr;
    uint32_t memory = 0;
    void* data = nullptr;
    uint32_t size = 0;
    uint64_t later[3] = {};  // fields of the second version
};

struct Param {
    uint32_t kind = 0;  // 0 scalar, 1 tensor
    const char* name = nullptr;
    union {
        struct { uint32_t type; union { uint32_t u32; uint64_t room; }; } scalar;
        Tensor tensor;
    };
    Param() : tensor() {}
};

struct Op {
    uint32_t version = 1;
    const char* name; const char* package; const char* type;
    uint32_t params; Param* param;
    uint32_t inputs; Tensor* input;
    uint32_t outputs; Tensor* output;
};

struct GraphOption { uint32_t option = 0; const void* custom = nullptr; };  // 0: of the backend
struct Optimize { uint32_t option = 1; alignas(8) uint32_t type = 3; float value = 3; };       // finalize, as hard as it can

using Handle = void*;
using Error = uint64_t;

// Order in the table of functions.
enum Slot {
    kBackendCreate = 1, kBackendBuildId = 4, kBackendFree = 8,
    kContextCreate = 9, kContextSize = 11, kContextBinary = 12, kContextLoad = 13, kContextFree = 14,
    kGraphCreate = 15, kGraphNode = 18, kGraphFinalize = 19, kGraphRetrieve = 20, kGraphExecute = 21,
    kGraphTensor = 24, kDeviceCreate = 40, kDeviceFree = 43, kSlots = 44,
};

struct Interface {
    uint32_t backend;
    const char* provider;
    uint32_t core[3], own[3];
    void* call[kSlots];
};

}  // namespace engine::qnn
