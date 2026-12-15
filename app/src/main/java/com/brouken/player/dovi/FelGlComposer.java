package com.brouken.player.dovi;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Locale;

/**
 * Rebuilds Dolby Vision profile 7 FEL pictures on the GPU.
 *
 * <p>The base layer and the enhancement layer are decoded by two HEVC decoders into two
 * {@link SurfaceTexture}s. Their raw YUV code values are read with the {@code EXT_YUV_target}
 * extension (no RGB conversion), the RPU mapping and the enhancement layer residual are applied as
 * described in {@link FelComposerParams}, and the result is written as a P010 picture (10-bit
 * Y plane + interleaved CbCr plane, values in the upper 10 bits of each 16-bit sample) into two
 * RGBA8 render targets whose bytes are exactly the P010 layout. They are then read back, or, when
 * the composer draws into an encoder input surface, converted to 10-bit RGB on that surface.
 *
 * <p>A third surface lets a decoder show a picture of the encoded result, to compare it with the
 * composed one at a few points.
 *
 * <p>All methods must be called on the thread that created the composer.
 */
@RequiresApi(29)
public final class FelGlComposer {

    /** Receives the P010 planes of a composed picture (rows top to bottom, no padding). */
    public interface PlaneSink {
        void write(ByteBuffer yPlane, int yRowBytes, ByteBuffer uvPlane, int uvRowBytes) throws Exception;
    }

    /** Number of points of {@link #probe}. */
    static final int PROBES = 64;

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int EGL_GL_COLORSPACE_KHR = 0x309D;
    private static final int EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340;

    private static final String VERTEX_SHADER = "#version 300 es\n"
            + "void main() {\n"
            + "  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
            + "  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n"
            + "}\n";

    private static final String COMMON = "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "#extension GL_EXT_YUV_target : require\n"
            + "precision highp float;\n"
            + "precision highp int;\n"
            + "uniform highp __samplerExternal2DY2YEXT uBl;\n"
            + "uniform highp __samplerExternal2DY2YEXT uEl;\n"
            + "uniform highp sampler2D uParams;\n"
            + "uniform mat4 uBlMatrix;\n"
            + "uniform mat4 uElMatrix;\n"
            // crop width, crop height, shrink x, shrink y (texels taken off each side by SurfaceTexture)
            + "uniform vec4 uBlGeom;\n"
            + "uniform vec4 uElGeom;\n"
            + "uniform float uScale;\n"
            // Texture coordinate of the centre of pixel p (y = 0 is the top row).
            + "vec2 texCoord(mat4 m, vec4 g, vec2 p) {\n"
            + "  float u = (p.x + 0.5 - g.z) / (g.x - 2.0 * g.z);\n"
            + "  float v = (g.y - p.y - 0.5 - g.w) / (g.y - 2.0 * g.w);\n"
            + "  return (m * vec4(u, v, 0.0, 1.0)).xy;\n"
            + "}\n"
            + "float toCode(float s) { return floor(s * uScale + 0.5); }\n"
            + "float blLuma(ivec2 p) {\n"
            + "  p = clamp(p, ivec2(0), ivec2(int(uBlGeom.x) - 1, int(uBlGeom.y) - 1));\n"
            + "  return toCode(texture(uBl, texCoord(uBlMatrix, uBlGeom, vec2(p))).x);\n"
            + "}\n"
            // Chroma sample c, read at the centre of its 2x2 luma block.
            + "vec2 blChroma(ivec2 c) {\n"
            + "  c = clamp(c, ivec2(0), ivec2(int(uBlGeom.x) / 2 - 1, int(uBlGeom.y) / 2 - 1));\n"
            + "  vec3 s = texture(uBl, texCoord(uBlMatrix, uBlGeom, vec2(c * 2) + 0.5)).xyz;\n"
            + "  return vec2(toCode(s.y), toCode(s.z));\n"
            + "}\n"
            + "float elLuma(ivec2 p) {\n"
            + "  p = clamp(p, ivec2(0), ivec2(int(uElGeom.x) - 1, int(uElGeom.y) - 1));\n"
            + "  return toCode(texture(uEl, texCoord(uElMatrix, uElGeom, vec2(p))).x);\n"
            + "}\n"
            + "vec2 elChroma(ivec2 c) {\n"
            + "  c = clamp(c, ivec2(0), ivec2(int(uElGeom.x) / 2 - 1, int(uElGeom.y) / 2 - 1));\n"
            + "  vec3 s = texture(uEl, texCoord(uElMatrix, uElGeom, vec2(c * 2) + 0.5)).xyz;\n"
            + "  return vec2(toCode(s.y), toCode(s.z));\n"
            + "}\n"
            // Parameters (see FelComposerParams.writeTexture)
            + "vec4 param(int c, int t) { return texelFetch(uParams, ivec2(t, c), 0); }\n"
            + "float pivot(int c, int i) { vec4 t = param(c, 1 + i / 4); return t[i - (i / 4) * 4]; }\n"
            + "int pieceIndex(int c, float s) {\n"
            + "  int n = int(param(c, 0).x);\n"
            + "  for (int i = 0; i < 8; i++) {\n"
            + "    if (i >= n) break;\n"
            + "    if (s < pivot(c, i + 1)) return i;\n"
            + "  }\n"
            + "  return n - 1;\n"
            + "}\n"
            + "float clampPrediction(float v) { return clamp(v, 0.0, 65535.0 / 65536.0); }\n"
            + "float predictPoly(int c, int idx, float s) {\n"
            + "  vec4 h = param(c, 0);\n"
            + "  float x = clamp(s, h.z, h.w) / 1024.0;\n"
            + "  vec4 k = param(c, 9 + 8 * idx);\n"
            + "  return clampPrediction(k.x + (k.y + k.z * x) * x);\n"
            + "}\n"
            + "float mmrCoef(int c, int idx, int n) { vec4 t = param(c, 10 + 8 * idx + n / 4); return t[n - (n / 4) * 4]; }\n"
            + "float predictMmr(int c, int idx, vec3 s) {\n"
            + "  vec4 h0 = param(0, 0); vec4 h1 = param(1, 0); vec4 h2 = param(2, 0);\n"
            + "  vec3 x = vec3(clamp(s.x, h0.z, h0.w), clamp(s.y, h1.z, h1.w), clamp(s.z, h2.z, h2.w)) / 1024.0;\n"
            + "  vec4 head = param(c, 8 + 8 * idx);\n"
            + "  int order = int(head.y);\n"
            + "  float t[7];\n"
            + "  t[0] = x.x; t[1] = x.y; t[2] = x.z; t[3] = x.x * x.y; t[4] = x.x * x.z; t[5] = x.y * x.z; t[6] = x.x * x.y * x.z;\n"
            + "  float p[7];\n"
            + "  for (int j = 0; j < 7; j++) p[j] = t[j];\n"
            + "  float r = head.z;\n"
            + "  for (int k = 0; k < 3; k++) {\n"
            + "    if (k >= order) break;\n"
            + "    for (int j = 0; j < 7; j++) { r += mmrCoef(c, idx, k * 7 + j) * p[j]; p[j] *= t[j]; }\n"
            + "  }\n"
            + "  return clampPrediction(r);\n"
            + "}\n"
            + "float predictChroma(int c, float y, float u, float v) {\n"
            + "  float own = c == 1 ? u : v;\n"
            + "  int idx = pieceIndex(c, own);\n"
            + "  if (param(c, 8 + 8 * idx).x < 0.5) return predictPoly(c, idx, own);\n"
            + "  return predictMmr(c, idx, vec3(y, u, v));\n"
            + "}\n"
            + "float residualOf(int c, float e) {\n"
            + "  if (param(c, 0).y < 0.5) return 0.0;\n"
            + "  vec4 q = param(c, 4);\n"
            + "  float d = e - q.x;\n"
            + "  if (d == 0.0) return 0.0;\n"
            + "  float r = sign(d) * ((abs(d) - 0.5) * q.y + q.z);\n"
            + "  return clamp(r, -q.w, q.w);\n"
            + "}\n"
            + "uint outCode(float v) { return uint(clamp(floor(v * 1024.0 + 0.5), 0.0, 1023.0)); }\n"
            // Enhancement layer luma, upsampled 2x (spline16, centred samples).
            + "const vec4 W_EVEN = vec4(-0.040625, 0.259375, 0.853125, -0.071875);\n"
            + "const vec4 W_ODD = vec4(-0.071875, 0.853125, 0.259375, -0.040625);\n"
            + "float elLumaUp(ivec2 p) {\n"
            + "  ivec2 k = p >> 1;\n"
            + "  bool ox = (p.x & 1) == 1; bool oy = (p.y & 1) == 1;\n"
            + "  int sx = ox ? k.x - 1 : k.x - 2; int sy = oy ? k.y - 1 : k.y - 2;\n"
            + "  vec4 wx = ox ? W_ODD : W_EVEN; vec4 wy = oy ? W_ODD : W_EVEN;\n"
            + "  float acc = 0.0;\n"
            + "  for (int j = 0; j < 4; j++) {\n"
            + "    float row = 0.0;\n"
            + "    for (int i = 0; i < 4; i++) row += wx[i] * elLuma(ivec2(sx + i, sy + j));\n"
            + "    acc += wy[j] * row;\n"
            + "  }\n"
            + "  return acc;\n"
            + "}\n"
            // Enhancement layer chroma, upsampled 2x for top-left chroma siting: even samples are
            // copied, odd samples are spline16 midpoints.
            + "const vec4 W_MID = vec4(-0.075, 0.575, 0.575, -0.075);\n"
            + "vec2 elChromaUp(ivec2 c) {\n"
            + "  ivec2 k = c >> 1;\n"
            + "  bool ox = (c.x & 1) == 1; bool oy = (c.y & 1) == 1;\n"
            + "  if (!ox && !oy) return elChroma(k);\n"
            + "  vec2 acc = vec2(0.0);\n"
            + "  if (ox && !oy) {\n"
            + "    for (int i = 0; i < 4; i++) acc += W_MID[i] * elChroma(ivec2(k.x - 1 + i, k.y));\n"
            + "  } else if (!ox) {\n"
            + "    for (int j = 0; j < 4; j++) acc += W_MID[j] * elChroma(ivec2(k.x, k.y - 1 + j));\n"
            + "  } else {\n"
            + "    for (int j = 0; j < 4; j++) {\n"
            + "      vec2 row = vec2(0.0);\n"
            + "      for (int i = 0; i < 4; i++) row += W_MID[i] * elChroma(ivec2(k.x - 1 + i, k.y - 1 + j));\n"
            + "      acc += W_MID[j] * row;\n"
            + "    }\n"
            + "  }\n"
            + "  return acc;\n"
            + "}\n"
            // Base layer luma at chroma sample c: [1 2 1] / 4 on rows 2y and 2y + 1, then averaged.
            + "float lumaAtChroma(ivec2 c) {\n"
            + "  int x = c.x * 2; int y = c.y * 2;\n"
            + "  float a = floor((blLuma(ivec2(x - 1, y)) + 2.0 * blLuma(ivec2(x, y)) + blLuma(ivec2(x + 1, y)) + 2.0) / 4.0);\n"
            + "  float b = floor((blLuma(ivec2(x - 1, y + 1)) + 2.0 * blLuma(ivec2(x, y + 1)) + blLuma(ivec2(x + 1, y + 1)) + 2.0) / 4.0);\n"
            + "  return floor((a + b + 1.0) / 2.0);\n"
            + "}\n"
            + "float composeLuma(ivec2 p, out float bl, out float up) {\n"
            + "  bl = blLuma(p);\n"
            + "  up = elLumaUp(p);\n"
            + "  return predictPoly(0, pieceIndex(0, bl), bl) + residualOf(0, floor(up + 0.5));\n"
            + "}\n"
            + "vec2 composeChroma(ivec2 c, out vec2 bl, out float yd, out vec2 up) {\n"
            + "  bl = blChroma(c);\n"
            + "  yd = lumaAtChroma(c);\n"
            + "  up = elChromaUp(c);\n"
            + "  vec2 e = floor(up + 0.5);\n"
            + "  return vec2(predictChroma(1, yd, bl.x, bl.y) + residualOf(1, e.x),\n"
            + "              predictChroma(2, yd, bl.x, bl.y) + residualOf(2, e.y));\n"
            + "}\n"
            + "vec2 p010Bytes(uint code) { uint v = code << 6; return vec2(float(v & 255u), float(v >> 8)) / 255.0; }\n";

    /** Y plane: each RGBA8 texel holds two 16-bit little-endian luma samples. */
    private static final String Y_MAIN = "out vec4 outColor;\n"
            + "void main() {\n"
            + "  ivec2 f = ivec2(gl_FragCoord.xy);\n"
            + "  float bl; float up;\n"
            + "  uint c0 = outCode(composeLuma(ivec2(f.x * 2, f.y), bl, up));\n"
            + "  uint c1 = outCode(composeLuma(ivec2(f.x * 2 + 1, f.y), bl, up));\n"
            + "  outColor = vec4(p010Bytes(c0), p010Bytes(c1));\n"
            + "}\n";

    /** CbCr plane: each RGBA8 texel holds one Cb and one Cr 16-bit little-endian sample. */
    private static final String UV_MAIN = "out vec4 outColor;\n"
            + "void main() {\n"
            + "  ivec2 c = ivec2(gl_FragCoord.xy);\n"
            + "  vec2 bl; float yd; vec2 up;\n"
            + "  vec2 v = composeChroma(c, bl, yd, up);\n"
            + "  outColor = vec4(p010Bytes(outCode(v.x)), p010Bytes(outCode(v.y)));\n"
            + "}\n";

    /** Raw sampled values on a 64x64 grid, to find how the driver normalizes the YUV samples. */
    private static final String CALIBRATION_MAIN = "layout(location = 0) out uvec4 outValue;\n"
            + "void main() {\n"
            + "  ivec2 f = ivec2(gl_FragCoord.xy);\n"
            + "  ivec2 p = ivec2((f.x * 2 + 1) * int(uBlGeom.x) / 128, (f.y * 2 + 1) * int(uBlGeom.y) / 128);\n"
            + "  ivec2 q = ivec2((f.x * 2 + 1) * int(uElGeom.x) / 128, (f.y * 2 + 1) * int(uElGeom.y) / 128);\n"
            + "  vec3 b = texture(uBl, texCoord(uBlMatrix, uBlGeom, vec2(p))).xyz;\n"
            + "  vec3 e = texture(uEl, texCoord(uElMatrix, uElGeom, vec2(q))).xyz;\n"
            + "  outValue = uvec4(floatBitsToUint(b.x), floatBitsToUint(b.y), floatBitsToUint(e.x), floatBitsToUint(e.y));\n"
            + "}\n";

    /** Inputs and outputs of the composition at a few points, checked against the CPU reference. */
    private static final String PROBE_MAIN = "layout(location = 0) out uvec4 outValue;\n"
            + "void main() {\n"
            + "  ivec2 f = ivec2(gl_FragCoord.xy);\n"
            + "  int i = f.x / 2;\n"
            + "  ivec2 p = ivec2((i * 7919 + 13) % int(uBlGeom.x), (i * 104729 + 7) % int(uBlGeom.y));\n"
            + "  if (f.y == 0) {\n"
            + "    float bl; float up;\n"
            + "    uint code = outCode(composeLuma(p, bl, up));\n"
            + "    outValue = (f.x & 1) == 0 ? uvec4(uint(bl), floatBitsToUint(up), code, 0u) : uvec4(uint(p.x), uint(p.y), 0u, 0u);\n"
            + "  } else {\n"
            + "    vec2 bl; float yd; vec2 up;\n"
            + "    vec2 v = composeChroma(p / 2, bl, yd, up);\n"
            + "    outValue = (f.x & 1) == 0 ? uvec4(uint(bl.x), uint(bl.y), uint(yd), floatBitsToUint(up.x))\n"
            + "        : uvec4(floatBitsToUint(up.y), outCode(v.x), outCode(v.y), 0u);\n"
            + "  }\n"
            + "}\n";

    /**
     * The picture on the check surface (bound as uBl) on the chroma grid: for each chroma sample, the
     * luma of its top-left pixel, Cb and Cr, packed as 10-bit codes in one integer; four samples per
     * texel.
     */
    private static final String CHECK_MAIN = "layout(location = 0) out uvec4 outValue;\n"
            + "uint packCodes(ivec2 c) {\n"
            + "  vec2 ch = min(blChroma(c), vec2(1023.0));\n"
            + "  return uint(min(blLuma(c * 2), 1023.0)) | (uint(ch.x) << 10) | (uint(ch.y) << 20);\n"
            + "}\n"
            + "void main() {\n"
            + "  ivec2 f = ivec2(gl_FragCoord.xy);\n"
            + "  int x = f.x * 4;\n"
            + "  outValue = uvec4(packCodes(ivec2(x, f.y)), packCodes(ivec2(x + 1, f.y)), packCodes(ivec2(x + 2, f.y)), packCodes(ivec2(x + 3, f.y)));\n"
            + "}\n";

    /**
     * Draws the composed P010 picture as 10-bit R'G'B' (BT.2020 non-constant luminance, limited range
     * YCbCr to full range RGB, PQ kept) for an encoder that converts it back to YCbCr. Chroma is
     * repeated over its 2x2 block so that the encoder gets the same chroma back whether it averages
     * or picks one of the four.
     */
    private static final String CONVERT_SHADER = "#version 300 es\n"
            + "precision highp float;\n"
            + "precision highp int;\n"
            + "uniform highp sampler2D uY;\n"
            + "uniform highp sampler2D uUV;\n"
            + "uniform int uHeight;\n"
            + "out vec4 outColor;\n"
            + "float code(vec2 b) { vec2 v = floor(b * 255.0 + 0.5); return floor((v.x + v.y * 256.0) / 64.0); }\n"
            + "void main() {\n"
            + "  ivec2 f = ivec2(gl_FragCoord.xy);\n"
            + "  int row = uHeight - 1 - f.y;\n"
            + "  vec4 yt = texelFetch(uY, ivec2(f.x >> 1, row), 0);\n"
            + "  float y = code((f.x & 1) == 0 ? yt.xy : yt.zw);\n"
            + "  vec4 ct = texelFetch(uUV, ivec2(f.x >> 1, row >> 1), 0);\n"
            + "  float yn = (y - 64.0) / 876.0;\n"
            + "  float cb = (code(ct.xy) - 512.0) / 896.0;\n"
            + "  float cr = (code(ct.zw) - 512.0) / 896.0;\n"
            + "  vec3 rgb = vec3(yn + 1.4746 * cr, yn - 0.16455 * cb - 0.57135 * cr, yn + 1.8814 * cb);\n"
            + "  outColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);\n"
            + "}\n";

    private final int width;
    private final int height;
    private final int elWidth;
    private final int elHeight;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;

    private final HandlerThread callbackThread = new HandlerThread("FelFrames");
    private final Object frameLock = new Object();
    private boolean blFrameAvailable;
    private boolean elFrameAvailable;

    private int blTexture;
    private int elTexture;
    private SurfaceTexture blSurfaceTexture;
    private SurfaceTexture elSurfaceTexture;
    private Surface blSurface;
    private Surface elSurface;
    private final float[] blMatrix = new float[16];
    private final float[] elMatrix = new float[16];
    private long blTimestampNs;
    private long elTimestampNs;

    private final boolean drawsToOutput;
    private String outputDescription = "read back";
    private boolean checkFrameAvailable;
    private int checkTexture;
    private SurfaceTexture checkSurfaceTexture;
    private Surface checkSurface;
    private final float[] checkMatrix = new float[16];

    private int yProgram;
    private int uvProgram;
    private int calibrationProgram;
    private int probeProgram;
    private int checkProgram;
    private int convertProgram;
    private int vertexArray;
    private int paramTexture;
    private final float[] paramArray = new float[FelComposerParams.TEXTURE_WIDTH * FelComposerParams.TEXTURE_HEIGHT * 4];
    private final FloatBuffer paramBuffer = ByteBuffer.allocateDirect(paramArray.length * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    private int yTexture;
    private int yFramebuffer;
    private int uvTexture;
    private int uvFramebuffer;
    private final int[] pixelBuffers = new int[2];

    private float scale = 65535f / 64f;
    private String calibration = "not run";
    private String renderer = "";

    public FelGlComposer(int width, int height, int elWidth, int elHeight) throws Exception {
        this(width, height, elWidth, elHeight, null);
    }

    /**
     * @param outputSurface if not null (an encoder input surface), {@link #renderToOutput} draws the
     *     composed pictures on it as 10-bit RGB
     */
    public FelGlComposer(int width, int height, int elWidth, int elHeight, @Nullable Surface outputSurface) throws Exception {
        this.width = width;
        this.height = height;
        this.elWidth = elWidth;
        this.elHeight = elHeight;
        this.drawsToOutput = outputSurface != null;
        if ((width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("Odd picture size " + width + "x" + height);
        }
        setUpEgl(outputSurface);
        final String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        renderer = GLES20.glGetString(GLES20.GL_RENDERER) + " / " + GLES20.glGetString(GLES20.GL_VERSION);
        if (extensions == null || !extensions.contains("GL_EXT_YUV_target")) {
            throw new UnsupportedOperationException("GL_EXT_YUV_target not supported (" + renderer + ")");
        }
        if (!extensions.contains("GL_OES_EGL_image_external_essl3")) {
            throw new UnsupportedOperationException("GL_OES_EGL_image_external_essl3 not supported (" + renderer + ")");
        }
        callbackThread.start();
        final Handler handler = new Handler(callbackThread.getLooper());

        blTexture = createExternalTexture();
        elTexture = createExternalTexture();
        blSurfaceTexture = new SurfaceTexture(blTexture);
        elSurfaceTexture = new SurfaceTexture(elTexture);
        blSurfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                blFrameAvailable = true;
                frameLock.notifyAll();
            }
        }, handler);
        elSurfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                elFrameAvailable = true;
                frameLock.notifyAll();
            }
        }, handler);
        blSurface = new Surface(blSurfaceTexture);
        elSurface = new Surface(elSurfaceTexture);
        checkTexture = createExternalTexture();
        checkSurfaceTexture = new SurfaceTexture(checkTexture);
        checkSurfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                checkFrameAvailable = true;
                frameLock.notifyAll();
            }
        }, handler);
        checkSurface = new Surface(checkSurfaceTexture);

        yProgram = createProgram(COMMON + Y_MAIN);
        uvProgram = createProgram(COMMON + UV_MAIN);
        calibrationProgram = createProgram(COMMON + CALIBRATION_MAIN);
        probeProgram = createProgram(COMMON + PROBE_MAIN);
        checkProgram = createProgram(COMMON + CHECK_MAIN);
        if (drawsToOutput) {
            convertProgram = createProgram(CONVERT_SHADER);
        }

        final int[] ids = new int[1];
        GLES30.glGenVertexArrays(1, ids, 0);
        vertexArray = ids[0];

        paramTexture = createTexture(GLES30.GL_RGBA32F, FelComposerParams.TEXTURE_WIDTH, FelComposerParams.TEXTURE_HEIGHT);

        yTexture = createTexture(GLES30.GL_RGBA8, width / 2, height);
        yFramebuffer = createFramebuffer(yTexture);
        uvTexture = createTexture(GLES30.GL_RGBA8, width / 2, height / 2);
        uvFramebuffer = createFramebuffer(uvTexture);

        GLES30.glGenBuffers(2, pixelBuffers, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[0]);
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, width * height * 2, null, GLES30.GL_STREAM_READ);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[1]);
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, width * height, null, GLES30.GL_STREAM_READ);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        checkGl("setup");
    }

    public String getRenderer() {
        return renderer;
    }

    public Surface getBaseLayerSurface() {
        return blSurface;
    }

    public Surface getEnhancementLayerSurface() {
        return elSurface;
    }

    /** Surface for a decoder showing a picture to compare with {@link #readCheckPlanes}. */
    public Surface getCheckSurface() {
        return checkSurface;
    }

    /** How the pictures leave the GPU (EGL configuration of the output surface), for the report. */
    public String getOutputDescription() {
        return outputDescription;
    }

    public long getBaseLayerTimestampUs() {
        return blTimestampNs / 1000;
    }

    public long getEnhancementLayerTimestampUs() {
        return elTimestampNs / 1000;
    }

    /**
     * Waits for the frames rendered by both decoders and latches them.
     *
     * @return false on timeout
     */
    public boolean awaitFrames(long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (frameLock) {
            while (!blFrameAvailable || !elFrameAvailable) {
                final long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    return false;
                }
                frameLock.wait(left);
            }
            blFrameAvailable = false;
            elFrameAvailable = false;
        }
        blSurfaceTexture.updateTexImage();
        elSurfaceTexture.updateTexImage();
        blSurfaceTexture.getTransformMatrix(blMatrix);
        elSurfaceTexture.getTransformMatrix(elMatrix);
        blTimestampNs = blSurfaceTexture.getTimestamp();
        elTimestampNs = elSurfaceTexture.getTimestamp();
        return true;
    }

    /**
     * Waits for the frame rendered on the check surface and latches it.
     *
     * @return false on timeout
     */
    public boolean awaitCheckFrame(long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (frameLock) {
            while (!checkFrameAvailable) {
                final long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    return false;
                }
                frameLock.wait(left);
            }
            checkFrameAvailable = false;
        }
        checkSurfaceTexture.updateTexImage();
        checkSurfaceTexture.getTransformMatrix(checkMatrix);
        return true;
    }

    /** Latches and drops a frame that only one of the two decoders rendered. */
    public void discardPendingFrames() {
        synchronized (frameLock) {
            if (blFrameAvailable) {
                blSurfaceTexture.updateTexImage();
                blFrameAvailable = false;
            }
            if (elFrameAvailable) {
                elSurfaceTexture.updateTexImage();
                elFrameAvailable = false;
            }
        }
    }

    /**
     * Composes the latched frames into the P010 render targets and, if a sink is given, reads them
     * back and hands the P010 planes to it.
     */
    public void compose(FelComposerParams params, @Nullable PlaneSink sink, long[] timings) throws Exception {
        final long t0 = System.nanoTime();
        uploadParams(params);
        draw(yProgram, yFramebuffer, width / 2, height, false);
        draw(uvProgram, uvFramebuffer, width / 2, height / 2, false);
        GLES30.glFinish();
        final long t1 = System.nanoTime();
        if (sink == null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            if (timings != null) {
                timings[0] += t1 - t0;
            }
            checkGl("compose");
            return;
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, yFramebuffer);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[0]);
        GLES30.glReadPixels(0, 0, width / 2, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, uvFramebuffer);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[1]);
        GLES30.glReadPixels(0, 0, width / 2, height / 2, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[0]);
        final ByteBuffer y = (ByteBuffer) GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, width * height * 2, GLES30.GL_MAP_READ_BIT);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[1]);
        final ByteBuffer uv = (ByteBuffer) GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, width * height, GLES30.GL_MAP_READ_BIT);
        if (y == null || uv == null) {
            checkGl("map");
            throw new IllegalStateException("glMapBufferRange failed");
        }
        final long t2 = System.nanoTime();
        try {
            sink.write(y, width * 2, uv, width * 2);
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[0]);
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelBuffers[1]);
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        }
        final long t3 = System.nanoTime();
        if (timings != null) {
            timings[0] += t1 - t0;
            timings[1] += t2 - t1;
            timings[2] += t3 - t2;
        }
        checkGl("compose");
    }

    /**
     * Draws the last composed picture on the output surface as 10-bit RGB and sends it to the
     * encoder with the given presentation time. Can block while the encoder is busy.
     */
    public void renderToOutput(long presentationTimeNs) {
        if (!drawsToOutput) {
            throw new IllegalStateException("No output surface");
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glViewport(0, 0, width, height);
        GLES30.glUseProgram(convertProgram);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, yTexture);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, uvTexture);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(convertProgram, "uY"), 3);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(convertProgram, "uUV"), 4);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(convertProgram, "uHeight"), height);
        GLES30.glBindVertexArray(vertexArray);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        GLES30.glBindVertexArray(0);
        checkGl("output");
        EGLExt.eglPresentationTimeANDROID(display, surface, presentationTimeNs);
        if (!EGL14.eglSwapBuffers(display, surface)) {
            throw new IllegalStateException("eglSwapBuffers failed: EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    /**
     * A picture on its chroma grid ({@code width} x {@code height} chroma samples): the luma code of
     * the top-left pixel of each 2x2 block, and the Cb and Cr codes.
     */
    public static final class Planes {
        public final int width;
        public final int height;
        public final short[] y;
        public final short[] cb;
        public final short[] cr;

        public Planes(int width, int height) {
            this.width = width;
            this.height = height;
            y = new short[width * height];
            cb = new short[width * height];
            cr = new short[width * height];
        }
    }

    /** The last composed picture (output codes), for {@link #readCheckPlanes} comparisons. */
    public Planes readComposedPlanes() {
        final int cw = width / 2;
        final int ch = height / 2;
        final ByteBuffer y = ByteBuffer.allocateDirect(cw * height * 4).order(ByteOrder.nativeOrder());
        final ByteBuffer uv = ByteBuffer.allocateDirect(cw * ch * 4).order(ByteOrder.nativeOrder());
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, yFramebuffer);
        GLES30.glReadPixels(0, 0, cw, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, y);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, uvFramebuffer);
        GLES30.glReadPixels(0, 0, cw, ch, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, uv);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        checkGl("read composed");
        final Planes planes = new Planes(cw, ch);
        for (int row = 0; row < ch; row++) {
            for (int x = 0; x < cw; x++) {
                final int i = row * cw + x;
                // Y texel x of row 2 * row holds pixels 2x and 2x + 1
                final int yo = (2 * row * cw + x) * 4;
                planes.y[i] = (short) (((y.get(yo) & 0xFF) | (y.get(yo + 1) & 0xFF) << 8) >> 6);
                final int uo = i * 4;
                planes.cb[i] = (short) (((uv.get(uo) & 0xFF) | (uv.get(uo + 1) & 0xFF) << 8) >> 6);
                planes.cr[i] = (short) (((uv.get(uo + 2) & 0xFF) | (uv.get(uo + 3) & 0xFF) << 8) >> 6);
            }
        }
        return planes;
    }

    /**
     * The picture latched by {@link #awaitCheckFrame}, with the normalization found by
     * {@link #calibrate}.
     */
    public Planes readCheckPlanes() {
        final int cw = width / 2;
        final int ch = height / 2;
        final int tw = (cw + 3) / 4;
        final int texture = createTexture(GLES30.GL_RGBA32UI, tw, ch);
        final int framebuffer = createFramebuffer(texture);
        draw(checkProgram, framebuffer, tw, ch, true);
        final IntBuffer v = ByteBuffer.allocateDirect(tw * ch * 16).order(ByteOrder.nativeOrder()).asIntBuffer();
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
        GLES30.glReadPixels(0, 0, tw, ch, GLES30.GL_RGBA_INTEGER, GLES30.GL_UNSIGNED_INT, v);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        deleteFramebuffer(framebuffer, texture);
        checkGl("read check");
        final Planes planes = new Planes(cw, ch);
        for (int row = 0; row < ch; row++) {
            for (int x = 0; x < cw; x++) {
                final int value = v.get(row * tw * 4 + x);
                final int i = row * cw + x;
                planes.y[i] = (short) (value & 1023);
                planes.cb[i] = (short) ((value >> 10) & 1023);
                planes.cr[i] = (short) ((value >> 20) & 1023);
            }
        }
        return planes;
    }

    /**
     * Finds how the driver normalizes the sampled YUV values (code / 1023, or the 16-bit P010
     * container / 65535, ...) on the latched frames: the right scale gives whole numbers.
     */
    public String calibrate() {
        final int size = 64;
        final int texture = createTexture(GLES30.GL_RGBA32UI, size, size);
        final int framebuffer = createFramebuffer(texture);
        draw(calibrationProgram, framebuffer, size, size, false);
        final IntBuffer values = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder()).asIntBuffer();
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
        GLES30.glReadPixels(0, 0, size, size, GLES30.GL_RGBA_INTEGER, GLES30.GL_UNSIGNED_INT, values);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        deleteFramebuffer(framebuffer, texture);

        final float[] candidates = {65535f / 64f, 1023f, 1024f, 65535f / 64f * 1023f / 1024f};
        final String[] names = {"P010/65535", "code/1023", "code/1024", "other"};
        double best = Double.MAX_VALUE;
        int bestIndex = 0;
        final StringBuilder sb = new StringBuilder();
        final double[] errors = new double[candidates.length];
        for (int c = 0; c < candidates.length; c++) {
            double error = 0;
            for (int i = 0; i < size * size * 4; i++) {
                final double v = Float.intBitsToFloat(values.get(i)) * candidates[c];
                error += Math.abs(v - Math.rint(v));
            }
            errors[c] = error / (size * size * 4);
            if (errors[c] < best) {
                best = errors[c];
                bestIndex = c;
            }
        }
        scale = candidates[bestIndex];
        for (int c = 0; c < candidates.length; c++) {
            sb.append(String.format(Locale.ROOT, "%s=%.4f ", names[c], errors[c]));
        }
        // Luma codes all multiples of 4 would mean the GPU only gives 8 bits.
        int nonZero = 0;
        int multiplesOf4 = 0;
        int distinct = 0;
        final boolean[] seen = new boolean[1024];
        for (int i = 0; i < size * size * 4; i += 2) {
            final int code = (int) Math.max(0, Math.min(1023, Math.rint(Float.intBitsToFloat(values.get(i)) * scale)));
            if (code != 0) {
                nonZero++;
                if ((code & 3) == 0) {
                    multiplesOf4++;
                }
            }
            if (!seen[code]) {
                seen[code] = true;
                distinct++;
            }
        }
        final float sample = Float.intBitsToFloat(values.get(size * size * 2 + size * 2));
        calibration = "scale " + names[bestIndex] + " (mean distance to a whole code: " + sb.toString().trim()
                + "; sample " + sample + " -> " + Math.round(sample * scale) + "; " + distinct + " distinct luma codes, "
                + (nonZero > 0 ? 100 * multiplesOf4 / nonZero : 0) + "% multiples of 4"
                + (nonZero > 200 && multiplesOf4 == nonZero ? " -> ONLY 8-BIT PRECISION" : "") + ")";
        return calibration;
    }

    public String getCalibration() {
        return calibration;
    }

    /**
     * Runs the composition at a few points and compares the results with the CPU reference.
     *
     * @return a one-line summary
     */
    public String probe(FelComposerParams params) {
        uploadParams(params);
        final int texture = createTexture(GLES30.GL_RGBA32UI, PROBES * 2, 2);
        final int framebuffer = createFramebuffer(texture);
        draw(probeProgram, framebuffer, PROBES * 2, 2, false);
        final IntBuffer v = ByteBuffer.allocateDirect(PROBES * 2 * 2 * 16).order(ByteOrder.nativeOrder()).asIntBuffer();
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
        GLES30.glReadPixels(0, 0, PROBES * 2, 2, GLES30.GL_RGBA_INTEGER, GLES30.GL_UNSIGNED_INT, v);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        deleteFramebuffer(framebuffer, texture);

        int maxLuma = 0;
        int maxChroma = 0;
        int nonZeroResidual = 0;
        final StringBuilder example = new StringBuilder();
        for (int i = 0; i < PROBES; i++) {
            final int l = i * 8;
            final int bl = v.get(l);
            final float up = Float.intBitsToFloat(v.get(l + 1));
            final int gpu = v.get(l + 2);
            final float e = (float) Math.floor(up + 0.5);
            final float r = params.residual(0, e);
            if (r != 0) {
                nonZeroResidual++;
            }
            final int cpu = FelComposerParams.outputCode(params.predictLuma(bl) + r);
            maxLuma = Math.max(maxLuma, Math.abs(cpu - gpu));

            final int c = PROBES * 8 + i * 8;
            final int u = v.get(c);
            final int vv = v.get(c + 1);
            final int yd = v.get(c + 2);
            final float eu = (float) Math.floor(Float.intBitsToFloat(v.get(c + 3)) + 0.5);
            final float ev = (float) Math.floor(Float.intBitsToFloat(v.get(c + 4)) + 0.5);
            final int gpuU = v.get(c + 5);
            final int gpuV = v.get(c + 6);
            final int cpuU = FelComposerParams.outputCode(params.predictChroma(1, yd, u, vv) + params.residual(1, eu));
            final int cpuV = FelComposerParams.outputCode(params.predictChroma(2, yd, u, vv) + params.residual(2, ev));
            maxChroma = Math.max(maxChroma, Math.max(Math.abs(cpuU - gpuU), Math.abs(cpuV - gpuV)));
            if (i == 1) {
                example.append(String.format(Locale.ROOT, "e.g. (%d,%d): BL Y=%d EL=%.1f -> %d; BL Cb/Cr=%d/%d Yc=%d EL=%.0f/%.0f -> %d/%d",
                        v.get(l + 4), v.get(l + 5), bl, up, gpu, u, vv, yd, eu, ev, gpuU, gpuV));
            }
        }
        return String.format(Locale.ROOT, "GPU vs CPU: max difference luma %d, chroma %d (10-bit codes) on %d points, %d with a residual; %s",
                maxLuma, maxChroma, PROBES, nonZeroResidual, example);
    }

    /** SurfaceTexture transform matrices of the last latched frames, for the report. */
    public String describeGeometry() {
        return String.format(Locale.ROOT, "BL matrix [%.5f %.5f %.5f %.5f] geom %s; EL matrix [%.5f %.5f %.5f %.5f] geom %s",
                blMatrix[0], blMatrix[5], blMatrix[12], blMatrix[13], geometry(blMatrix, width, height),
                elMatrix[0], elMatrix[5], elMatrix[12], elMatrix[13], geometry(elMatrix, elWidth, elHeight));
    }

    private static String geometry(float[] m, int w, int h) {
        final float[] g = geometryOf(m, w, h);
        return String.format(Locale.ROOT, "%.0fx%.0f shrink %.0f/%.0f%s", g[0], g[1], g[2], g[3],
                Math.abs(m[1]) > 1e-6 || Math.abs(m[4]) > 1e-6 ? " ROTATED" : "");
    }

    /**
     * {crop width, crop height, shrink x, shrink y}: SurfaceTexture takes one texel off each side
     * of a cropped YUV buffer (to keep bilinear filtering inside the crop); the shaders undo it.
     */
    static float[] geometryOf(float[] m, int w, int h) {
        final float shrinkX = Math.abs(Math.abs(m[0]) - 1f) > 1e-6f ? 1f : 0f;
        final float shrinkY = Math.abs(Math.abs(m[5]) - 1f) > 1e-6f ? 1f : 0f;
        return new float[]{w, h, shrinkX, shrinkY};
    }

    private void uploadParams(FelComposerParams params) {
        params.writeTexture(paramArray);
        paramBuffer.position(0);
        paramBuffer.put(paramArray);
        paramBuffer.position(0);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, paramTexture);
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, FelComposerParams.TEXTURE_WIDTH,
                FelComposerParams.TEXTURE_HEIGHT, GLES30.GL_RGBA, GLES30.GL_FLOAT, paramBuffer);
    }

    /** @param check sample the check surface as the base layer */
    private void draw(int program, int framebuffer, int w, int h, boolean check) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer);
        GLES30.glViewport(0, 0, w, h);
        GLES30.glUseProgram(program);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, check ? checkTexture : blTexture);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, elTexture);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, paramTexture);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uBl"), 0);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uEl"), 1);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uParams"), 2);
        final float[] baseMatrix = check ? checkMatrix : blMatrix;
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uBlMatrix"), 1, false, baseMatrix, 0);
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uElMatrix"), 1, false, elMatrix, 0);
        final float[] bg = geometryOf(baseMatrix, width, height);
        final float[] eg = geometryOf(elMatrix, elWidth, elHeight);
        GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uBlGeom"), bg[0], bg[1], bg[2], bg[3]);
        GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uElGeom"), eg[0], eg[1], eg[2], eg[3]);
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uScale"), scale);
        GLES30.glBindVertexArray(vertexArray);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        GLES30.glBindVertexArray(0);
    }

    private static int createExternalTexture() {
        final int[] ids = new int[1];
        GLES30.glGenTextures(1, ids, 0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0]);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return ids[0];
    }

    private static int createTexture(int internalFormat, int w, int h) {
        final int[] ids = new int[1];
        GLES30.glGenTextures(1, ids, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0]);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, internalFormat, w, h);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return ids[0];
    }

    private static int createFramebuffer(int texture) {
        final int[] ids = new int[1];
        GLES30.glGenFramebuffers(1, ids, 0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ids[0]);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0);
        final int status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("Framebuffer incomplete: 0x" + Integer.toHexString(status));
        }
        return ids[0];
    }

    private static void deleteFramebuffer(int framebuffer, int texture) {
        GLES30.glDeleteFramebuffers(1, new int[]{framebuffer}, 0);
        GLES30.glDeleteTextures(1, new int[]{texture}, 0);
    }

    private static int createProgram(String fragmentSource) {
        final int vertex = compile(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER);
        final int fragment = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource);
        final int program = GLES30.glCreateProgram();
        GLES30.glAttachShader(program, vertex);
        GLES30.glAttachShader(program, fragment);
        GLES30.glLinkProgram(program);
        final int[] status = new int[1];
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            final String log = GLES30.glGetProgramInfoLog(program);
            GLES30.glDeleteProgram(program);
            throw new IllegalStateException("Program link failed: " + log);
        }
        GLES30.glDeleteShader(vertex);
        GLES30.glDeleteShader(fragment);
        return program;
    }

    private static int compile(int type, String source) {
        final int shader = GLES30.glCreateShader(type);
        GLES30.glShaderSource(shader, source);
        GLES30.glCompileShader(shader);
        final int[] status = new int[1];
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            final String log = GLES30.glGetShaderInfoLog(shader);
            GLES30.glDeleteShader(shader);
            throw new IllegalStateException("Shader compile failed: " + log);
        }
        return shader;
    }

    private static void checkGl(String where) {
        final int error = GLES30.glGetError();
        if (error != GLES30.GL_NO_ERROR) {
            throw new IllegalStateException("GL error 0x" + Integer.toHexString(error) + " in " + where);
        }
    }

    private void setUpEgl(@Nullable Surface outputSurface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("No EGL display");
        }
        final int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }
        if (outputSurface != null) {
            setUpOutputSurface(outputSurface);
            return;
        }
        final int[] attributes = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
        };
        final EGLConfig[] configs = new EGLConfig[1];
        final int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new IllegalStateException("No EGL config for OpenGL ES 3");
        }
        createContext(configs[0]);
        surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw new IllegalStateException("eglMakeCurrent failed");
        }
    }

    /** RGBA 10:10:10:2 window surface on the encoder input, in the BT.2020 PQ colour space if possible. */
    private void setUpOutputSurface(Surface outputSurface) {
        EGLConfig config = chooseRgb10Config(true);
        final boolean recordable = config != null;
        if (config == null) {
            config = chooseRgb10Config(false);
        }
        if (config == null) {
            throw new UnsupportedOperationException("No 10-bit (RGBA 1010102) EGL window configuration");
        }
        createContext(config);
        final String extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);
        final boolean pqAvailable = extensions != null && extensions.contains("EGL_EXT_gl_colorspace_bt2020_pq");
        boolean pq = false;
        if (pqAvailable) {
            surface = EGL14.eglCreateWindowSurface(display, config, outputSurface,
                    new int[]{EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_PQ_EXT, EGL14.EGL_NONE}, 0);
            pq = surface != null && surface != EGL14.EGL_NO_SURFACE;
        }
        if (!pq) {
            surface = EGL14.eglCreateWindowSurface(display, config, outputSurface, new int[]{EGL14.EGL_NONE}, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                surface = EGL14.EGL_NO_SURFACE;
                throw new IllegalStateException("eglCreateWindowSurface failed: EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
            }
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw new IllegalStateException("eglMakeCurrent failed: EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
        outputDescription = "RGBA 10:10:10:2 window on the encoder surface"
                + (recordable ? ", recordable" : ", not marked recordable")
                + (pq ? ", BT.2020 PQ colour space"
                : pqAvailable ? ", BT.2020 PQ colour space refused by the driver"
                : ", no BT.2020 PQ colour space extension (the encoder may convert with other colours)");
    }

    @Nullable
    private EGLConfig chooseRgb10Config(boolean recordable) {
        final int[] attributes = {
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                recordable ? EGL_RECORDABLE_ANDROID : EGL14.EGL_NONE, 1,
                EGL14.EGL_NONE
        };
        final EGLConfig[] configs = new EGLConfig[16];
        final int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, configs.length, count, 0)) {
            return null;
        }
        final int[] value = new int[1];
        for (int i = 0; i < count[0]; i++) {
            boolean exact = true;
            for (int attribute : new int[]{EGL14.EGL_RED_SIZE, EGL14.EGL_GREEN_SIZE, EGL14.EGL_BLUE_SIZE}) {
                exact &= EGL14.eglGetConfigAttrib(display, configs[i], attribute, value, 0) && value[0] == 10;
            }
            if (exact) {
                return configs[i];
            }
        }
        return null;
    }

    private void createContext(EGLConfig config) {
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            context = EGL14.EGL_NO_CONTEXT;
            throw new IllegalStateException("eglCreateContext failed");
        }
    }

    public void release() {
        if (blSurface != null) {
            blSurface.release();
        }
        if (elSurface != null) {
            elSurface.release();
        }
        if (blSurfaceTexture != null) {
            blSurfaceTexture.release();
        }
        if (elSurfaceTexture != null) {
            elSurfaceTexture.release();
        }
        if (checkSurface != null) {
            checkSurface.release();
        }
        if (checkSurfaceTexture != null) {
            checkSurfaceTexture.release();
        }
        callbackThread.quitSafely();
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, surface);
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context);
            }
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(display);
        }
        display = EGL14.EGL_NO_DISPLAY;
    }
}
