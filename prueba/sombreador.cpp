// SPDX-FileCopyrightText: The LineageOS Project
// SPDX-License-Identifier: Apache-2.0

// Compara el sombreador de Preview.kt con applyLook() y revisa la orientacion de los cuadros, con OpenGL ES real.
// Uso: sombreador p.vert p.frag
#include "../jni/engine.h"
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>
static std::string read(const char* p) { std::ifstream f(p); std::stringstream s; s << f.rdbuf(); return s.str(); }
static GLuint sh(GLenum t, std::string s) {
    const char* c = s.c_str(); GLuint x = glCreateShader(t); glShaderSource(x, 1, &c, nullptr); glCompileShader(x);
    GLint ok; glGetShaderiv(x, GL_COMPILE_STATUS, &ok); if (!ok) { char b[2000]; glGetShaderInfoLog(x, 2000, nullptr, b); printf("MAL  compilar: %s\n", b); exit(1); } return x; }
int main(int, char** v) {
    auto gp = (PFNEGLGETPLATFORMDISPLAYEXTPROC)eglGetProcAddress("eglGetPlatformDisplayEXT");
    EGLDisplay d = gp(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, nullptr); eglInitialize(d, nullptr, nullptr); eglBindAPI(EGL_OPENGL_ES_API);
    EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, 0, EGL_NONE}, n; EGLConfig c; eglChooseConfig(d, ca, &c, 1, &n);
    EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE}; eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, eglCreateContext(d, c, nullptr, xa));
    printf("GL: %s\n", glGetString(GL_RENDERER));
    std::string f = read(v[2]); auto rep = [&](std::string a, std::string b) { auto i = f.find(a); if (i == std::string::npos) { printf("MAL falta %s\n", a.c_str()); exit(1); } f.replace(i, a.size(), b); };
    rep("#extension GL_OES_EGL_image_external_essl3 : require\n", ""); rep("samplerExternalOES", "sampler2D");
    GLuint p = glCreateProgram(); glAttachShader(p, sh(GL_VERTEX_SHADER, read(v[1]))); glAttachShader(p, sh(GL_FRAGMENT_SHADER, f)); glLinkProgram(p); glUseProgram(p);
    const int W = 320, H = 240; std::vector<uint32_t> img(W * H);
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) img[y * W + x] = 0xff000000u | uint32_t(x * 255 / W) | uint32_t(y * 255 / H) << 8 | uint32_t((x * 7 + y * 3) % 256) << 16;
    GLuint t[2], fb; glGenTextures(2, t); glBindTexture(GL_TEXTURE_2D, t[1]); glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, W, H); glGenFramebuffers(1, &fb); glBindFramebuffer(GL_FRAMEBUFFER, fb); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t[1], 0);
    glBindTexture(GL_TEXTURE_2D, t[0]); glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, W, H, 0, GL_RGBA, GL_UNSIGNED_BYTE, img.data()); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    // SurfaceTexture entrega y=1 arriba: su matriz tipica invierte la y de un buffer cuya fila 0 es la de arriba.
    float m[16] = {1,0,0,0, 0,-1,0,0, 0,0,1,0, 0,1,0,1};
    glUniformMatrix4fv(glGetUniformLocation(p, "st"), 1, GL_FALSE, m); glUniform1f(glGetUniformLocation(p, "crop"), 1); glUniform2f(glGetUniformLocation(p, "flip"), 1, -1); glViewport(0, 0, W, H);
    float L[7][6] = {{1,1,0,0,0,0},{1.3f,1.08f,0,0,0,0},{1.25f,1.05f,.5f,0,.35f,0},{1.05f,1,.8f,.05f,0,0},{.95f,1.03f,-.7f,0,0,0},{.85f,.95f,.3f,.25f,.4f,0},{1,1.15f,0,0,.2f,1}}; int bad = 0;
    for (auto& l : L) {
        glUniform1fv(glGetUniformLocation(p, "look"), 6, l); glDrawArrays(GL_TRIANGLE_STRIP, 0, 4); std::vector<uint32_t> o(W * H); glReadPixels(0, 0, W, H, GL_RGBA, GL_UNSIGNED_BYTE, o.data());
        auto e = img; engine::applyLook(e.data(), W, H, W, engine::Look{l[0], l[1], l[2], l[3], l[4], l[5]}); int worst = 0; double mean = 0;
        for (int i = 0; i < W * H; i++) for (int k = 0; k < 24; k += 8) { int q = std::abs(int(o[i] >> k & 255) - int(e[i] >> k & 255)); worst = std::max(worst, q); mean += q; }
        mean /= W * H * 3; bool ok = worst <= 4; bad += !ok; printf("%s estilo sat=%.2f: diferencia media %.2f, maxima %d de 255\n", ok ? "OK  " : "MAL ", l[0], mean, worst);
    }
    printf("fallas: %d (error GL %d)\n", bad, glGetError()); return bad;
}
