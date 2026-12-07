package com.mingyue.tvcast;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLExt;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 解码出来的画面 -> OpenGL 缩放 -> 编码器的输入表面。
 * 尺寸不一致时编码器会直接丢帧，必须自己缩。
 */
public class GlPipeline {

    private static final String TAG = "GL";
    private static final int FLOAT_SIZE = 4;

    private final int outW, outH;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private SurfaceTexture tex;
    private Surface decoderSurface;
    private int program, texId;
    private int aPos, aTex, uMatrix;
    private FloatBuffer vtx, texCoord;
    private final float[] mtx = new float[16];

    public GlPipeline(int outW, int outH) {
        this.outW = outW;
        this.outH = outH;
    }

    /** 给解码器用的输出表面 */
    public Surface getDecoderSurface() {
        return decoderSurface;
    }

    public void setup(Surface encoderInputSurface) throws Exception {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new Exception("拿不到 EGLDisplay");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) throw new Exception("eglInitialize 失败");

        int[] cfgAttr = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, configs, 0, 1, n, 0) || n[0] <= 0) {
            throw new Exception("没有合适的 EGLConfig");
        }

        int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new Exception("eglCreateContext 失败");

        int[] surfAttr = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderInputSurface, surfAttr, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw new Exception("eglCreateWindowSurface 失败");

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new Exception("eglMakeCurrent 失败");
        }

        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        texId = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        tex = new SurfaceTexture(texId);
        tex.setDefaultBufferSize(outW, outH);
        decoderSurface = new Surface(tex);

        String vs =
                "uniform mat4 uMatrix;\n" +
                "attribute vec4 aPosition;\n" +
                "attribute vec4 aTextureCoord;\n" +
                "varying vec2 vTex;\n" +
                "void main() {\n" +
                "  gl_Position = aPosition;\n" +
                "  vTex = (uMatrix * aTextureCoord).xy;\n" +
                "}\n";
        String fs =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "void main() {\n" +
                "  gl_FragColor = texture2D(sTexture, vTex);\n" +
                "}\n";

        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, v);
        GLES20.glAttachShader(program, f);
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            throw new Exception("链接着色器失败: " + GLES20.glGetProgramInfoLog(program));
        }
        aPos = GLES20.glGetAttribLocation(program, "aPosition");
        aTex = GLES20.glGetAttribLocation(program, "aTextureCoord");
        uMatrix = GLES20.glGetUniformLocation(program, "uMatrix");

        float[] quad = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        vtx = ByteBuffer.allocateDirect(quad.length * FLOAT_SIZE)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        vtx.put(quad).position(0);
        float[] uv = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};
        texCoord = ByteBuffer.allocateDirect(uv.length * FLOAT_SIZE)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        texCoord.put(uv).position(0);

        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        CastLog.i(TAG, "GL 管线就绪 输出 " + outW + "x" + outH);
    }

    /** 解码器刚 releaseOutputBuffer(true) 之后调用：等这一帧，缩放画进编码器 */
    public void renderFrame() throws Exception {
        tex.updateTexImage();
        tex.getTransformMatrix(mtx);
        long ns = tex.getTimestamp();
        draw();
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ns);
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            throw new Exception("eglSwapBuffers 失败 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    private void draw() {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, mtx, 0);
        vtx.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 2 * FLOAT_SIZE, vtx);
        GLES20.glEnableVertexAttribArray(aPos);
        texCoord.position(0);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 2 * FLOAT_SIZE, texCoord);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glFinish();
    }

    private static int compile(int type, String src) throws Exception {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            throw new Exception("编译着色器失败: " + GLES20.glGetShaderInfoLog(s));
        }
        return s;
    }

    public void release() {
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            }
        } catch (Exception ignored) {
        }
        eglSurface = EGL14.EGL_NO_SURFACE;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        try { if (decoderSurface != null) decoderSurface.release(); } catch (Exception ignored) {}
        try { if (tex != null) tex.release(); } catch (Exception ignored) {}
    }

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
}
