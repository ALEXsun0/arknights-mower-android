#ifndef BRIDGE_CAPTURE_H
#define BRIDGE_CAPTURE_H

#include "bridge_internal.h"
#include <media/NdkImage.h>
#include <memory>
#include <mutex>
#include <string>

bool ClearStaleFrame(int64_t expected);
std::string CaptureDiagnostics();

using ImagePtr = std::shared_ptr<AImage>;
extern std::mutex g_callbackMutex;
bool PrepareFrameForReadLocked();

jobject SetupNativeCapturer(JNIEnv *env, int width, int height);

void ReleaseNativeCapturer(JNIEnv *env);

#endif // BRIDGE_CAPTURE_H
