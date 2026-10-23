#include "BackgroundQuad.h"
#include "GlUtil.h"
#include <GLES2/gl2ext.h>   // GL_TEXTURE_EXTERNAL_OES
#include <cstring>          // std::memcpy

namespace mmdwall {

namespace {

// GLES 3.0 fullscreen quad shaders, ported from the Phase-1 Kotlin RenderThread.
// The base UVs run [0..1]; uUvScale/uUvOffset implement a center-crop ("cover")
// mapping so the background fills the surface without letterboxing.
const char* kVertSrc = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
uniform vec2 uUvScale;
uniform vec2 uUvOffset;
void main() {
    vUv = aUv * uUvScale + uUvOffset;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

const char* kFragSrc = R"(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 frag;
uniform sampler2D uTex;
void main() {
    frag = texture(uTex, vUv);
}
)";

// Video background shaders. The vertex shader applies the same center-crop
// scale/offset as the image path, then the SurfaceTexture transform matrix
// (which handles the decoder's crop/flip). The fragment shader samples an
// external OES texture (the MediaPlayer output).
//
// aUv is defined with v=0 at the top of the screen (see kQuad below), but
// SurfaceTexture.getTransformMatrix() expects input texture coordinates in
// the standard OpenGL convention (v=0 at the bottom) -- it's documented to
// operate "as though generated for GL_TEXTURE_2D with a default coordinate
// system, (0,0) at bottom-left, (1,1) at top-right". Flip v before handing
// off to uStMatrix, or the video renders upside down.
const char* kVideoVertSrc = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
uniform vec2 uUvScale;
uniform vec2 uUvOffset;
uniform mat4 uStMatrix;
void main() {
    vec2 cropped = aUv * uUvScale + uUvOffset;
    vec2 standard = vec2(cropped.x, 1.0 - cropped.y);
    vUv = (uStMatrix * vec4(standard, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

const char* kVideoFragSrc = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vUv;
out vec4 frag;
uniform samplerExternalOES uTex;
void main() {
    frag = texture(uTex, vUv);
}
)";

} // namespace

BackgroundQuad::~BackgroundQuad() {
    destroy();
}

bool BackgroundQuad::initGl() {
    m_program = BuildProgram(kVertSrc, kFragSrc);
    if (m_program == 0) {
        MMDWALL_LOGE("BackgroundQuad: failed to build shader program");
        return false;
    }
    m_uTexLoc = glGetUniformLocation(m_program, "uTex");
    m_uUvScaleLoc = glGetUniformLocation(m_program, "uUvScale");
    m_uUvOffsetLoc = glGetUniformLocation(m_program, "uUvOffset");

    // Interleaved [x, y, u, v] for a triangle-strip quad in clip space.
    //   TL(-1,+1, 0,0), TR(+1,+1, 1,0), BL(-1,-1, 0,1), BR(+1,-1, 1,1)
    static const float kQuad[] = {
        -1.0f,  1.0f, 0.0f, 0.0f,
         1.0f,  1.0f, 1.0f, 0.0f,
        -1.0f, -1.0f, 0.0f, 1.0f,
         1.0f, -1.0f, 1.0f, 1.0f,
    };

    glGenBuffers(1, &m_vbo);
    glGenVertexArrays(1, &m_vao);

    glBindVertexArray(m_vao);
    glBindBuffer(GL_ARRAY_BUFFER, m_vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kQuad), kQuad, GL_STATIC_DRAW);

    const GLsizei stride = 4 * sizeof(float);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, stride, reinterpret_cast<const void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, stride, reinterpret_cast<const void*>(2 * sizeof(float)));

    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    return true;
}

void BackgroundQuad::resize(int width, int height) {
    m_surfaceW = width;
    m_surfaceH = height;
}

bool BackgroundQuad::buildVideoProgram() {
    if (m_videoProgram != 0) return true;
    m_videoProgram = BuildProgram(kVideoVertSrc, kVideoFragSrc);
    if (m_videoProgram == 0) {
        MMDWALL_LOGE("BackgroundQuad: failed to build video (OES) shader program");
        return false;
    }
    m_vTexLoc = glGetUniformLocation(m_videoProgram, "uTex");
    m_vUvScaleLoc = glGetUniformLocation(m_videoProgram, "uUvScale");
    m_vUvOffsetLoc = glGetUniformLocation(m_videoProgram, "uUvOffset");
    m_vStMatrixLoc = glGetUniformLocation(m_videoProgram, "uStMatrix");
    return true;
}

GLuint BackgroundQuad::createVideoTexture() {
    if (!buildVideoProgram()) {
        return 0;
    }
    if (m_videoTexture == 0) {
        glGenTextures(1, &m_videoTexture);
    }
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_videoTexture);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    m_mode = Mode::Video;
    m_videoFrameReceived = false;
    MMDWALL_LOGI("BackgroundQuad: created external OES texture %u (video mode)", m_videoTexture);
    return m_videoTexture;
}

void BackgroundQuad::setVideoSize(int width, int height) {
    if (width > 0 && height > 0) {
        m_imageW = width;
        m_imageH = height;
    }
}

void BackgroundQuad::setVideoMatrix(const float m16[16]) {
    std::memcpy(m_stMatrix, m16, sizeof(m_stMatrix));
    m_videoFrameReceived = true;
}

bool BackgroundQuad::setBackgroundFromPixels(const uint8_t* rgba, int width, int height) {
    if (rgba == nullptr || width <= 0 || height <= 0) {
        MMDWALL_LOGW("BackgroundQuad::setBackgroundFromPixels: invalid input");
        return false;
    }
    m_mode = Mode::Image;
    if (m_texture == 0) {
        glGenTextures(1, &m_texture);
    }
    glBindTexture(GL_TEXTURE_2D, m_texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0,
                 GL_RGBA, GL_UNSIGNED_BYTE, rgba);
    glBindTexture(GL_TEXTURE_2D, 0);
    m_imageW = width;
    m_imageH = height;
    MMDWALL_LOGI("BackgroundQuad: uploaded texture %dx%d", width, height);
    return true;
}

void BackgroundQuad::draw() {
    const bool video = (m_mode == Mode::Video && m_videoProgram != 0 && m_videoTexture != 0 && m_videoFrameReceived);
    const bool image = (m_mode == Mode::Image && m_program != 0 && m_texture != 0);
    if (!video && !image) {
        return;
    }

    glDisable(GL_DEPTH_TEST);
    // The fullscreen quad's triangle-strip winding is back-facing under the
    // default GL_CCW front face. MmdRenderer enables GL_CULL_FACE (for the model),
    // so without disabling it here the background quad is culled entirely.
    glDisable(GL_CULL_FACE);

    // Center-crop ("cover") mapping, shared by both modes.
    float scaleX = 1.0f, scaleY = 1.0f;
    if (m_imageW > 0 && m_imageH > 0 && m_surfaceW > 0 && m_surfaceH > 0) {
        float imgAspect = static_cast<float>(m_imageW) / static_cast<float>(m_imageH);
        float surfAspect = static_cast<float>(m_surfaceW) / static_cast<float>(m_surfaceH);
        if (imgAspect > surfAspect) {
            scaleX = surfAspect / imgAspect;
            scaleY = 1.0f;
        } else {
            scaleX = 1.0f;
            scaleY = imgAspect / surfAspect;
        }
    }
    float offsetX = (1.0f - scaleX) * 0.5f;
    float offsetY = (1.0f - scaleY) * 0.5f;

    glActiveTexture(GL_TEXTURE0);
    if (video) {
        glUseProgram(m_videoProgram);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_videoTexture);
        if (m_vTexLoc >= 0) glUniform1i(m_vTexLoc, 0);
        if (m_vStMatrixLoc >= 0) glUniformMatrix4fv(m_vStMatrixLoc, 1, GL_FALSE, m_stMatrix);
        if (m_vUvScaleLoc >= 0) glUniform2f(m_vUvScaleLoc, scaleX, scaleY);
        if (m_vUvOffsetLoc >= 0) glUniform2f(m_vUvOffsetLoc, offsetX, offsetY);
    } else {
        glUseProgram(m_program);
        glBindTexture(GL_TEXTURE_2D, m_texture);
        if (m_uTexLoc >= 0) glUniform1i(m_uTexLoc, 0);
        if (m_uUvScaleLoc >= 0) glUniform2f(m_uUvScaleLoc, scaleX, scaleY);
        if (m_uUvOffsetLoc >= 0) glUniform2f(m_uUvOffsetLoc, offsetX, offsetY);
    }

    glBindVertexArray(m_vao);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glBindVertexArray(0);
    glUseProgram(0);
}

void BackgroundQuad::destroy() {
    if (m_texture != 0) { glDeleteTextures(1, &m_texture); m_texture = 0; }
    if (m_videoTexture != 0) { glDeleteTextures(1, &m_videoTexture); m_videoTexture = 0; }
    if (m_vao != 0) { glDeleteVertexArrays(1, &m_vao); m_vao = 0; }
    if (m_vbo != 0) { glDeleteBuffers(1, &m_vbo); m_vbo = 0; }
    if (m_program != 0) { glDeleteProgram(m_program); m_program = 0; }
    if (m_videoProgram != 0) { glDeleteProgram(m_videoProgram); m_videoProgram = 0; }
}

} // namespace mmdwall
