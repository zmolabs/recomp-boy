#pragma once

#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/native_window.h>
#include <cstdint>
#include <string>

#include "recomp_scaling.h"

#define LIBRA_RUNTIME_OPENGL 1
#include "librashader.h"

namespace recomp {

/*
 * EGL 1.4 + OpenGL ES 3.0 presenter for 160x144 Game Boy frames.
 * - Supports all 4 RecompScalingMode values + Top/Center/Bottom crop anchor.
 * - Integrates librashader (liblibrashader.so via dlopen) for .slangp presets.
 * - Handles Integer Overscale via offscreen FBO at shader_w x shader_h + cropped blit.
 * - Resets GL sampler bindings after librashader passes to avoid state leakage.
 * - Falls back cleanly to a crisp GLES 3.0 nearest-neighbor shader on any error.
 */
class GlPresenter {
public:
    GlPresenter();
    ~GlPresenter();

    GlPresenter(const GlPresenter&) = delete;
    GlPresenter& operator=(const GlPresenter&) = delete;

    bool initSurface(ANativeWindow* window, int32_t width, int32_t height);
    void resize(int32_t width, int32_t height);
    void destroySurface();

    bool isReady() const { return egl_surface_ != EGL_NO_SURFACE && egl_context_ != EGL_NO_CONTEXT; }

    /* Set empty string to disable librashader and use built-in sharp nearest passthrough. */
    void setShaderPreset(const std::string& preset_path);
    std::string lastShaderError() const { return last_shader_error_; }

    static bool isLibrashaderLoaded();
    static std::string librashaderStatus();

    /* Present one 160x144 RGBA8888 frame and swap EGL buffers. */
    void presentFrame(const uint8_t* rgba8888,
                      uint64_t frame_count,
                      RecompScalingMode mode,
                      RecompCropAnchor anchor);

private:
    struct LibraApi {
        void* handle = nullptr;
        PFN_libra_instance_api_version instance_api_version = nullptr;
        PFN_libra_preset_create preset_create = nullptr;
        PFN_libra_preset_free preset_free = nullptr;
        PFN_libra_gl_filter_chain_create gl_filter_chain_create = nullptr;
        PFN_libra_gl_filter_chain_frame gl_filter_chain_frame = nullptr;
        PFN_libra_gl_filter_chain_free gl_filter_chain_free = nullptr;
        PFN_libra_error_write error_write = nullptr;
        PFN_libra_error_free_string error_free_string = nullptr;
        PFN_libra_error_free error_free = nullptr;
        size_t api_version = 0;
        std::string load_error;
        bool loaded = false;
    };

    bool initGlResources();
    void destroyGlResources();
    bool ensureShaderOutTexture(int32_t width, int32_t height);
    void destroyShaderOutTexture();

    static const LibraApi& libraApi();
    void applyPendingShaderPreset();
    void destroyFilterChain();
    std::string consumeLibraError(libra_error_t err);

    void drawTexturedQuad(GLuint texture,
                          int32_t dst_x, int32_t dst_y,
                          int32_t dst_w, int32_t dst_h,
                          bool flip_y);

    EGLDisplay egl_display_ = EGL_NO_DISPLAY;
    EGLContext egl_context_ = EGL_NO_CONTEXT;
    EGLSurface egl_surface_ = EGL_NO_SURFACE;
    EGLConfig egl_config_ = nullptr;

    int32_t surface_w_ = 0;
    int32_t surface_h_ = 0;
    GLint max_tex_size_ = 4096;

    GLuint src_tex_ = 0;
    GLuint passthrough_prog_ = 0;
    GLuint quad_vao_ = 0;
    GLint u_tex_loc_ = -1;
    GLint u_flip_y_loc_ = -1;

    /* Output texture rendered into by librashader (librashader binds its own FBO to this texture) */
    GLuint shader_out_tex_ = 0;
    int32_t shader_out_w_ = 0;
    int32_t shader_out_h_ = 0;

    libra_gl_filter_chain_t filter_chain_ = nullptr;
    std::string active_preset_path_;
    std::string pending_preset_path_;
    bool preset_dirty_ = false;
    std::string last_shader_error_;
};

} // namespace recomp
