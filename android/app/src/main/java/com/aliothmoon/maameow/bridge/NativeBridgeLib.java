package com.aliothmoon.maameow.bridge;

import android.graphics.Bitmap;
import android.view.Surface;

import com.aliothmoon.maameow.third.Ln;

import dalvik.annotation.optimization.FastNative;

public class NativeBridgeLib {
    public static boolean LOADED;

    static {
        try {
            System.loadLibrary("bridge");
            LOADED = true;
        } catch (Throwable e) {
            LOADED = false;
            Ln.e("NativeBridgeLib static initializer: ", e);
        }
    }

    // for test
    @FastNative
    public static native String ping();

    public static native Surface setupNativeCapturer(int width, int height);

    public static native void releaseNativeCapturer();

    public static native boolean clearStaleFrame(long expected);
    public static native String captureDiagnostics();
    public static native void serveMaaWorker(int socket, int display);
    public static native boolean attachMaaWorker(int socket);

    public static native void shutdownPreview();
    public static native void setPreviewPip(boolean pip);

    public static native void setPreviewSurface(Object surface);

    /**
     * 测试用
     */
    public static native Bitmap getFrameBufferBitmap();

    @FastNative
    public static native long getFrameCount();

}
