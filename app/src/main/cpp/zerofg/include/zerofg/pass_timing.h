// SPDX-License-Identifier: Apache-2.0 OR GPL-2.0-or-later
// Orion addition: a debug aid for rigs and the phone self-test, never switched on in a game.
// When ActivePassTiming() points at a PassTiming, the engine writes a bottom-of-pipe timestamp after every dispatch it records, into `pool`
// at index `used` (then counts up), and notes which pass it was. The caller writes timestamp 0 itself before Interpolate; pass i then took
// stamp[i + 1] - stamp[i] (barrier drain included, which belongs to the pass that produced the data).
#pragma once
#include <vulkan/vulkan.h>

#include <cstdint>
#include <vector>

namespace zerofg {

struct PassTiming {
  VkQueryPool pool = VK_NULL_HANDLE;
  uint32_t capacity = 0;
  uint32_t used = 1;                  // stamp 0 belongs to the caller
  std::vector<const char*> names;     // names[i]: the pass that ended at stamp i + 1
};

inline PassTiming*& ActivePassTiming() {
  static PassTiming* active = nullptr;
  return active;
}

}  // namespace zerofg
