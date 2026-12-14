#ifndef BRIDGE_PREVIEW_H
#define BRIDGE_PREVIEW_H

#include "bridge_capture.h"
#include "bridge_internal.h"

void SetPreviewSurface(JNIEnv *env, jobject jSurface);

void SetPreviewMinIntervalMs(int intervalMs);

void ShutdownPreview(JNIEnv *env);

void DispatchPreview(const ImagePtr &image);

#endif // BRIDGE_PREVIEW_H
