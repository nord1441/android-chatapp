//
// BackgroundQuad: a fullscreen textured quad rendered with GLES 3.0.
//
// Native C++ port of the Phase-1 Kotlin RenderThread background quad. It owns
// a shader program, a VBO + VAO for a triangle-strip quad, and a texture that
// is uploaded from raw RGBA pixels. draw() renders the quad with the depth
// test disabled so it always sits behind the 3D model.
//
// Pure C++/GLES; no JNI dependency. The caller is responsible for having a
// current GL context on the thread that calls these methods.
//
#ifndef MMDWALL_BACKGROUND_QUAD_H_
#define MMDWALL_BACKGROUND_QUAD_H_

#include <cstdint>
#include <GLES3/gl3.h>

namespace mmdwall {

class BackgroundQuad {
public:
    BackgroundQuad() = default;
    ~BackgroundQuad();

    BackgroundQuad(const BackgroundQuad&) = delete;
    BackgroundQuad& operator=(const BackgroundQuad&) = delete;

    // Compile shaders and create the quad VBO/VAO. Returns false on failure.
    // Must be called with a current GL context.
    bool initGl();

    // Record the current surface size so the cover-crop UV mapping is correct.
    void resize(int width, int height);

    // Upload an RGBA8 image (w*h*4 bytes) as the background texture. Returns
    // false on failure (e.g. null pixels). Replaces any previous texture.
    bool setBackgroundFromPixels(const uint8_t* rgba, int width, int height);

    // Draw the quad. Depth test is disabled for the duration of the draw.
    // No-op unless ready: IMAGE mode needs the image program + 2D texture;
    // VIDEO mode needs the video program + external texture + a received frame.
    void draw();

    // --- Video background (external OES texture) -------------------------------
    // Lazily build the external-OES shader, create a GL_TEXTURE_EXTERNAL_OES
    // texture, switch the quad to VIDEO mode, and return the texture id (0 on
    // failure). The caller wraps this id in a SurfaceTexture/Surface for MediaPlayer.
    GLuint createVideoTexture();

    // Provide the video frame size so the cover-crop UV mapping is correct.
    void setVideoSize(int width, int height);

    // Store the SurfaceTexture transform matrix (column-major, 16 floats),
    // applied to UVs each frame in VIDEO mode.
    void setVideoMatrix(const float m16[16]);

    // Free all GL resources. Safe to call multiple times.
    void destroy();

private:
    enum class Mode { Image, Video };

    bool buildVideoProgram();

    Mode m_mode = Mode::Image;

    unsigned int m_program = 0;
    unsigned int m_vbo = 0;
    unsigned int m_vao = 0;
    unsigned int m_texture = 0;

    int m_uTexLoc = -1;
    int m_uUvScaleLoc = -1;
    int m_uUvOffsetLoc = -1;

    // Video (external OES) program + texture.
    unsigned int m_videoProgram = 0;
    unsigned int m_videoTexture = 0;
    int m_vTexLoc = -1;
    int m_vUvScaleLoc = -1;
    int m_vUvOffsetLoc = -1;
    int m_vStMatrixLoc = -1;
    float m_stMatrix[16] = {
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 0.0f, 1.0f,
    };
    bool m_videoFrameReceived = false;

    int m_surfaceW = 0;
    int m_surfaceH = 0;
    int m_imageW = 0;
    int m_imageH = 0;
};

} // namespace mmdwall

#endif // MMDWALL_BACKGROUND_QUAD_H_
