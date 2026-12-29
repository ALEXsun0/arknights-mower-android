#include "bridge_capture.h"
#include "bridge_frame_buffer.h"
#include "bridge_input.h"
#include "bridge_internal.h"
#include "bridge_preview.h"
#include <dlfcn.h>
#include <unistd.h>

void serveMaaWorker(JNIEnv *, jclass, jint, jint);
jboolean attachMaaWorker(JNIEnv *, jclass, jint);

// Some ROMs discard INFO before it reaches logcat. Only change this shell process.
static void configureBridgeLogging() {
    if (getuid() != 2000) return;
    using IsLoggable = int (*)(int, const char *, int);
    auto loggable = reinterpret_cast<IsLoggable>(dlsym(RTLD_DEFAULT, "__android_log_is_loggable"));
    if (!loggable) return;
    if (loggable(ANDROID_LOG_INFO, LOG_TAG, ANDROID_LOG_VERBOSE) &&
        loggable(ANDROID_LOG_INFO, "Mower", ANDROID_LOG_VERBOSE) &&
        loggable(ANDROID_LOG_INFO, "MaaCore", ANDROID_LOG_VERBOSE)) return;
    using SetPriority = int32_t (*)(int32_t);
    auto setPriority = reinterpret_cast<SetPriority>(dlsym(RTLD_DEFAULT, "__android_log_set_minimum_priority"));
    if (setPriority) setPriority(ANDROID_LOG_INFO);
}

static jstring ping(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return env->NewStringUTF("LibBridge");
}

static jobject nativeGetFrameBufferBitmap(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return CreateFrameBufferBitmap(env);
}

static void nativeSetPreviewSurface(JNIEnv *env, jclass clazz, jobject jSurface) {
    (void) clazz;
    SetPreviewSurface(env, jSurface);
}

static void nativeShutdownPreview(JNIEnv *env, jclass clazz) {
    (void) clazz;
    ShutdownPreview(env);
}

static jobject nativeSetupNativeCapturer(JNIEnv *env, jclass clazz, jint width, jint height) {
    (void) clazz;
    return SetupNativeCapturer(env, width, height);
}

static void nativeReleaseNativeCapturer(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    ReleaseNativeCapturer(env);
}

static jboolean nativeClearStaleFrame(JNIEnv *, jclass, jlong expected) {
    return ClearStaleFrame(expected);
}

static jlong nativeGetFrameCount(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return static_cast<jlong>(GetFrameCount());
}

static jstring nativeCaptureDiagnostics(JNIEnv *env, jclass) {
    return env->NewStringUTF(CaptureDiagnostics().c_str());
}

static void nativeSetPip(JNIEnv *, jclass, jboolean pip) {
    SetPreviewMinIntervalMs(pip ? 50 : 16);
}

static JNINativeMethod gMethods[] = {
        {"serveMaaWorker", "(II)V", reinterpret_cast<void *>(serveMaaWorker)},
        {"attachMaaWorker", "(I)Z", reinterpret_cast<void *>(attachMaaWorker)},
        {"captureDiagnostics", "()Ljava/lang/String;", reinterpret_cast<void *>(nativeCaptureDiagnostics)},
        {"setPreviewPip", "(Z)V", reinterpret_cast<void *>(nativeSetPip)},
        {"ping",                  "()Ljava/lang/String;",        reinterpret_cast<void *>(ping)},
        {"setupNativeCapturer",   "(II)Landroid/view/Surface;",  reinterpret_cast<void *>(nativeSetupNativeCapturer)},
        {"releaseNativeCapturer", "()V",                         reinterpret_cast<void *>(nativeReleaseNativeCapturer)},
        {"shutdownPreview",       "()V",                         reinterpret_cast<void *>(nativeShutdownPreview)},
        {"setPreviewSurface",     "(Ljava/lang/Object;)V",       reinterpret_cast<void *>(nativeSetPreviewSurface)},
        {"getFrameBufferBitmap",  "()Landroid/graphics/Bitmap;", reinterpret_cast<void *>(nativeGetFrameBufferBitmap)},
        {"clearStaleFrame", "(J)Z", reinterpret_cast<void *>(nativeClearStaleFrame)},
        {"getFrameCount",         "()J",                         reinterpret_cast<void *>(nativeGetFrameCount)},
};

static constexpr char kNativeBridgeClass[] = "com/aliothmoon/maameow/bridge/NativeBridgeLib";
static constexpr char kDriverClass[] = "com/aliothmoon/maameow/maa/DriverClass";

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    configureBridgeLogging();

    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }

    jclass nativeLibClass = env->FindClass(kNativeBridgeClass);
    if (!nativeLibClass) {
        CheckJNIException(env, "FindClass(NativeBridgeLib)");
        return JNI_ERR;
    }

    if (env->RegisterNatives(
            nativeLibClass, gMethods,
            static_cast<jint>(sizeof(gMethods) / sizeof(gMethods[0]))) < 0) {
        CheckJNIException(env, "RegisterNatives(NativeBridgeLib)");
        env->DeleteLocalRef(nativeLibClass);
        return JNI_ERR;
    }
    env->DeleteLocalRef(nativeLibClass);

    if (!InitInputBridge(vm, env, kDriverClass)) {
        return JNI_ERR;
    }

    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
    (void) reserved;

    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        ShutdownPreview(env);
        ReleaseInputBridge(env);
    }
}
