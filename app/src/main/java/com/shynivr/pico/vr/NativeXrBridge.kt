package com.shynivr.pico.vr

import android.app.Activity
import android.graphics.Bitmap

/**
 * JNI bridge to the native C++ OpenXR / OpenGL ES 3.0 renderer (`libshynivr_xr.so`).
 * All `on*` callbacks are invoked from the native OpenXR render thread.
 */
class NativeXrBridge(
    private val listener: Listener
) {
    interface Listener {
        fun onCreateVideoSurface(textureId: Int)
        fun onUpdateVideoFrame()
        fun onPanelPointer(u: Float, v: Float, hovered: Boolean, clicked: Boolean, pressed: Boolean)
        fun onControllerAction(action: Int)
        fun onXrInitFailed(reason: String)
        fun onXrSessionActive(active: Boolean)
    }

    fun start(activity: Activity): Boolean = nativeStart(activity)
    fun stop() = nativeStop()

    fun setConfig(
        projection: Int,
        stereo: Int,
        distance: Float,
        scale: Float,
        heightOffset: Float,
        curvature: Float,
        cinemaDim: Float,
        panelVisible: Boolean,
        passthrough: Boolean,
        lockToHead: Boolean,
        subtitleMargin: Float,
        tiltDeg: Float,
        saturation: Float,
        colorTemp: Float
    ) = nativeSetConfig(
        projection, stereo, distance, scale, heightOffset, curvature, cinemaDim, panelVisible,
        passthrough, lockToHead, subtitleMargin, tiltDeg, saturation, colorTemp
    )

    fun setVideoSize(width: Int, height: Int, aspect: Float) = nativeSetVideoSize(width, height, aspect)
    fun setSharpness(sharpness: Float) = nativeSetSharpness(sharpness)
    fun setVideoTexMatrix(matrix: FloatArray) = nativeSetVideoTexMatrix(matrix)
    fun recenter() = nativeRecenter()
    fun uploadPanelBitmap(bitmap: Bitmap) = nativeUploadPanelBitmap(bitmap)
    fun uploadSubtitleBitmap(bitmap: Bitmap) = nativeUploadSubtitleBitmap(bitmap)

    // Called from native C++
    @Suppress("unused")
    fun onCreateVideoSurface(textureId: Int) = listener.onCreateVideoSurface(textureId)

    @Suppress("unused")
    fun onUpdateVideoFrame() = listener.onUpdateVideoFrame()

    @Suppress("unused")
    fun onPanelPointer(u: Float, v: Float, hovered: Boolean, clicked: Boolean, pressed: Boolean) =
        listener.onPanelPointer(u, v, hovered, clicked, pressed)

    @Suppress("unused")
    fun onControllerAction(action: Int) = listener.onControllerAction(action)

    @Suppress("unused")
    fun onXrInitFailed(reason: String) = listener.onXrInitFailed(reason)

    @Suppress("unused")
    fun onXrSessionActive(active: Boolean) = listener.onXrSessionActive(active)

    private external fun nativeStart(activity: Activity): Boolean
    private external fun nativeStop()
    private external fun nativeSetConfig(
        projection: Int,
        stereo: Int,
        distance: Float,
        scale: Float,
        heightOffset: Float,
        curvature: Float,
        cinemaDim: Float,
        panelVisible: Boolean,
        passthrough: Boolean,
        lockToHead: Boolean,
        subtitleMargin: Float,
        tiltDeg: Float,
        saturation: Float,
        colorTemp: Float
    )
    private external fun nativeSetVideoSize(width: Int, height: Int, aspect: Float)
    private external fun nativeSetSharpness(sharpness: Float)
    private external fun nativeSetVideoTexMatrix(matrix: FloatArray)
    private external fun nativeRecenter()
    private external fun nativeUploadPanelBitmap(bitmap: Bitmap)
    private external fun nativeUploadSubtitleBitmap(bitmap: Bitmap)

    companion object {
        const val ACTION_PLAY_PAUSE = 1
        const val ACTION_TOGGLE_PANEL = 2
        const val ACTION_SEEK_BACK = 3
        const val ACTION_SEEK_FORWARD = 4
        const val ACTION_RECENTER = 5
        const val ACTION_VOL_UP = 6
        const val ACTION_VOL_DOWN = 7
        const val ACTION_SCALE_UP = 8
        const val ACTION_SCALE_DOWN = 9
        const val ACTION_BACK = 10

        val loaded: Boolean = runCatching {
            System.loadLibrary("openxr_loader")
            System.loadLibrary("shynivr_xr")
            true
        }.getOrDefault(false)
    }
}
