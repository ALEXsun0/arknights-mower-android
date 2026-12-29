#ifndef BRIDGE_FRAME_BUFFER_H
#define BRIDGE_FRAME_BUFFER_H

#include "bridge_internal.h"

#include <android/hardware_buffer.h>
#include <string>

typedef enum {
    FRAME_STATE_FREE = 0,
    FRAME_STATE_WRITING = 2
} FrameBufferState;

#define FRAME_BUFFER_COUNT 3

typedef struct {
    uint8_t *bgr_data;
    size_t bgr_size;
    int64_t frame_count;
    int width;
    int height;
    int index;
} FrameBuffer;

std::string FrameGeometryDiagnostics();

bool PublishBlackFrame(int64_t frameId);

void InitFrameBuffers(int width, int height);

void ReleaseFrameBuffers();

enum class FrameWriteResult { Written, Busy, Invalid };

FrameWriteResult WriteHardwareBufferToFrame(AHardwareBuffer *buffer, int64_t frameId,
                                            int32_t imageWidth, int32_t imageHeight);

jobject CreateFrameBufferBitmap(JNIEnv *env);

int64_t GetFrameCount();

#endif // BRIDGE_FRAME_BUFFER_H
