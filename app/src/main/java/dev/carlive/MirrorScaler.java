package dev.carlive;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

final class MirrorScaler implements SurfaceTexture.OnFrameAvailableListener, AutoCloseable {
    interface ErrorListener {
        void onError(String reason);
    }

    private static final String TAG = "CarLive";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final String VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
            """;
    private static final String FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
            """;

    private final HandlerThread worker;
    private final Handler handler;
    private final int outputWidth;
    private final int outputHeight;
    private final ErrorListener errors;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean errorReported = new AtomicBoolean();
    private final float[] textureMatrix = new float[16];
    private final FloatBuffer positions = ByteBuffer.allocateDirect(8 * Float.BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer coordinates = ByteBuffer.allocateDirect(8 * Float.BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface surface;
    private int program;
    private int textureId;
    private int positionHandle;
    private int coordinateHandle;
    private int matrixHandle;
    private int samplerHandle;
    private int captureWidth;
    private int captureHeight;

    MirrorScaler(Surface output, int width, int height, int captureWidth, int captureHeight,
                 ErrorListener errors) throws IOException {
        if (output == null || !output.isValid() || width <= 0 || height <= 0
                || captureWidth <= 0 || captureHeight <= 0) {
            throw new IOException("镜像缩放参数无效");
        }
        outputWidth = width;
        outputHeight = height;
        this.captureWidth = captureWidth;
        this.captureHeight = captureHeight;
        this.errors = errors;
        worker = new HandlerThread("CarLive-mirror");
        worker.start();
        handler = new Handler(worker.getLooper());
        FutureTask<Void> setup = new FutureTask<>(() -> {
            setup(output);
            return null;
        });
        handler.post(setup);
        awaitSetup(setup, 3_000, () -> {
            // 构造失败时调用方拿不到实例。让 EGL 线程完成清理，避免主线程再次等待。
            closed.set(true);
            handler.post(this::cleanup);
            worker.quitSafely();
        });
    }

    static void awaitSetup(FutureTask<Void> setup, long timeoutMs, Runnable abort) throws IOException {
        boolean ready = false;
        try {
            setup.get(timeoutMs, TimeUnit.MILLISECONDS);
            ready = true;
        } catch (TimeoutException timeout) {
            throw new IOException("镜像缩放初始化超时", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("镜像缩放初始化被中断", interrupted);
        } catch (ExecutionException failure) {
            throw new IOException("镜像缩放初始化失败", failure.getCause());
        } finally {
            if (!ready) {
                setup.cancel(false);
                abort.run();
            }
        }
    }

    Surface surface() {
        return surface;
    }

    void setCaptureSize(int width, int height) {
        if (width <= 0 || height <= 0 || closed.get()) return;
        handler.post(() -> {
            if (closed.get() || texture == null) return;
            captureWidth = width;
            captureHeight = height;
            texture.setDefaultBufferSize(width, height);
            updatePositions();
        });
    }

    private void setup(Surface output) throws IOException {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IOException("无法获取 EGL 显示");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IOException("无法初始化 EGL");
        }
        EGLConfig config = chooseConfig(true);
        if (config == null) config = chooseConfig(false);
        if (config == null) throw new IOException("没有可用的 EGL 配置");
        int[] contextAttributes = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT,
                contextAttributes, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IOException("无法创建 EGL 上下文");
        }
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, output,
                new int[]{EGL14.EGL_NONE}, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IOException("无法创建编码输出表面");
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IOException("无法启用 EGL 上下文");
        }
        program = createProgram();
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition");
        coordinateHandle = GLES20.glGetAttribLocation(program, "aTexCoord");
        matrixHandle = GLES20.glGetUniformLocation(program, "uTexMatrix");
        samplerHandle = GLES20.glGetUniformLocation(program, "sTexture");
        if (positionHandle < 0 || coordinateHandle < 0 || matrixHandle < 0 || samplerHandle < 0) {
            throw new IOException("镜像着色器参数不完整");
        }
        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        textureId = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        texture = new SurfaceTexture(textureId);
        texture.setDefaultBufferSize(captureWidth, captureHeight);
        texture.setOnFrameAvailableListener(this, handler);
        surface = new Surface(texture);
        coordinates.put(new float[]{0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f}).position(0);
        updatePositions();
        GLES20.glViewport(0, 0, outputWidth, outputHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    private EGLConfig chooseConfig(boolean recordable) {
        int[] attributes = recordable
                ? new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}
                : new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, count, 0)
                || count[0] == 0) return null;
        return configs[0];
    }

    private int createProgram() throws IOException {
        int vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        int next = GLES20.glCreateProgram();
        GLES20.glAttachShader(next, vertex);
        GLES20.glAttachShader(next, fragment);
        GLES20.glLinkProgram(next);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(next, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        if (linked[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(next);
            GLES20.glDeleteProgram(next);
            throw new IOException("镜像着色器链接失败: " + log);
        }
        return next;
    }

    private static int compile(int type, String source) throws IOException {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IOException("镜像着色器编译失败: " + log);
        }
        return shader;
    }

    private void updatePositions() {
        float sourceAspect = (float) captureWidth / captureHeight;
        float targetAspect = (float) outputWidth / outputHeight;
        float scaleX = 1f, scaleY = 1f;
        if (sourceAspect > targetAspect) scaleX = sourceAspect / targetAspect;
        else if (sourceAspect < targetAspect) scaleY = targetAspect / sourceAspect;
        positions.clear();
        positions.put(new float[]{-scaleX, -scaleY, scaleX, -scaleY,
                -scaleX, scaleY, scaleX, scaleY}).position(0);
    }

    @Override public void onFrameAvailable(SurfaceTexture available) {
        if (closed.get()) return;
        try {
            available.updateTexImage();
            available.getTransformMatrix(textureMatrix);
            draw();
            long timestamp = available.getTimestamp();
            if (timestamp > 0) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestamp);
            }
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                fail("镜像画面提交失败");
            }
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "镜像缩放绘制失败", unavailable);
            fail("镜像缩放绘制失败");
        }
    }

    private void draw() {
        GLES20.glViewport(0, 0, outputWidth, outputHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniform1i(samplerHandle, 0);
        GLES20.glUniformMatrix4fv(matrixHandle, 1, false, textureMatrix, 0);
        positions.position(0);
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glEnableVertexAttribArray(positionHandle);
        coordinates.position(0);
        GLES20.glVertexAttribPointer(coordinateHandle, 2, GLES20.GL_FLOAT, false, 0, coordinates);
        GLES20.glEnableVertexAttribArray(coordinateHandle);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(positionHandle);
        GLES20.glDisableVertexAttribArray(coordinateHandle);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private void fail(String reason) {
        if (errorReported.compareAndSet(false, true) && errors != null) errors.onError(reason);
    }

    private void cleanup() {
        if (surface != null) {
            surface.release();
            surface = null;
        }
        if (texture != null) {
            texture.release();
            texture = null;
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
            textureId = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        }
        if (eglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface);
        }
        eglSurface = EGL14.EGL_NO_SURFACE;
        if (eglContext != EGL14.EGL_NO_CONTEXT && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroyContext(eglDisplay, eglContext);
        }
        eglContext = EGL14.EGL_NO_CONTEXT;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay);
        eglDisplay = EGL14.EGL_NO_DISPLAY;
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (android.os.Looper.myLooper() == worker.getLooper()) {
            cleanup();
            worker.quitSafely();
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        boolean completed = false;
        try {
            boolean posted = handler.post(() -> {
                try {
                    cleanup();
                } finally {
                    done.countDown();
                }
            });
            if (posted) completed = done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) { }
        worker.quitSafely();
        try {
            worker.join(1_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!completed && worker.isAlive()) {
            Log.w(TAG, "镜像缩放线程关闭超时，等待其自行释放 EGL 资源");
        }
    }
}
