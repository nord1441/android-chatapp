//
// MmdRenderer: native GLES 3.0 renderer for an MMD (PMX) model on top of a
// fullscreen background quad. Wraps Saba's MMD model core (saba::PMXModel).
//
// Phase 2 scope: load + render the model in BIND POSE only. No motion, no
// physics yet (Phase 3).
// Phase 3.1: loadMotions() merges one or more VMDs via Saba and plays them on
// a seamless loop (30 fps, fmod looping). Physics is added in Task 3.2.
//
// All methods must be called with a current GL context on the render thread.
// No JNI here -- the JNI bridge (Task 2.3) calls into this class.
//
#ifndef MMDWALL_MMD_RENDERER_H_
#define MMDWALL_MMD_RENDERER_H_

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include <GLES3/gl3.h>

#include "BackgroundQuad.h"

namespace saba {
class PMXModel;
class VMDAnimation;
}

namespace mmdwall {

class MmdRenderer {
public:
    MmdRenderer();
    ~MmdRenderer();

    MmdRenderer(const MmdRenderer&) = delete;
    MmdRenderer& operator=(const MmdRenderer&) = delete;

    // Compile shaders, create GL objects, set baseline GL state.
    bool initGl();

    // Surface resize -- updates viewport-derived projection and the quad.
    void resize(int w, int h);

    // Upload the background image (RGBA8) -- forwards to BackgroundQuad.
    bool setBackgroundFromPixels(const uint8_t* rgba, int w, int h);

    // --- Video background (external OES texture) -------------------------------
    // Create the external OES texture (switches the background to VIDEO mode) and
    // return its GL id; the caller wraps it in a SurfaceTexture for MediaPlayer.
    GLuint createVideoTexture();
    // Provide the video frame size for cover-crop aspect.
    void setVideoSize(int w, int h);
    // Update the SurfaceTexture transform matrix (16 column-major floats).
    void setVideoMatrix(const float m16[16]);

    // Load a PMX model and build GL buffers + per-material textures.
    // Returns 0 on success, negative error code on failure.
    int loadModel(const char* pmxPath);

    // Loads and MERGES multiple VMD motions into one looping animation
    // (MMD-standard layering: e.g. body motion + facial/lip-sync). Intended for
    // non-overlapping layers; overlapping the same bone across files may conflict.
    // Requires loadModel() first. Returns the number of VMDs successfully merged
    // (>=1) on success, or a negative error code:
    //   -1 null/empty paths, -2 no model, -3 none could be applied,
    //   -4 VMDAnimation::Create failed.
    int loadMotions(const char* const* paths, int count);

    // Set model placement: screen-space offset (x, y), uniform scale, and
    // rotation about the Y axis in degrees. landscapeOffsetX/Y are extra NDC-like
    // offsets applied ONLY when the surface is landscape (width > height), letting
    // the user reposition the model on wide/tablet screens without affecting the
    // portrait layout.
    void setTransform(float x, float y, float scale, float rotYDeg,
                      float landscapeOffsetX, float landscapeOffsetY);

    // Enable/disable sphere (environment-reflection) map application. Off by default.
    void setSphereEnabled(bool enabled) { m_sphereEnabled = enabled; }

    // Draw one frame: background quad, then the model in bind pose.
    void renderFrame(double elapsedSeconds);

    // Signal that the next renderFrame() call should reset m_lastElapsed to
    // elapsedSeconds (producing dt=0) instead of computing the normal delta.
    // Call this (via JNI) when the wallpaper becomes visible again after a
    // pause, so physics doesn't take a maxed-out step on the first resumed frame.
    // Thread-safe: sets an atomic flag that renderFrame() consumes.
    void resetFrameClock();

    // Release all GL + model resources.
    void destroy();

private:
    // Per-material GL texture set (0 == "use placeholder / none").
    struct MaterialTextures {
        GLuint texture = 0;       // diffuse / base texture
        GLuint spTexture = 0;     // sphere map
        GLuint toonTexture = 0;   // toon ramp
        bool hasTexture = false;
        bool hasSpTexture = false;
        bool hasToonTexture = false;
        int spMode = 0;           // 0 none, 1 mul, 2 add
    };

    // Load an image file via stb_image and upload as an RGBA8 texture.
    // Returns 0 and logs on failure (caller decides on placeholder).
    GLuint loadTextureFromFile(const std::string& path, bool clampToEdge);

    // Lazily create a 1x1 magenta placeholder texture (shared).
    GLuint placeholderTexture();

    // Lazily create a neutral shadow→light grayscale toon ramp (shared). Used
    // when a model's toon texture (often a shared MMD toon like toon01.bmp that
    // isn't shipped with the model) fails to load — avoids tinting the model
    // magenta and still gives soft cel shading.
    GLuint defaultToonTexture();

    void releaseModelGl();
    void uploadVertices();
    void computeMatrices(float outWV[16], float outWVP[16]) const;

    // GL program + uniform locations for the MMD toon shader.
    GLuint m_program = 0;
    GLint m_uWV = -1, m_uWVP = -1;
    GLint m_uAlpha = -1, m_uDiffuse = -1, m_uAmbient = -1, m_uSpecular = -1, m_uSpecularPower = -1;
    GLint m_uLightColor = -1, m_uLightDir = -1;
    GLint m_uTexMode = -1, m_uTex = -1, m_uTexMulFactor = -1, m_uTexAddFactor = -1;
    GLint m_uToonTexMode = -1, m_uToonTex = -1, m_uToonTexMulFactor = -1, m_uToonTexAddFactor = -1;
    GLint m_uSphereTexMode = -1, m_uSphereTex = -1, m_uSphereTexMulFactor = -1, m_uSphereTexAddFactor = -1;

    // Edge/outline pass (MMD-style toon contour).
    GLuint m_edgeProgram = 0;
    GLint m_eWV = -1, m_eWVP = -1, m_eScreenSize = -1, m_eEdgeSize = -1, m_eEdgeColor = -1;

    // GL geometry buffers.
    GLuint m_vao = 0;
    GLuint m_posVbo = 0;
    GLuint m_norVbo = 0;
    GLuint m_uvVbo = 0;
    GLuint m_ibo = 0;
    GLenum m_indexType = GL_UNSIGNED_INT; // derived from index element size
    GLsizei m_vertexCount = 0;

    GLuint m_placeholderTex = 0;
    GLuint m_defaultToonTex = 0;

    // Whether sphere (environment-reflection) maps are applied. Default off.
    bool m_sphereEnabled = false;

    // Model stored as shared_ptr so VMDAnimation::Create() can share ownership
    // (its signature is Create(std::shared_ptr<MMDModel>)).
    std::shared_ptr<saba::PMXModel> m_model;
    std::vector<MaterialTextures> m_materialTextures;
    std::string m_modelDir; // directory of the loaded PMX, for resolving textures

    // VMD animation (Task 3.1). Null when no motion is loaded (bind-pose path).
    std::unique_ptr<saba::VMDAnimation> m_vmdAnim;
    float m_maxFrame = 0.0f; // max key time from GetMaxKeyTime(), in VMD frames

    // Physics timestep tracking (Task 3.2).
    // Reset to 0 on model/motion (re)load so first frame delta is 0, not the
    // entire time since app start (which would explode the Bullet simulation).
    double m_lastElapsed = 0.0;

    // Set by resetFrameClock() (called via JNI from the render thread on resume).
    // Consumed by renderFrame(): when true, sets m_lastElapsed = elapsedSeconds
    // so dt=0 for that frame, then clears the flag. Atomic to allow the call from
    // any thread safely, though in practice only the render thread calls it.
    std::atomic<bool> m_resetFrameClock{false};

    // Placement / camera.
    int m_surfaceW = 1;
    int m_surfaceH = 1;
    float m_transX = 0.0f;
    float m_transY = 0.0f;
    float m_scale = 1.0f;
    float m_rotYDeg = 0.0f;
    // Extra offset applied only in landscape orientation (m_surfaceW > m_surfaceH).
    float m_landscapeOffsetX = 0.0f;
    float m_landscapeOffsetY = 0.0f;

    BackgroundQuad m_background;
};

} // namespace mmdwall

#endif // MMDWALL_MMD_RENDERER_H_
