/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace engine {

/**
 * A network of convolutions on the Hexagon NPU, through the runtime the firmware brings. Nothing of
 * it is needed to build or to install: without one, open() returns null.
 *
 * Weights have 8 bits and activations 16; the NPU of this phone does not do floating point.
 */
class Npu {
  public:
    /**
     * Builds the network in data (made by tools/net/pack.py) for tiles of side x side.
     * cache: a file to keep the compiled network in, or empty.
     */
    static std::unique_ptr<Npu> open(const uint8_t* data, size_t size, int side, const std::string& cache);
    ~Npu();
    Npu(const Npu&) = delete;
    Npu& operator=(const Npu&) = delete;

    /** One tile, rows of pixels of channels. Input and output are unsigned with the scales below. */
    bool run(const uint16_t* in, uint16_t* out);

    int side = 0, inputs = 0, outputs = 0;
    float inScale = 0, outScale = 0;
    int outZero = 0;

  private:
    Npu();
    struct State;
    std::unique_ptr<State> s;
};

struct RawParams;

/**
 * Takes the noise out of a merged Bayer plane, in place. frames: how many were averaged in each
 * quad. strength: share of the noise to remove. False when the network failed, and the plane is as
 * it was.
 */
bool clean(Npu& npu, std::vector<float>& raw, int w, int h, const RawParams& p,
           const std::vector<float>& frames, float strength);

}  // namespace engine
