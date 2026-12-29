#include <cassert>
#include <cstdint>
#include <jni.h>

#define __android_log_print(...) ((void) 0)
#define ANDROID_BITMAP_RESULT_SUCCESS 0
struct AndroidBitmapInfo { int stride; };
int AndroidBitmap_lockPixels(JNIEnv *, jobject, void **) { return -1; }
int AndroidBitmap_getInfo(JNIEnv *, jobject, AndroidBitmapInfo *) { return -1; }
int AndroidBitmap_unlockPixels(JNIEnv *, jobject) { return 0; }

constexpr int AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN = 1;
constexpr int AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE = 2;
constexpr int AIMAGE_FORMAT_RGBA_8888 = 1;
constexpr int AMEDIA_OK = 0;
constexpr int AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE = 1;
constexpr uint32_t AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM = 1;
constexpr uint32_t AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM = 2;
using media_status_t = int;

struct AHardwareBuffer { uint8_t rgba[4]; bool failLock; };
struct AHardwareBuffer_Desc {
    uint32_t width = 1, height = 1, stride = 1, format = 1;
    uint64_t usage = 0;
};
static AHardwareBuffer_Desc geometry;
static int acquireStatus;
int AImage_getWidth(struct AImage *, int32_t *out) { *out = 1; return AMEDIA_OK; }
int AImage_getHeight(struct AImage *, int32_t *out) { *out = 1; return AMEDIA_OK; }
struct ANativeWindow {} window;
struct AImage { AHardwareBuffer buffer; bool failGet; };
struct AImageReader { AImage *image = nullptr; };
struct AImageReader_ImageListener {
    void *context;
    void (*onImageAvailable)(void *, AImageReader *);
};

static int attempts, released;

int AHardwareBuffer_lock(AHardwareBuffer *buffer, int, int, void *, void **src) {
    ++attempts;
    if (buffer->failLock) return -1;
    *src = buffer->rgba;
    return 0;
}
void AHardwareBuffer_describe(AHardwareBuffer *, AHardwareBuffer_Desc *out) { *out = geometry; }
int AHardwareBuffer_unlock(AHardwareBuffer *, void *) { return 0; }
int AImageReader_newWithUsage(int, int, int, int, int, AImageReader **reader) {
    *reader = new AImageReader;
    return AMEDIA_OK;
}
int AImageReader_setImageListener(AImageReader *, AImageReader_ImageListener *) { return AMEDIA_OK; }
int AImageReader_getWindow(AImageReader *, ANativeWindow **out) {
    *out = &window;
    return AMEDIA_OK;
}
jobject ANativeWindow_toSurface(JNIEnv *, ANativeWindow *w) { return reinterpret_cast<jobject>(w); }
void AImageReader_delete(AImageReader *reader) { delete reader; }
int AImageReader_acquireLatestImage(AImageReader *reader, AImage **image) {
    if (acquireStatus) return acquireStatus;
    *image = reader->image;
    reader->image = nullptr;
    return AMEDIA_OK;
}
int AImage_getHardwareBuffer(AImage *image, AHardwareBuffer **out) {
    if (image->failGet) return -1;
    *out = &image->buffer;
    return AMEDIA_OK;
}
void AImage_delete(AImage *image) {
    ++released;
    delete image;
}

#include "bridge_capture.cpp"
#include "bridge_frame_buffer.cpp"

void DispatchPreview(const ImagePtr &) {}
void ShutdownPreview(JNIEnv *) {}

enum class Failure { None, GetBuffer, Lock };

static void send(uint8_t red, Failure failure = Failure::None) {
    auto *reader = g_capturer->reader;
    reader->image = new AImage{{{red, 0, 0, 255}, failure == Failure::Lock},
                               failure == Failure::GetBuffer};
    onImageAvailable(nullptr, reader);
}

static FrameInfo readFrame(uint8_t red) {
    auto frame = GetLockedPixels();
    assert(frame.data && frame.length == 3 && static_cast<uint8_t *>(frame.data)[2] == red);
    return frame;
}

int main() {
    assert(SetupNativeCapturer(nullptr, 1, 1));
    send(0, Failure::GetBuffer);
    assert(!GetLockedPixels().data && released == 1);

    send(1);
    auto first = readFrame(1);
    send(2);
    auto second = readFrame(2);
    send(3);
    auto third = readFrame(3);
    send(4);
    UnlockPixels(readFrame(3));
    assert(attempts == 3 && released == 4);
    UnlockPixels(first);
    UnlockPixels(readFrame(4));
    UnlockPixels(second);
    UnlockPixels(third);

    send(5, Failure::Lock);
    for (int i = 0; i < 3; ++i) UnlockPixels(readFrame(4));
    assert(attempts == 5 && released == 6);
    const auto deadline = g_capturer->fallbackUntil;
    assert(deadline);
    send(6, Failure::GetBuffer);
    UnlockPixels(readFrame(4));
    assert(attempts == 5 && released == 7 && g_capturer->fallbackUntil == deadline);

    // Expire the fallback without waiting. Further failures must not renew it.
    g_capturer->fallbackUntil = FrameClock::now();
    assert(!GetLockedPixels().data);
    send(7, Failure::Lock);
    assert(!GetLockedPixels().data);
    send(8);
    UnlockPixels(readFrame(8));
    assert(!g_capturer->fallbackUntil && GetFrameCount() == 9 && released == 9);
    g_capturer->fallbackUntil = FrameClock::now();
    send(9);
    send(10, Failure::Lock);
    UnlockPixels(readFrame(9));
    assert(g_capturer->published == 10 && g_capturer->fallbacks > 0);
    assert(CaptureDiagnostics().find("image=1x1 buffer=1x1") != std::string::npos);
    send(11);
    send(12);
    UnlockPixels(readFrame(12));
    assert(!g_capturer->fallbackUntil);
    geometry.stride = 0;
    send(13);
    UnlockPixels(readFrame(12));
    g_capturer->publishedAt -= std::chrono::seconds(2);
    assert(!GetLockedPixels().data);
    geometry.stride = 1;
    geometry.format = 1234;
    send(14);
    assert(!GetLockedPixels().data);
    geometry.format = 1;
    send(15);
    UnlockPixels(readFrame(15));
    acquireStatus = AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE;
    onImageAvailable(nullptr, g_capturer->reader);
    assert(!g_capturer->acquireErrors && !g_capturer->fallbackUntil);
    g_capturer->publishedAt -= std::chrono::seconds(2);
    UnlockPixels(readFrame(15)); // A static display can legitimately keep the same frame.
    acquireStatus = -5;
    onImageAvailable(nullptr, g_capturer->reader);
    assert(CaptureDiagnostics().find("acquire_errors=1") != std::string::npos);
    assert(!GetLockedPixels().data);
    acquireStatus = 0;
    send(16);
    acquireStatus = -5;
    onImageAvailable(nullptr, g_capturer->reader);
    UnlockPixels(readFrame(16));
    g_capturer->publishedAt -= std::chrono::seconds(2);
    assert(!GetLockedPixels().data);
    acquireStatus = 0;
    send(17);
    UnlockPixels(readFrame(17));
    assert(!g_capturer->fallbackUntil);
    auto held = readFrame(17);
    const auto id = GetFrameCount();
    assert(!ClearStaleFrame(id));
    g_capturer->publishedAt -= std::chrono::seconds(1);
    assert(ClearStaleFrame(id));
    assert(static_cast<uint8_t *>(held.data)[2] == 17);
    UnlockPixels(held);
    UnlockPixels(readFrame(0));
    send(18);
    assert(!ClearStaleFrame(id));
    UnlockPixels(readFrame(18));
    send(19);
    g_capturer->pending.arrived -= std::chrono::seconds(1);
    assert(ClearStaleFrame(GetFrameCount()));
    UnlockPixels(readFrame(0));
    ReleaseNativeCapturer(nullptr);
    assert(!ClearStaleFrame(id));
    assert(released == 20 && CaptureDiagnostics().empty());
    assert(!GetLockedPixels().data);
}

// This executable exercises the in-process path. The transport has its own socketpair test.
namespace worker {
bool enabled() { return false; }
FrameInfo capture() { std::abort(); }
int release(FrameInfo) { std::abort(); }
}
