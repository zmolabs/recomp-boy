#include "gl_presenter.h"

#include <algorithm>
#include <android/log.h>
#include <dlfcn.h>

#define LOG_TAG "RecompGL"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace recomp {

namespace {

const char* kQuadVertexShader = R"(#version 300 es
precision highp float;
uniform int uFlipY;
out vec2 vUv;
void main() {
    const vec2 pos[4] = vec2[4](
        vec2(-1.0, -1.0),
        vec2( 1.0, -1.0),
        vec2(-1.0,  1.0),
        vec2( 1.0,  1.0)
    );
    const vec2 uv[4] = vec2[4](
        vec2(0.0, 1.0),
        vec2(1.0, 1.0),
        vec2(0.0, 0.0),
        vec2(1.0, 0.0)
    );
    gl_Position = vec4(pos[gl_VertexID], 0.0, 1.0);
    vec2 t = uv[gl_VertexID];
    vUv = (uFlipY != 0) ? vec2(t.x, 1.0 - t.y) : t;
}
)";

const char* kQuadFragmentShader = R"(#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uTex, vUv).rgb, 1.0);
}
)";

GLuint compileShader(GLenum type, const char* src) {
    GLuint sh = glCreateShader(type);
    glShaderSource(sh, 1, &src, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(sh, sizeof(log), nullptr, log);
        LOGE("Shader compile failed: %s", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

const void* eglProcLoader(const char* name) {
    return reinterpret_cast<const void*>(eglGetProcAddress(name));
}

} // namespace

GlPresenter::GlPresenter() {
    (void)libraApi();
}

GlPresenter::~GlPresenter() {
    destroySurface();
    /* Never dlclose liblibrashader.so: Rust runtime registers pthread TLS keys
     * whose destructors run on thread exit after ~GlPresenter(). */
}

const GlPresenter::LibraApi& GlPresenter::libraApi() {
    static const LibraApi api = []() {
        LibraApi out {};
        void* h = dlopen("liblibrashader.so", RTLD_NOW | RTLD_NODELETE);
        if (!h) {
            h = dlopen("librashader.so", RTLD_NOW | RTLD_NODELETE);
        }
        if (!h) {
            const char* err = dlerror();
            out.load_error = err ? err : "liblibrashader.so not found";
            LOGW("liblibrashader.so unavailable (%s) - using sharp nearest passthrough only",
                 out.load_error.c_str());
            return out;
        }

        auto loadSym = [h](const char* name) -> void* { return dlsym(h, name); };
        out.instance_api_version =
            reinterpret_cast<PFN_libra_instance_api_version>(loadSym("libra_instance_api_version"));
        out.preset_create =
            reinterpret_cast<PFN_libra_preset_create>(loadSym("libra_preset_create"));
        out.preset_free =
            reinterpret_cast<PFN_libra_preset_free>(loadSym("libra_preset_free"));
        out.gl_filter_chain_create =
            reinterpret_cast<PFN_libra_gl_filter_chain_create>(loadSym("libra_gl_filter_chain_create"));
        out.gl_filter_chain_frame =
            reinterpret_cast<PFN_libra_gl_filter_chain_frame>(loadSym("libra_gl_filter_chain_frame"));
        out.gl_filter_chain_free =
            reinterpret_cast<PFN_libra_gl_filter_chain_free>(loadSym("libra_gl_filter_chain_free"));
        out.error_write =
            reinterpret_cast<PFN_libra_error_write>(loadSym("libra_error_write"));
        out.error_free_string =
            reinterpret_cast<PFN_libra_error_free_string>(loadSym("libra_error_free_string"));
        out.error_free =
            reinterpret_cast<PFN_libra_error_free>(loadSym("libra_error_free"));

        if (out.preset_create && out.preset_free &&
            out.gl_filter_chain_create && out.gl_filter_chain_frame &&
            out.gl_filter_chain_free && out.error_free) {
            out.handle = h;
            out.api_version = out.instance_api_version ? out.instance_api_version() : 1u;
            out.loaded = true;
            LOGI("Loaded liblibrashader.so (API v%zu)", out.api_version);
        } else {
            out.load_error = "liblibrashader.so missing required GL symbols";
            LOGE("%s", out.load_error.c_str());
        }
        return out;
    }();
    return api;
}

bool GlPresenter::isLibrashaderLoaded() {
    return libraApi().loaded;
}

std::string GlPresenter::librashaderStatus() {
    const LibraApi& api = libraApi();
    if (api.loaded) {
        return "librashader runtime active (API v" + std::to_string(api.api_version) + ")";
    }
    if (!api.load_error.empty()) {
        return "librashader unavailable (" + api.load_error + ") — Sharp Nearest only";
    }
    return "librashader unavailable — Sharp Nearest only";
}

std::string GlPresenter::consumeLibraError(libra_error_t err) {
    if (!err) return "";
    const LibraApi& libra = libraApi();
    std::string msg = "librashader error";
    if (libra.error_write) {
        char* raw = nullptr;
        if (libra.error_write(err, &raw) == 0 && raw) {
            msg = raw;
            if (libra.error_free_string) {
                libra.error_free_string(&raw);
            }
        }
    }
    if (libra.error_free) {
        libra.error_free(&err);
    }
    return msg;
}

bool GlPresenter::initSurface(ANativeWindow* window, int32_t width, int32_t height) {
    destroySurface();
    if (!window) return false;

    egl_display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (egl_display_ == EGL_NO_DISPLAY) {
        LOGE("eglGetDisplay failed");
        return false;
    }

    EGLint major = 0, minor = 0;
    if (!eglInitialize(egl_display_, &major, &minor)) {
        LOGE("eglInitialize failed");
        egl_display_ = EGL_NO_DISPLAY;
        return false;
    }

    const EGLint config_attribs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };

    EGLint num_configs = 0;
    if (!eglChooseConfig(egl_display_, config_attribs, &egl_config_, 1, &num_configs) ||
        num_configs < 1) {
        LOGE("eglChooseConfig(GLES3) failed");
        destroySurface();
        return false;
    }

    const EGLint ctx_attribs[] = {
        EGL_CONTEXT_CLIENT_VERSION, 3,
        EGL_NONE
    };
    egl_context_ = eglCreateContext(egl_display_, egl_config_, EGL_NO_CONTEXT, ctx_attribs);
    if (egl_context_ == EGL_NO_CONTEXT) {
        LOGE("eglCreateContext(GLES3) failed");
        destroySurface();
        return false;
    }

    egl_surface_ = eglCreateWindowSurface(egl_display_, egl_config_, window, nullptr);
    if (egl_surface_ == EGL_NO_SURFACE) {
        LOGE("eglCreateWindowSurface failed");
        destroySurface();
        return false;
    }

    if (!eglMakeCurrent(egl_display_, egl_surface_, egl_surface_, egl_context_)) {
        LOGE("eglMakeCurrent failed");
        destroySurface();
        return false;
    }

    /* Disable EGL swap-interval throttling so emulationLoop() paces frames at the
     * exact Game Boy 59.7275 Hz clock regardless of display refresh rate (60/90/120 Hz).
     * SurfaceFlinger still composites latched buffers cleanly on vsync (no tearing). */
    eglSwapInterval(egl_display_, 0);

    EGLint sw = width, sh = height;
    eglQuerySurface(egl_display_, egl_surface_, EGL_WIDTH, &sw);
    eglQuerySurface(egl_display_, egl_surface_, EGL_HEIGHT, &sh);
    surface_w_ = sw > 0 ? sw : width;
    surface_h_ = sh > 0 ? sh : height;

    if (!initGlResources()) {
        destroySurface();
        return false;
    }

    /* Re-apply active shader preset on new GL context */
    if (!active_preset_path_.empty() && pending_preset_path_.empty()) {
        pending_preset_path_ = active_preset_path_;
    }
    preset_dirty_ = true;

    LOGI("EGL/GLES3 ready (%dx%d, GL=%s)",
         surface_w_, surface_h_,
         reinterpret_cast<const char*>(glGetString(GL_VERSION)));
    return true;
}

void GlPresenter::resize(int32_t width, int32_t height) {
    if (width > 0 && height > 0) {
        surface_w_ = width;
        surface_h_ = height;
    }
}

void GlPresenter::destroySurface() {
    if (egl_display_ != EGL_NO_DISPLAY && egl_context_ != EGL_NO_CONTEXT) {
        eglMakeCurrent(egl_display_, egl_surface_, egl_surface_, egl_context_);
        destroyFilterChain();
        destroyShaderOutTexture();
        destroyGlResources();
        eglMakeCurrent(egl_display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    if (egl_surface_ != EGL_NO_SURFACE) {
        eglDestroySurface(egl_display_, egl_surface_);
        egl_surface_ = EGL_NO_SURFACE;
    }
    if (egl_context_ != EGL_NO_CONTEXT) {
        eglDestroyContext(egl_display_, egl_context_);
        egl_context_ = EGL_NO_CONTEXT;
    }
    if (egl_display_ != EGL_NO_DISPLAY) {
        eglTerminate(egl_display_);
        egl_display_ = EGL_NO_DISPLAY;
    }
}

bool GlPresenter::initGlResources() {
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, &max_tex_size_);
    if (max_tex_size_ < 1024) max_tex_size_ = 1024;

    GLuint vs = compileShader(GL_VERTEX_SHADER, kQuadVertexShader);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, kQuadFragmentShader);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return false;
    }

    passthrough_prog_ = glCreateProgram();
    glAttachShader(passthrough_prog_, vs);
    glAttachShader(passthrough_prog_, fs);
    glLinkProgram(passthrough_prog_);
    glDeleteShader(vs);
    glDeleteShader(fs);

    GLint linked = 0;
    glGetProgramiv(passthrough_prog_, GL_LINK_STATUS, &linked);
    if (!linked) {
        char log[512];
        glGetProgramInfoLog(passthrough_prog_, sizeof(log), nullptr, log);
        LOGE("Passthrough program link failed: %s", log);
        glDeleteProgram(passthrough_prog_);
        passthrough_prog_ = 0;
        return false;
    }

    u_tex_loc_ = glGetUniformLocation(passthrough_prog_, "uTex");
    u_flip_y_loc_ = glGetUniformLocation(passthrough_prog_, "uFlipY");

    glGenVertexArrays(1, &quad_vao_);

    glGenTextures(1, &src_tex_);
    glBindTexture(GL_TEXTURE_2D, src_tex_);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, RECOMP_GB_WIDTH, RECOMP_GB_HEIGHT);
    glBindTexture(GL_TEXTURE_2D, 0);
    return true;
}

void GlPresenter::destroyGlResources() {
    if (src_tex_) {
        glDeleteTextures(1, &src_tex_);
        src_tex_ = 0;
    }
    if (quad_vao_) {
        glDeleteVertexArrays(1, &quad_vao_);
        quad_vao_ = 0;
    }
    if (passthrough_prog_) {
        glDeleteProgram(passthrough_prog_);
        passthrough_prog_ = 0;
    }
}

bool GlPresenter::ensureShaderOutTexture(int32_t width, int32_t height) {
    width = std::clamp(width, 1, static_cast<int32_t>(max_tex_size_));
    height = std::clamp(height, 1, static_cast<int32_t>(max_tex_size_));

    if (shader_out_tex_ && shader_out_w_ == width && shader_out_h_ == height) {
        return true;
    }
    destroyShaderOutTexture();

    glGenTextures(1, &shader_out_tex_);
    glBindTexture(GL_TEXTURE_2D, shader_out_tex_);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, width, height);
    glBindTexture(GL_TEXTURE_2D, 0);

    shader_out_w_ = width;
    shader_out_h_ = height;
    return shader_out_tex_ != 0;
}

void GlPresenter::destroyShaderOutTexture() {
    if (shader_out_tex_) {
        glDeleteTextures(1, &shader_out_tex_);
        shader_out_tex_ = 0;
    }
    shader_out_w_ = 0;
    shader_out_h_ = 0;
}

void GlPresenter::setShaderPreset(const std::string& preset_path) {
    pending_preset_path_ = preset_path;
    preset_dirty_ = true;
}

void GlPresenter::destroyFilterChain() {
    const LibraApi& libra = libraApi();
    if (filter_chain_ && libra.loaded && libra.gl_filter_chain_free) {
        libra_error_t err = libra.gl_filter_chain_free(&filter_chain_);
        if (err) {
            (void)consumeLibraError(err);
        }
        filter_chain_ = nullptr;
    }
}

void GlPresenter::applyPendingShaderPreset() {
    preset_dirty_ = false;
    destroyFilterChain();
    active_preset_path_ = pending_preset_path_;
    last_shader_error_.clear();

    if (active_preset_path_.empty()) {
        LOGI("Shader preset: None (Sharp Nearest)");
        return;
    }
    const LibraApi& libra = libraApi();
    if (!libra.loaded) {
        last_shader_error_ = "librashader runtime library not loaded";
        LOGW("%s", last_shader_error_.c_str());
        return;
    }

    libra_shader_preset_t preset = nullptr;
    libra_error_t err = libra.preset_create(active_preset_path_.c_str(), &preset);
    if (err || !preset) {
        last_shader_error_ = consumeLibraError(err);
        LOGE("Failed to load preset '%s': %s",
             active_preset_path_.c_str(), last_shader_error_.c_str());
        return;
    }

    filter_chain_gl_opt_t opts {};
    opts.version = LIBRASHADER_CURRENT_VERSION;
    opts.glsl_version = 0; /* Auto-detect GLES 3.0+ (Glsl300Es) */
    opts.use_dsa = false;  /* GLES 3.0 has no GL 4.5 DSA */
    opts.force_no_mipmaps = false;
    opts.disable_cache = false;

    err = libra.gl_filter_chain_create(&preset, &eglProcLoader, &opts, &filter_chain_);
    if (preset) {
        libra_error_t ferr = libra.preset_free(&preset);
        if (ferr) (void)consumeLibraError(ferr);
    }

    if (err || !filter_chain_) {
        last_shader_error_ = consumeLibraError(err);
        LOGE("Failed to compile GL filter chain '%s': %s",
             active_preset_path_.c_str(), last_shader_error_.c_str());
        filter_chain_ = nullptr;
        return;
    }

    LOGI("Compiled librashader preset: %s", active_preset_path_.c_str());
}

void GlPresenter::drawTexturedQuad(GLuint texture,
                                   int32_t dst_x, int32_t dst_y,
                                   int32_t dst_w, int32_t dst_h,
                                   bool flip_y) {
    /* Convert top-left screen coordinates (dst_x, dst_y) to OpenGL bottom-left coordinates */
    const int32_t gl_x = dst_x;
    const int32_t gl_y = surface_h_ - (dst_y + dst_h);

    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glEnable(GL_SCISSOR_TEST);
    glScissor(0, 0, surface_w_, surface_h_);
    glViewport(gl_x, gl_y, dst_w, dst_h);

    glDisable(GL_DEPTH_TEST);
    glDisable(GL_BLEND);
    glUseProgram(passthrough_prog_);
    glActiveTexture(GL_TEXTURE0);
    glBindSampler(0, 0);
    glBindTexture(GL_TEXTURE_2D, texture);
    glUniform1i(u_tex_loc_, 0);
    glUniform1i(u_flip_y_loc_, flip_y ? 1 : 0);

    glBindVertexArray(quad_vao_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glDisable(GL_SCISSOR_TEST);
}

void GlPresenter::presentFrame(const uint8_t* rgba8888,
                               uint64_t frame_count,
                               RecompScalingMode mode,
                               RecompCropAnchor anchor) {
    if (!isReady() || !rgba8888 || surface_w_ <= 0 || surface_h_ <= 0) {
        return;
    }

    if (preset_dirty_) {
        applyPendingShaderPreset();
    }

    /* Upload 160x144 packed RGBA8888 source texture */
    glBindTexture(GL_TEXTURE_2D, src_tex_);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0,
                    RECOMP_GB_WIDTH, RECOMP_GB_HEIGHT,
                    GL_RGBA, GL_UNSIGNED_BYTE, rgba8888);
    glBindTexture(GL_TEXTURE_2D, 0);

    const RecompViewport vp = recomp_compute_viewport(surface_w_, surface_h_, mode, anchor);
    if (vp.dst_w <= 0 || vp.dst_h <= 0) {
        return;
    }

    /* Clear letterbox / pillarbox margins to pure black */
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDisable(GL_SCISSOR_TEST);
    glViewport(0, 0, surface_w_, surface_h_);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    bool rendered_with_libra = false;
    const LibraApi& libra = libraApi();
    if (filter_chain_ && libra.loaded && libra.gl_filter_chain_frame &&
        ensureShaderOutTexture(vp.shader_w, vp.shader_h)) {
        libra_image_gl_t src_img {};
        src_img.handle = src_tex_;
        src_img.format = GL_RGBA8;
        src_img.width = RECOMP_GB_WIDTH;
        src_img.height = RECOMP_GB_HEIGHT;

        /* librashader attaches out.handle (a GL_TEXTURE_2D) to its own internal FBO */
        libra_image_gl_t out_tex {};
        out_tex.handle = shader_out_tex_;
        out_tex.format = GL_RGBA8;
        out_tex.width = static_cast<uint32_t>(shader_out_w_);
        out_tex.height = static_cast<uint32_t>(shader_out_h_);

        libra_viewport_t lvp {};
        lvp.x = 0.0f;
        lvp.y = 0.0f;
        lvp.width = static_cast<uint32_t>(shader_out_w_);
        lvp.height = static_cast<uint32_t>(shader_out_h_);

        frame_gl_opt_t fopt {};
        fopt.version = libra.instance_api_version ? libra.instance_api_version() : LIBRASHADER_CURRENT_VERSION;
        fopt.clear_history = (frame_count <= 1);
        fopt.frame_direction = 1;
        fopt.rotation = 0;
        fopt.total_subframes = 1;
        fopt.current_subframe = 1;
        fopt.aspect_ratio = static_cast<float>(RECOMP_GB_WIDTH) / static_cast<float>(RECOMP_GB_HEIGHT);

        libra_error_t err = libra.gl_filter_chain_frame(
            &filter_chain_, static_cast<size_t>(frame_count),
            src_img, out_tex, &lvp, nullptr, &fopt);

        /* Reset sampler units so librashader sampler objects do not leak onto host draws */
        for (GLuint unit = 0; unit < 8; ++unit) {
            glBindSampler(unit, 0);
        }

        if (!err) {
            /* Blit shader output texture to default FBO at exact (dst_x, dst_y, dst_w, dst_h).
             * Handles Aspect, Integer Underscale, Integer Overscale (cropped), and Stretch uniformly! */
            drawTexturedQuad(shader_out_tex_, vp.dst_x, vp.dst_y, vp.dst_w, vp.dst_h, false);
            rendered_with_libra = true;
        } else {
            last_shader_error_ = consumeLibraError(err);
            LOGE("librashader frame failed: %s", last_shader_error_.c_str());
            destroyFilterChain();
        }
    }

    if (!rendered_with_libra) {
        drawTexturedQuad(src_tex_, vp.dst_x, vp.dst_y, vp.dst_w, vp.dst_h, false);
    }

    eglSwapBuffers(egl_display_, egl_surface_);
}

} // namespace recomp
