package lineage.rango.artfeed;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.view.Surface;

/**
 * The "Sky" wallpaper (build 30): watercolour Mist — user picked the Mist layout, then asked for
 * colours that mix like watercolour, edges between wet-on-wet and dried washes, paper grain, live.
 * Pass 1 (half resolution, sRGB texture): five washes in one wet field; their pigments mix in log
 * space (stay saturated, overlaps deepen like glazes); feathered edge with a pooled rim in places;
 * uneven wash; premultiplied output (no white fringes when scaled). Paper: a full-resolution
 * texture drawn once. Pass 2: pigment settles in the paper's tooth (granulation), paper texture
 * everywhere, dithering. Prototype: ~/phone/rango/wallpaper-proto/v3/wc.py + wet.py.
 */
final class SmokeGl {
    /** what the mood decides: the five glows' colours (linear RGB) and strengths, aurora, brightness */
    static final class Look {
        final float[] col = new float[15], alpha = new float[5], aur1 = new float[3], aur2 = new float[3];
        float aurora, bright = 1;

        /** colours: hex per glow; alpha: how strongly each glow covers the background */
        static Look of(String[] colours, float[] alpha, String au1, String au2, float aurora, float bright) {
            Look l = new Look();
            for (int i = 0; i < 5; i++) { lin(colours[i], l.col, 3 * i); l.alpha[i] = alpha[i]; }
            lin(au1, l.aur1, 0);
            lin(au2, l.aur2, 0);
            l.aurora = aurora;
            l.bright = bright;
            return l;
        }

        /** this → to, by t (moods cross-fade instead of jumping at sunset) */
        Look toward(Look to, float t) {
            Look l = new Look();
            for (int i = 0; i < 15; i++) l.col[i] = col[i] + (to.col[i] - col[i]) * t;
            for (int i = 0; i < 5; i++) l.alpha[i] = alpha[i] + (to.alpha[i] - alpha[i]) * t;
            for (int i = 0; i < 3; i++) { l.aur1[i] = aur1[i] + (to.aur1[i] - aur1[i]) * t; l.aur2[i] = aur2[i] + (to.aur2[i] - aur2[i]) * t; }
            l.aurora = aurora + (to.aurora - aurora) * t;
            l.bright = bright + (to.bright - bright) * t;
            return l;
        }

        private static void lin(String hex, float[] out, int at) {
            int c = Integer.parseInt(hex.substring(1), 16);
            for (int k = 0; k < 3; k++) {
                double v = ((c >> (16 - 8 * k)) & 255) / 255.0;
                out[at + k] = (float) (v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4));
            }
        }
    }

    private static final String VS = "#version 300 es\n"
            + "void main(){ vec2 p = vec2(float((gl_VertexID<<1)&2), float(gl_VertexID&2));"
            + " gl_Position = vec4(p*2.0-1.0, 0.0, 1.0); }\n";   // one triangle over the screen

    // pass 1, "paint" (half resolution): the washes' mixed pigment colour, premultiplied by density
    private static final String SMOKE = "#version 300 es\n"
            + "precision highp float; precision highp int;\n"
            + "uniform vec2 uRes, uScreen; uniform float uT, uOff, uAur;\n"
            + "uniform vec3 uCol[5]; uniform float uAlpha[5]; uniform vec3 uAur1, uAur2;\n"
            + "out vec4 o;\n"
            + "uint h(uvec2 v){ v = v*1664525u + 1013904223u; v.x += v.y*1664525u; v.y += v.x*1664525u;"
            + " v ^= v>>16u; v.x += v.y*1664525u; v.y += v.x*1664525u; v ^= v>>16u; return v.x ^ v.y; }\n"
            + "vec2 g(ivec2 i){ float a = float(h(uvec2(i))) * 1.4629180792671596e-9; return vec2(cos(a), sin(a)); }\n"
            + "float n(vec2 p){ ivec2 i = ivec2(floor(p)); vec2 f = fract(p); vec2 u = f*f*f*(f*(f*6.0-15.0)+10.0);"
            + " float a = dot(g(i), f), b = dot(g(i+ivec2(1,0)), f-vec2(1,0)),"
            + " c = dot(g(i+ivec2(0,1)), f-vec2(0,1)), d = dot(g(i+ivec2(1,1)), f-vec2(1,1));"
            + " return mix(mix(a,b,u.x), mix(c,d,u.x), u.y); }\n"
            + "float fbm(vec2 p, int oct){ float s = 0.0, a = 0.5, fr = 1.0;"
            + " for (int i = 0; i < 4; i++){ if (i >= oct) break;"
            + " s += a*n(p*fr + vec2(float(i)*17.3, -float(i)*9.1)); a *= 0.5; fr *= 2.0; } return s; }\n"
            // wash layout (prototype A-mist): centre x/y (0..1), radius — same for every mood
            + "const vec3 GL[5] = vec3[5](vec3(0.10,0.82,0.60), vec3(0.95,0.62,0.55), vec3(0.55,0.98,0.45),"
            + " vec3(0.30,0.30,0.38), vec3(0.80,0.18,0.28));\n"
            + "void main(){\n"
            + " vec2 uv = gl_FragCoord.xy / uRes; float X = uv.x, Y = 1.0 - uv.y;\n"
            + " vec2 px = vec2(X, Y)*uScreen;\n"                                   // screen pixels
            + " float asp = uScreen.x / uScreen.y;\n"
            + " vec2 w = 0.12*vec2(fbm(vec2(X, Y)*1.4 + vec2(0.0, uT*0.10), 3), fbm(vec2(X, Y)*1.4 + vec2(5.2, 1.3 - uT*0.08), 3));\n"
            + " float S = 0.0, wsum = 0.0, glaze = 0.0, chroma = 0.0; vec3 logc = vec3(0.0);\n"
            + " const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);\n"
            + " for (int i = 0; i < 5; i++){\n"
            + "  float fi = float(i);\n"
            + "  vec2 ctr = GL[i].xy + 0.06*vec2(sin(uT*0.9 + fi*1.7), cos(uT*0.7 + fi*2.3)) + vec2(uOff*(0.5 + 0.2*fi), 0.0);\n"
            + "  vec2 d = vec2(X, Y) + w*(1.0 + 0.3*sin(fi*2.1)) - ctr;\n"
            + "  float r = GL[i].z*(1.0 + 0.06*sin(uT*0.5 + fi));\n"
            + "  float si = exp(-(d.x*d.x*asp*asp*2.0 + d.y*d.y)/(r*r*0.22)) * uAlpha[i] * 1.15;\n"
            + "  S += si; float wi = si*si; logc += wi*log(uCol[i] + 1e-4); wsum += wi;\n"
            + "  chroma += wi*length(uCol[i] - dot(uCol[i], LUM));\n"
            + "  glaze += max(si - 0.25, 0.0); }\n"
            + " if (uAur > 0.001) {\n"                                              // aurora (Kp ≥ 5): a wash band up high
            + "  float si = exp(-pow((Y - 0.16 - 0.06*fbm(vec2(X*2.0, uT*0.2), 2)) / 0.07, 2.0)) * 0.4 * uAur;\n"
            + "  vec3 ac = mix(uAur1, uAur2, X); S += si; float wi = si*si; logc += wi*log(ac + 1e-4); wsum += wi;\n"
            + "  chroma += wi*length(ac - dot(ac, LUM)); }\n"
            + " vec3 hue = exp(logc / max(wsum, 1e-6));\n"                         // pigment mix in log space…
            // …then give the mix the saturation of the paints it came from: no grey/brown mud
            + " float L = dot(hue, LUM); vec3 ch = hue - L;\n"
            + " hue = L + ch*min(2.5, (chroma/max(wsum, 1e-6)) / max(length(ch), 1e-4));\n"
            // edge: a gentle wobble, no fine fuzz (paint, not cloud)
            + " float f = S + 0.12*fbm(px/220.0 + vec2(0.0, uT*0.3), 3) + 0.018*fbm(px/70.0, 2);\n"
            + " float wash = smoothstep(0.27, 0.305, f);\n"                         // a defined painted edge
            + " float patchy = 0.6 + 0.4*smoothstep(0.05, 0.45, fbm(px/420.0 + vec2(9.0, uT*0.05), 2) + 0.2);\n"
            + " float rim = 0.38*exp(-pow((f - 0.292)/0.012, 2.0))*patchy;\n"      // pigment pooled along the whole edge
            + " float inner = 0.60 + 0.40*clamp(0.5 + 1.3*fbm(px/300.0 + vec2(uT*0.1, 0.0), 2), 0.0, 1.0);\n"
            + " float body = 0.58 + 0.25*clamp((S - 0.3)*1.2, 0.0, 1.0);\n"     // fuller wash: colour, not grey
            + " float dens = clamp(wash*inner*body + rim*clamp(wash, 0.3, 1.0), 0.0, 1.0);\n"
            + " float deep = 1.0 - 0.10*clamp(glaze - 0.35, 0.0, 1.0);\n"           // glazed overlaps deepen (a little)
            // thin wash keeps its colour instead of greying over the blue-grey background
            + " float Lh = dot(hue, LUM); hue = max(Lh + (hue - Lh)*(1.0 + 0.5*(1.0 - smoothstep(0.1, 0.5, dens))), 0.0);\n"
            + " o = vec4(hue*deep*dens, dens); }\n";

    // paper (full resolution, rendered once per size): fine tooth + faint fibres
    private static final String PAPER = "#version 300 es\n"
            + "precision highp float; precision highp int;\n"
            + "out vec4 o;\n"
            + "uint h(uvec2 v){ v = v*1664525u + 1013904223u; v.x += v.y*1664525u; v.y += v.x*1664525u;"
            + " v ^= v>>16u; v.x += v.y*1664525u; v.y += v.x*1664525u; v ^= v>>16u; return v.x ^ v.y; }\n"
            + "vec2 g(ivec2 i){ float a = float(h(uvec2(i))) * 1.4629180792671596e-9; return vec2(cos(a), sin(a)); }\n"
            + "float n(vec2 p){ ivec2 i = ivec2(floor(p)); vec2 f = fract(p); vec2 u = f*f*f*(f*(f*6.0-15.0)+10.0);"
            + " float a = dot(g(i), f), b = dot(g(i+ivec2(1,0)), f-vec2(1,0)),"
            + " c = dot(g(i+ivec2(0,1)), f-vec2(0,1)), d = dot(g(i+ivec2(1,1)), f-vec2(1,1));"
            + " return mix(mix(a,b,u.x), mix(c,d,u.x), u.y); }\n"
            + "float fbm(vec2 p, int oct){ float s = 0.0, a = 0.5, fr = 1.0;"
            + " for (int i = 0; i < 4; i++){ if (i >= oct) break;"
            + " s += a*n(p*fr + vec2(float(i)*17.3, -float(i)*9.1)); a *= 0.5; fr *= 2.0; } return s; }\n"
            + "void main(){ vec2 px = gl_FragCoord.xy;"
            + " float tooth = 0.5 + 0.5*fbm(px/3.0, 2), fibre = 0.5 + 0.5*fbm(vec2(px.x/40.0, px.y/6.0), 2);"
            + " o = vec4(clamp(0.65*tooth + 0.35*fibre, 0.0, 1.0), 0.0, 0.0, 1.0); }\n";

    // pass 2, compose (full resolution): pigment settles in the paper's tooth, paper shows everywhere
    private static final String BLIT = "#version 300 es\n"
            + "precision highp float;\n"
            + "uniform sampler2D uTex, uPaper; uniform vec2 uScreen; uniform float uBright; out vec4 o;\n"
            + "vec3 enc(vec3 l){ l = clamp(l, 0.0, 1.0); return mix(12.92*l, 1.055*pow(l, vec3(1.0/2.4)) - 0.055, step(0.0031308, l)); }\n"
            + "void main(){ vec2 uv = gl_FragCoord.xy / uScreen; float Y = 1.0 - uv.y;"
            + " vec4 t = texture(uTex, uv); float p = texture(uPaper, uv).r;"
            + " float gran = 0.78 + 0.44*p;"
            + " vec3 bg0 = vec3(0.0263, 0.0356, 0.0423), bg = mix(bg0, vec3(0.0168, 0.0232, 0.0273), 0.3*Y);"   // Everforest bg0 → bg_dim
            + " float d = clamp(t.a*gran, 0.0, 1.0);"
            + " vec3 c = bg*(1.0 - d*0.86) + t.rgb*gran*0.86;"
            + " c *= 0.95 + 0.08*p;"
            + " c = mix(bg0, c, uBright);"
            + " float dz = fract(52.9829189*fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));"
            + " o = vec4(enc(c) + (dz - 0.5)/255.0, 1.0); }\n";

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLSurface win = EGL14.EGL_NO_SURFACE;
    private int smoke, blit, paperProg, fbo, tex, paperFbo, paperTex, w, h, fw, fh;

    /** EGL on the wallpaper's / preview's surface; throws if the GPU path isn't available */
    SmokeGl(Surface surface) {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new IllegalStateException("eglInitialize");
        int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE};
        EGLConfig[] cfg = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, num, 0) || num[0] == 0) throw new IllegalStateException("no ES3 config");
        ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        if (ctx == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext");
        win = EGL14.eglCreateWindowSurface(dpy, cfg[0], surface, new int[] {EGL14.EGL_NONE}, 0);
        if (win == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("eglCreateWindowSurface");
        if (!EGL14.eglMakeCurrent(dpy, win, win, ctx)) throw new IllegalStateException("eglMakeCurrent");
        smoke = program(VS, SMOKE);
        blit = program(VS, BLIT);
        paperProg = program(VS, PAPER);
        int[] vao = new int[1];
        GLES30.glGenVertexArrays(1, vao, 0);
        GLES30.glBindVertexArray(vao[0]);
    }

    void resize(int width, int height) {
        w = width; h = height;
        fw = Math.max(64, w / 2); fh = Math.max(64, h / 2);   // half: feathered edges stay crisp enough
        int[] id = new int[1];
        if (tex != 0) { GLES30.glDeleteTextures(1, new int[] {tex}, 0); GLES30.glDeleteFramebuffers(1, new int[] {fbo}, 0); }
        GLES30.glGenTextures(1, id, 0); tex = id[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_SRGB8_ALPHA8, fw, fh);   // linear in, linear filtering out
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glGenFramebuffers(1, id, 0); fbo = id[0];
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0);
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("sRGB framebuffer incomplete");
        // paper: full resolution, drawn once (paper doesn't move)
        if (paperTex != 0) { GLES30.glDeleteTextures(1, new int[] {paperTex}, 0); GLES30.glDeleteFramebuffers(1, new int[] {paperFbo}, 0); }
        GLES30.glGenTextures(1, id, 0); paperTex = id[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, paperTex);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_R8, w, h);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
        GLES30.glGenFramebuffers(1, id, 0); paperFbo = id[0];
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, paperFbo);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, paperTex, 0);
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("paper framebuffer incomplete");
        GLES30.glViewport(0, 0, w, h);
        GLES30.glUseProgram(paperProg);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
    }

    /** one frame; t = smoke time (slow units), off = page-swipe stir */
    void draw(float t, float off, Look l) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
        GLES30.glViewport(0, 0, fw, fh);
        GLES30.glUseProgram(smoke);
        GLES30.glUniform2f(u(smoke, "uRes"), fw, fh);
        GLES30.glUniform2f(u(smoke, "uScreen"), w, h);
        GLES30.glUniform1f(u(smoke, "uT"), t);
        GLES30.glUniform1f(u(smoke, "uOff"), off);
        GLES30.glUniform3fv(u(smoke, "uCol"), 5, l.col, 0);
        GLES30.glUniform1fv(u(smoke, "uAlpha"), 5, l.alpha, 0);
        GLES30.glUniform3fv(u(smoke, "uAur1"), 1, l.aur1, 0);
        GLES30.glUniform3fv(u(smoke, "uAur2"), 1, l.aur2, 0);
        GLES30.glUniform1f(u(smoke, "uAur"), l.aurora);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, w, h);
        GLES30.glUseProgram(blit);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
        GLES30.glUniform1i(u(blit, "uTex"), 0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, paperTex);
        GLES30.glUniform1i(u(blit, "uPaper"), 1);
        GLES30.glUniform2f(u(blit, "uScreen"), w, h);
        GLES30.glUniform1f(u(blit, "uBright"), l.bright);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        if (readBack != null) {     // still export: the composed frame, before it's presented
            readBack.rewind();
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBack);
        }
        if (!EGL14.eglSwapBuffers(dpy, win)) throw new IllegalStateException("eglSwapBuffers 0x" + Integer.toHexString(EGL14.eglGetError()));
    }

    /** set (w*h*4 bytes, direct) to get the next frames' pixels — SkyPreviewActivity's still export */
    java.nio.ByteBuffer readBack;

    void release() {
        if (dpy == EGL14.EGL_NO_DISPLAY) return;
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (win != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, win);
        if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
        EGL14.eglTerminate(dpy);
        dpy = EGL14.EGL_NO_DISPLAY;
    }

    private static int u(int prog, String name) { return GLES30.glGetUniformLocation(prog, name); }

    private static int program(String vs, String fs) {
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs));
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs));
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("link: " + GLES30.glGetProgramInfoLog(p));
        return p;
    }

    private static int shader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader: " + GLES30.glGetShaderInfoLog(s));
        return s;
    }
}
