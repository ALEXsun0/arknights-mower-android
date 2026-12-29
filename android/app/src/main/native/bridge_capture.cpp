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
#include <sstream>

using FrameClock = std::chrono::steady_clock;
static constexpr auto MaxFallbackAge = std::chrono::seconds(1);

struct CaptureFrame {
    ImagePtr image;
    int64_t id = 0;
    FrameClock::time_point arrived{};
};

struct NativeCapturer {
    CaptureFrame pending, previous;
    FrameClock::time_point publishedAt{};
    int64_t published = 0;
    int64_t acquireErrors = 0, conversionErrors = 0, fallbacks = 0;
    std::optional<media_status_t> lastAcquireError;
    std::optional<FrameClock::time_point> fallbackUntil;
    AImageReader *reader = nullptr;
    ANativeWindow *window = nullptr;
    AImageReader_ImageListener listener{};
    int width = 0;
    int height = 0;
};

static NativeCapturer *g_capturer = nullptr;
std::mutex g_callbackMutex;

static std::atomic<bool> g_stopping{true};
static std::atomic<int64_t> g_arrivals{0};

int64_t GetFrameCount() {
    return g_arrivals.load(std::memory_order_acquire);
}

// The process and task checks ran outside this lock. Never overwrite a newer image.
bool ClearStaleFrame(int64_t expected) {
    std::lock_guard<std::mutex> lock(g_callbackMutex);
    if (g_stopping.load() || expected <= 0 || GetFrameCount() != expected) return false;
    auto &c = *g_capturer;
    auto last = c.pending.image ? c.pending.arrived : c.publishedAt;
    if (FrameClock::now() - last < std::chrono::milliseconds(500)) return false;
    if (!PublishBlackFrame(expected)) return false;
    c.previous = {};
    c.pending = {};
    c.published = expected;
    c.publishedAt = FrameClock::now();
    c.fallbackUntil.reset();
    c.lastAcquireError.reset();
    return true;
}

std::string CaptureDiagnostics() {
    std::unique_lock<std::mutex> lock(g_callbackMutex, std::try_to_lock);
    if (!lock.owns_lock()) return "capture=busy";
    if (g_stopping.load(std::memory_order_acquire)) return {};
    const auto &c = *g_capturer;
    auto age = std::chrono::duration_cast<std::chrono::milliseconds>(
            FrameClock::now() - c.publishedAt).count();
    std::ostringstream out;
    out << "published=" << c.published << " age_ms=" << (c.published ? age : -1)
        << " acquire_errors=" << c.acquireErrors << " conversion_errors=" << c.conversionErrors
        << " fallbacks=" << c.fallbacks << FrameGeometryDiagnostics();
    return out.str();
}

static FrameWriteResult ConvertFrame(NativeCapturer &c, const CaptureFrame &frame) {
    AHardwareBuffer *buffer = nullptr;
    int32_t width = 0, height = 0;
    auto *image = frame.image.get();
    if (AImage_getHardwareBuffer(image, &buffer) != AMEDIA_OK || !buffer ||
        AImage_getWidth(image, &width) != AMEDIA_OK || AImage_getHeight(image, &height) != AMEDIA_OK) {
        return FrameWriteResult::Invalid;
    }
    auto result = WriteHardwareBufferToFrame(buffer, frame.id, width, height);
    if (result == FrameWriteResult::Written) {
        c.published = frame.id;
        c.publishedAt = frame.arrived;
    }
    return result;
}

// The caller holds the callback lock until the frame buffer has a reader.
bool PrepareFrameForReadLocked() {
    if (g_stopping.load(std::memory_order_acquire)) return false;
    auto &c = *g_capturer;
    auto &deadline = c.fallbackUntil;
    // Only bound reuse after an actual failure. A static display may have no new buffers.
    auto useFallback = [&]() {
        const auto now = FrameClock::now();
        if (!c.published || now >= *deadline || now - c.publishedAt >= MaxFallbackAge) return false;
        ++c.fallbacks;
        return true;
    };
    if (c.pending.image) {
        const auto result = ConvertFrame(c, c.pending);
        if (result != FrameWriteResult::Busy) c.pending = {};
        if (result == FrameWriteResult::Written) {
            c.previous = {};
            if (c.lastAcquireError) {
                deadline = c.publishedAt + MaxFallbackAge;
                return useFallback();
            }
            deadline.reset();
            return true;
        }
        ++c.conversionErrors;
        const auto now = FrameClock::now();
        if (!deadline) {
            deadline = now + MaxFallbackAge;
            LOGW("Frame conversion failed: busy=%d", result == FrameWriteResult::Busy);
        }
        // A newer unread frame may have displaced a valid one since the last MAA read.
        if (result == FrameWriteResult::Invalid && c.previous.image) {
            if (now - c.previous.arrived < MaxFallbackAge) {
                const auto recovered = ConvertFrame(c, c.previous);
                if (recovered == FrameWriteResult::Written) {
                    deadline = c.publishedAt + MaxFallbackAge;
                } else if (recovered == FrameWriteResult::Invalid) {
                    ++c.conversionErrors;
                }
            }
            c.previous = {};
        }
    }
    return !deadline || useFallback();
}

static void onImageAvailable(void *context, AImageReader *reader) {
    (void) context;
    std::lock_guard<std::mutex> lock(g_callbackMutex);
    if (g_stopping.load(std::memory_order_acquire)) return;

    AImage *image = nullptr;
    auto &c = *g_capturer;
    const auto status = AImageReader_acquireLatestImage(reader, &image);
    if (status != AMEDIA_OK || !image) {
        if (status != AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) {
            ++c.acquireErrors;
            if (!c.fallbackUntil) c.fallbackUntil = FrameClock::now() + MaxFallbackAge;
            if (status != c.lastAcquireError) {
                c.lastAcquireError = status;
                LOGW("AImageReader_acquireLatestImage failed: %d", status);
            }
        }
        return;
    }

    c.lastAcquireError.reset();
    c.previous = std::move(c.pending);
    c.pending = {ImagePtr(image, AImage_delete), GetFrameCount() + 1, FrameClock::now()};
    g_arrivals.store(c.pending.id, std::memory_order_release);
    DispatchPreview(c.pending.image);
}

jobject SetupNativeCapturer(JNIEnv *env, int width, int height) {
    ReleaseNativeCapturer(env);
    InitFrameBuffers(width, height);

    g_capturer = new NativeCapturer();
    g_capturer->width = width;
    g_capturer->height = height;

    media_status_t status = AImageReader_newWithUsage(
            width, height, AIMAGE_FORMAT_RGBA_8888,
            AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 7,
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
            g_capturer->pending = {};
            g_capturer->previous = {};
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
