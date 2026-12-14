#include "bridge_capture.h"

#include "bridge_frame_buffer.h"
#include "bridge_preview.h"

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>
#include <atomic>
#include <chrono>
#include <mutex>
#include <optional>

using FrameClock = std::chrono::steady_clock;

struct NativeCapturer {
    std::optional<FrameClock::time_point> fallbackUntil;
    AImageReader *reader = nullptr;
    ANativeWindow *window = nullptr;
    AImageReader_ImageListener listener{};
    int width = 0;
    int height = 0;
};

static NativeCapturer *g_capturer = nullptr;
std::mutex g_callbackMutex;
static ImagePtr g_pendingFrame;
static std::atomic<bool> g_stopping{true};
static std::atomic<int64_t> g_arrivals{0};

int64_t GetFrameCount() {
    return g_arrivals.load(std::memory_order_acquire);
}

// The caller holds the callback lock until the frame buffer has a reader.
bool PrepareFrameForReadLocked() {
    if (g_stopping.load(std::memory_order_acquire)) return false;

    auto &deadline = g_capturer->fallbackUntil;
    if (g_pendingFrame) {
        AHardwareBuffer *buffer = nullptr;
        auto result = FrameWriteResult::Invalid;
        if (AImage_getHardwareBuffer(g_pendingFrame.get(), &buffer) == AMEDIA_OK) {
            result = WriteHardwareBufferToFrame(buffer);
        }
        // Only buffer contention can be resolved by releasing a reader.
        if (result != FrameWriteResult::Busy) g_pendingFrame.reset();
        if (result == FrameWriteResult::Written) {
            deadline.reset();
            return true;
        }
        // Bound stale reads from the first failure, even if more bad frames arrive.
        if (!deadline) {
            deadline = FrameClock::now() + std::chrono::seconds(1);
        }
    }
    return !deadline || FrameClock::now() < *deadline;
}

static void onImageAvailable(void *context, AImageReader *reader) {
    (void) context;
    std::lock_guard<std::mutex> lock(g_callbackMutex);
    if (g_stopping.load(std::memory_order_acquire)) return;

    AImage *image = nullptr;
    if (AImageReader_acquireLatestImage(reader, &image) != AMEDIA_OK || !image) {
        return;
    }

    g_pendingFrame = ImagePtr(image, AImage_delete);
    g_arrivals.fetch_add(1, std::memory_order_release);
    DispatchPreview(g_pendingFrame);
}

jobject SetupNativeCapturer(JNIEnv *env, int width, int height) {
    ReleaseNativeCapturer(env);
    InitFrameBuffers(width, height);

    g_capturer = new NativeCapturer();
    g_capturer->width = width;
    g_capturer->height = height;

    media_status_t status = AImageReader_newWithUsage(
            width, height, AIMAGE_FORMAT_RGBA_8888,
            AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 6,
            &g_capturer->reader);
    if (status != AMEDIA_OK) {
        LOGE("AImageReader_newWithUsage failed: %d", status);
        delete g_capturer;
        g_capturer = nullptr;
        ReleaseFrameBuffers();
        return nullptr;
    }

    g_capturer->listener.context = g_capturer;
    g_capturer->listener.onImageAvailable = onImageAvailable;
    g_stopping.store(false, std::memory_order_release);
    status = AImageReader_setImageListener(g_capturer->reader, &g_capturer->listener);
    if (status != AMEDIA_OK) {
        LOGE("SetupNativeCapturer: AImageReader_setImageListener failed: %d", status);
        ReleaseNativeCapturer(env);
        return nullptr;
    }

    status = AImageReader_getWindow(g_capturer->reader, &g_capturer->window);
    if (status != AMEDIA_OK || !g_capturer->window) {
        LOGE("SetupNativeCapturer: AImageReader_getWindow failed: status=%d, window=%p",
             status, g_capturer->window);
        ReleaseNativeCapturer(env);
        return nullptr;
    }

    jobject surface = ANativeWindow_toSurface(env, g_capturer->window);
    if (!surface) ReleaseNativeCapturer(env);
    return surface;
}

void ReleaseNativeCapturer(JNIEnv *env) {
    g_stopping.store(true, std::memory_order_release);

    if (g_capturer) {
        if (g_capturer->reader) {
            AImageReader_setImageListener(g_capturer->reader, nullptr);
        }
        // Finish in-flight callbacks before close takes the reader's internal lock.
        // Android 12 can otherwise wait for a callback blocked in AImage_delete.
        {
            std::lock_guard<std::mutex> lock(g_callbackMutex);
            g_pendingFrame.reset();
            g_arrivals.store(0, std::memory_order_release);
        }
        ShutdownPreview(env);
        if (g_capturer->reader) {
            AImageReader_delete(g_capturer->reader);
        }

        delete g_capturer;
        g_capturer = nullptr;
        LOGI("NativeCapturer released");
    }

    ReleaseFrameBuffers();
}
