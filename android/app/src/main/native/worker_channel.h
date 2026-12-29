#pragma once

#include "bridge.h"
#include <cstddef>
#include <cstdint>

namespace worker {
constexpr uint32_t Width = 1920, Height = 1080, Bytes = Width * Height * 3, Slots = 3;
constexpr size_t MappingSize = static_cast<size_t>(Bytes) * Slots;

// One connection per worker. No pointers cross the process boundary.
bool attach(int socket, void *pixels);
bool enabled();
FrameInfo capture();
int release(FrameInfo frame);
int input(const MethodParam &param);
void serve(int socket, int display, void *pixels);
}
