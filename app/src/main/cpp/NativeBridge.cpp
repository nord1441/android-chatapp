#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "MmdRenderer.h"

#define LOG_TAG "NativeBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---------------------------------------------------------------------------
// Helper: cast jlong handle to MmdRenderer*
// ---------------------------------------------------------------------------
static mmdwall::MmdRenderer* renderer(jlong handle) {
    return reinterpret_cast<mmdwall::MmdRenderer*>(static_cast<uintptr_t>(handle));
}

extern "C" {

// ---------------------------------------------------------------------------
// nativeInit() -> Long  (0 = failure)
// Constructs MmdRenderer on heap, calls initGl() with the EGL context that
// is already current on the calling render thread.
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeInit(JNIEnv* /*env*/, jobject /*obj*/) {
    auto* r = new mmdwall::MmdRenderer();
    if (!r->initGl()) {
        LOGE("MmdRenderer::initGl() failed");
        delete r;
        return 0L;
    }
    LOGI("MmdRenderer created and GL initialised (handle=%p)", r);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(r));
}

// ---------------------------------------------------------------------------
// nativeResize(handle, width, height)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeResize(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle, jint width, jint height) {
    if (handle == 0L) return;
    renderer(handle)->resize(width, height);
}

// ---------------------------------------------------------------------------
// nativeSetBackground(handle, bitmap) -> Boolean
// Reads pixels from an RGBA_8888 Bitmap via AndroidBitmap API and uploads
// them to the native renderer. Converts if not RGBA_8888.
// ---------------------------------------------------------------------------
JNIEXPORT jboolean JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetBackground(
        JNIEnv* env, jobject /*obj*/, jlong handle, jobject bitmap) {
    if (handle == 0L || bitmap == nullptr) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) < 0) {
        LOGE("nativeSetBackground: AndroidBitmap_getInfo failed");
        return JNI_FALSE;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) {
        LOGE("nativeSetBackground: AndroidBitmap_lockPixels failed");
        return JNI_FALSE;
    }

    bool ok = false;

    if (info.format == ANDROID_BITMAP_FORMAT_RGBA_8888) {
        // Fast path: already RGBA8 — pass directly.
        ok = renderer(handle)->setBackgroundFromPixels(
                static_cast<const uint8_t*>(pixels),
                static_cast<int>(info.width),
                static_cast<int>(info.height));
    } else {
        // Slow path: convert to RGBA8 by hand.
        // Only RGB_565 is commonly encountered for compressed assets.
        LOGI("nativeSetBackground: bitmap format=%d, converting to RGBA8", info.format);
        const int w = static_cast<int>(info.width);
        const int h = static_cast<int>(info.height);
        std::vector<uint8_t> rgba(w * h * 4);
        const uint8_t* src = static_cast<const uint8_t*>(pixels);

        if (info.format == ANDROID_BITMAP_FORMAT_RGB_565) {
            for (int y = 0; y < h; ++y) {
                const uint16_t* row = reinterpret_cast<const uint16_t*>(src + y * info.stride);
                uint8_t* dst = rgba.data() + y * w * 4;
                for (int x = 0; x < w; ++x) {
                    uint16_t px = row[x];
                    dst[0] = static_cast<uint8_t>(((px >> 11) & 0x1f) * 255 / 31);
                    dst[1] = static_cast<uint8_t>(((px >>  5) & 0x3f) * 255 / 63);
                    dst[2] = static_cast<uint8_t>(( px        & 0x1f) * 255 / 31);
                    dst[3] = 255;
                    dst += 4;
                }
            }
        } else {
            // Unsupported format — fill with magenta so it's clearly visible.
            LOGE("nativeSetBackground: unsupported bitmap format %d, using magenta placeholder", info.format);
            for (int i = 0; i < w * h; ++i) {
                rgba[i * 4 + 0] = 255;
                rgba[i * 4 + 1] = 0;
                rgba[i * 4 + 2] = 255;
                rgba[i * 4 + 3] = 255;
            }
        }
        ok = renderer(handle)->setBackgroundFromPixels(rgba.data(), w, h);
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// ---------------------------------------------------------------------------
// nativeCreateVideoTexture(handle) -> Int (external OES texture id; 0 = failure)
// ---------------------------------------------------------------------------
JNIEXPORT jint JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeCreateVideoTexture(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle) {
    if (handle == 0L) return 0;
    return static_cast<jint>(renderer(handle)->createVideoTexture());
}

// ---------------------------------------------------------------------------
// nativeSetVideoSize(handle, width, height)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetVideoSize(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle, jint width, jint height) {
    if (handle == 0L) return;
    renderer(handle)->setVideoSize(width, height);
}

// ---------------------------------------------------------------------------
// nativeSetVideoMatrix(handle, float[16])
// Copies the SurfaceTexture transform matrix into the renderer.
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetVideoMatrix(
        JNIEnv* env, jobject /*obj*/, jlong handle, jfloatArray matrix) {
    if (handle == 0L || matrix == nullptr) return;
    if (env->GetArrayLength(matrix) < 16) return;
    float m[16];
    env->GetFloatArrayRegion(matrix, 0, 16, m);
    renderer(handle)->setVideoMatrix(m);
}

// ---------------------------------------------------------------------------
// nativeLoadModel(handle, pmxPath) -> Int  (0 = ok, negative = error)
// ---------------------------------------------------------------------------
JNIEXPORT jint JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeLoadModel(
        JNIEnv* env, jobject /*obj*/, jlong handle, jstring pmxPath) {
    if (handle == 0L || pmxPath == nullptr) return -1;
    const char* path = env->GetStringUTFChars(pmxPath, nullptr);
    int result = renderer(handle)->loadModel(path);
    env->ReleaseStringUTFChars(pmxPath, path);
    return result;
}

// ---------------------------------------------------------------------------
// nativeLoadMotions(handle, String[] vmdPaths) -> Int
//   >=1 = number of VMDs merged, negative = error (see MmdRenderer::loadMotions)
// ---------------------------------------------------------------------------
JNIEXPORT jint JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeLoadMotions(
        JNIEnv* env, jobject /*obj*/, jlong handle, jobjectArray vmdPaths) {
    if (handle == 0L || vmdPaths == nullptr) return -1;

    const jsize count = env->GetArrayLength(vmdPaths);
    if (count <= 0) return -1;

    // Pull each jstring into a UTF char buffer; keep the jstring refs so we can
    // release the chars afterwards.
    std::vector<const char*> cPaths(static_cast<size_t>(count), nullptr);
    std::vector<jstring>     jStrs(static_cast<size_t>(count), nullptr);
    for (jsize i = 0; i < count; ++i) {
        auto js = reinterpret_cast<jstring>(env->GetObjectArrayElement(vmdPaths, i));
        jStrs[i] = js;
        cPaths[i] = (js != nullptr) ? env->GetStringUTFChars(js, nullptr) : nullptr;
    }

    int result = renderer(handle)->loadMotions(cPaths.data(), static_cast<int>(count));

    for (jsize i = 0; i < count; ++i) {
        if (jStrs[i] != nullptr) {
            if (cPaths[i] != nullptr) env->ReleaseStringUTFChars(jStrs[i], cPaths[i]);
            env->DeleteLocalRef(jStrs[i]);
        }
    }
    return result;
}

// ---------------------------------------------------------------------------
// nativeSetMorphOverride(handle, name, weight, fadeSeconds)
// Morph names are Japanese PMX names; GetStringUTFChars yields modified UTF-8,
// identical to standard UTF-8 for BMP characters (all MMD morph names).
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetMorphOverride(
        JNIEnv* env, jobject /*obj*/, jlong handle, jstring name,
        jfloat weight, jfloat fadeSeconds) {
    if (handle == 0L || name == nullptr) return;
    const char* cName = env->GetStringUTFChars(name, nullptr);
    if (cName == nullptr) return; // OOM: exception pending, nothing to release
    std::string morphName(cName);
    env->ReleaseStringUTFChars(name, cName);
    renderer(handle)->setMorphOverride(morphName, weight, fadeSeconds);
}

// ---------------------------------------------------------------------------
// nativeClearMorphOverrides(handle, fadeSeconds)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeClearMorphOverrides(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle, jfloat fadeSeconds) {
    if (handle == 0L) return;
    renderer(handle)->clearMorphOverrides(fadeSeconds);
}

// ---------------------------------------------------------------------------
// nativePlayAction(handle, vmdPath, fadeSeconds) -> Int
//   0 = playing; negative = error (see MmdRenderer::playAction; -1 also for a
//   null handle/path). Returns to idle automatically when the action ends.
// ---------------------------------------------------------------------------
JNIEXPORT jint JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativePlayAction(
        JNIEnv* env, jobject /*obj*/, jlong handle, jstring vmdPath, jfloat fadeSeconds) {
    if (handle == 0L || vmdPath == nullptr) return -1;
    const char* path = env->GetStringUTFChars(vmdPath, nullptr);
    if (path == nullptr) return -1;
    int result = renderer(handle)->playAction(path, fadeSeconds);
    env->ReleaseStringUTFChars(vmdPath, path);
    return result;
}

// ---------------------------------------------------------------------------
// nativeSetTransform(handle, x, y, scale, rotYDeg, landscapeOffsetX, landscapeOffsetY)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetTransform(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle,
        jfloat x, jfloat y, jfloat scale, jfloat rotYDeg,
        jfloat landscapeOffsetX, jfloat landscapeOffsetY) {
    if (handle == 0L) return;
    renderer(handle)->setTransform(x, y, scale, rotYDeg, landscapeOffsetX, landscapeOffsetY);
}

// ---------------------------------------------------------------------------
// nativeSetSphereEnabled(handle, enabled)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetSphereEnabled(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle, jboolean enabled) {
    if (handle == 0L) return;
    renderer(handle)->setSphereEnabled(enabled == JNI_TRUE);
}

// ---------------------------------------------------------------------------
// nativeSetBackdrop(handle, enabled, r, g, b, a)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeSetBackdrop(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle, jboolean enabled,
        jfloat r, jfloat g, jfloat b, jfloat a) {
    if (handle == 0L) return;
    renderer(handle)->setBackdrop(enabled == JNI_TRUE, r, g, b, a);
}

// ---------------------------------------------------------------------------
// nativeRenderFrame(handle, elapsedSeconds)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeRenderFrame(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle, jdouble elapsedSeconds) {
    if (handle == 0L) return;
    renderer(handle)->renderFrame(elapsedSeconds);
}

// ---------------------------------------------------------------------------
// nativeResetFrameClock(handle)
// Signals the native renderer to reset m_lastElapsed on the next renderFrame()
// call, producing dt=0 for that frame. Call this on the render thread when
// the wallpaper transitions invisible→visible (Task 5.3 resume reset).
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeResetFrameClock(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle) {
    if (handle == 0L) return;
    renderer(handle)->resetFrameClock();
}

// ---------------------------------------------------------------------------
// nativeDestroy(handle)
// Deletes the MmdRenderer (calls destroy() internally via dtor).
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_uk_nordtek_characterchat_avatar_NativeRenderer_nativeDestroy(
        JNIEnv* /*env*/, jobject /*obj*/, jlong handle) {
    if (handle == 0L) return;
    mmdwall::MmdRenderer* r = renderer(handle);
    delete r; // destructor calls destroy()
    LOGI("MmdRenderer destroyed");
}

} // extern "C"
