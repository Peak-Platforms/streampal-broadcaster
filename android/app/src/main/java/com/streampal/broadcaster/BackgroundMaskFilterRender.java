package com.streampal.broadcaster;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.util.Log;

import com.pedro.encoder.input.gl.TextureLoader;
import com.pedro.encoder.input.gl.render.filters.BaseFilterRender;
import com.pedro.encoder.utils.gl.GlUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Draws a background picture behind the camera image.
 *
 * Where the mask is white the camera image is kept (the person).
 * Where the mask is black the background picture is shown.
 *
 * Part 1: the mask is a fixed test oval (no AI): call setMask(makeTestOvalMask()).
 * Part 2: call enablePersonSegmentation() and the mask follows the person (AI).
 *   Every few frames the camera picture is shrunk to 256x256 on the GPU, read back,
 *   sent to PersonMaskSegmenter, and the mask it returns replaces the old one.
 *   Because the small picture is taken from the same image this filter draws,
 *   it always lines up with the output (front/back camera, rotation, mirroring).
 */
public class BackgroundMaskFilterRender extends BaseFilterRender {

  // How far the person area is grown outward, as a fraction of the picture width.
  // 0.0 = no growth. Bigger hides more lag but shows a wider rim of the real room.
  private static final float MASK_GROW = 0.012f;

  private static final String VERTEX_SHADER =
      "attribute vec4 aPosition;\n"
          + "attribute vec4 aTextureCoord;\n"
          + "attribute vec4 aTextureObjectCoord;\n"
          + "uniform mat4 uMVPMatrix;\n"
          + "uniform mat4 uSTMatrix;\n"
          + "varying vec2 vTextureCoord;\n"
          + "varying vec2 vTextureObjectCoord;\n"
          + "void main() {\n"
          + "  gl_Position = uMVPMatrix * aPosition;\n"
          + "  vTextureCoord = (uSTMatrix * aTextureCoord).xy;\n"
          + "  vTextureObjectCoord = (uSTMatrix * aTextureObjectCoord).xy;\n"
          + "}\n";

  private static final String FRAGMENT_SHADER =
      "precision mediump float;\n"
          + "uniform sampler2D uSampler;\n"
          + "uniform sampler2D uBackground;\n"
          + "uniform sampler2D uMask;\n"
          + "uniform sampler2D uSeg;\n"
          + "uniform float uDebug;\n"
          + "uniform mat4 uSTFrag;\n"
          + "varying vec2 vTextureCoord;\n"
          + "varying vec2 vTextureObjectCoord;\n"
          + "void main() {\n"
          + "  vec4 cam = texture2D(uSampler, vTextureCoord);\n"
          + "  vec4 bg = texture2D(uBackground, vTextureObjectCoord);\n"
          + "  float g = " + MASK_GROW + ";\n"
          + "  vec2 c = vTextureObjectCoord;\n"
          + "  float m = texture2D(uMask, c).r;\n"
          // grow the person area outward a little (hides the lag at the edge)
          + "  m = max(m, texture2D(uMask, c + vec2(g, 0.0)).r);\n"
          + "  m = max(m, texture2D(uMask, c - vec2(g, 0.0)).r);\n"
          + "  m = max(m, texture2D(uMask, c + vec2(0.0, g)).r);\n"
          + "  m = max(m, texture2D(uMask, c - vec2(0.0, g)).r);\n"
          + "  m = max(m, texture2D(uMask, c + vec2(0.7 * g, 0.7 * g)).r);\n"
          + "  m = max(m, texture2D(uMask, c - vec2(0.7 * g, 0.7 * g)).r);\n"
          + "  m = max(m, texture2D(uMask, c + vec2(0.7 * g, -0.7 * g)).r);\n"
          + "  m = max(m, texture2D(uMask, c + vec2(-0.7 * g, 0.7 * g)).r);\n"
          + "  vec3 outc = mix(bg.rgb, cam.rgb, m);\n"
          + "  if (uDebug > 2.5) {\n"
          // inset: still picture full frame, camera in a small box (bottom-right) with a white border
          + "    outc = bg.rgb;\n"
          + "    vec2 q = vTextureObjectCoord;\n"
          + "    if (q.x > 0.696 && q.x < 0.974 && q.y > 0.696 && q.y < 0.974) {\n"
          + "      outc = vec3(1.0);\n"
          + "      if (q.x > 0.70 && q.x < 0.97 && q.y > 0.70 && q.y < 0.97) {\n"
          + "        vec2 p = vec2((q.x - 0.70) / 0.27, (q.y - 0.70) / 0.27);\n"
          + "        vec2 uv = (uSTFrag * vec4(p.x, 1.0 - p.y, 0.0, 1.0)).xy;\n"
          + "        outc = texture2D(uSampler, uv).rgb;\n"
          + "      }\n"
          + "    }\n"
          + "  } else if (uDebug > 1.5) {\n"
          // off: plain camera picture
          + "    outc = cam.rgb;\n"
          + "  } else if (uDebug > 0.5) {\n"
          // debug view: camera picture with the AI's 'person' area tinted red
          + "    outc = mix(cam.rgb, vec3(1.0, 0.0, 0.0), 0.55 * m);\n"
          // top-left inset: the small picture the AI is given
          + "    if (vTextureObjectCoord.x < 0.3 && vTextureObjectCoord.y < 0.3) {\n"
          + "      vec2 p = vec2(vTextureObjectCoord.x / 0.3, 1.0 - vTextureObjectCoord.y / 0.3);\n"
          + "      outc = texture2D(uSeg, p).rgb;\n"
          + "    }\n"
          + "  }\n"
          + "  gl_FragColor = vec4(outc, 1.0);\n"
          + "}\n";

  // X, Y, Z, U, V (same layout RootEncoder's own filters use)
  private final float[] squareVertexDataFilter = {
      -1f, -1f, 0f, 0f, 0f, // bottom left
      1f, -1f, 0f, 1f, 0f, // bottom right
      -1f, 1f, 0f, 0f, 1f, // top left
      1f, 1f, 0f, 1f, 1f, // top right
  };

  // Coordinates for the background and mask pictures (picture top = screen top)
  private final float[] objectCoords = {
      0f, 1f, // bottom left
      1f, 1f, // bottom right
      0f, 0f, // top left
      1f, 0f, // top right
  };

  private int program = -1;
  private int aPositionHandle = -1;
  private int aTextureHandle = -1;
  private int aTextureObjectHandle = -1;
  private int uMVPMatrixHandle = -1;
  private int uSTMatrixHandle = -1;
  private int uSamplerHandle = -1;
  private int uBackgroundHandle = -1;
  private int uMaskHandle = -1;
  private int uSegHandle = -1;
  private int uDebugHandle = -1;
  private int uSTFragHandle = -1;

  /** Picture-in-picture: still picture full frame, camera in a small corner box. */
  public static final int MODE_PIP = 3;

  /** Background switched off: plain camera picture, and the AI is not run. */
  public static final int MODE_OFF = 0;
  /** Background on: the person stays, everything else is the background picture. */
  public static final int MODE_BACKGROUND = 1;
  /** TEMPORARY test view: camera picture, red tint where the AI sees a person. */
  public static final int MODE_DEBUG = 2;

  private volatile int mode = MODE_OFF;

  /** Switch between MODE_OFF, MODE_BACKGROUND and MODE_DEBUG. Safe from any thread. */
  public void setMode(int newMode) {
    mode = newMode;
  }

  public int getMode() {
    return mode;
  }

  private final FloatBuffer objectVertex;
  private final TextureLoader textureLoader = new TextureLoader();

  private int backgroundTex = -1;
  private int maskTex = -1;

  private final Object lock = new Object();
  private Bitmap pendingBackground = null;
  private Bitmap pendingMask = null;
  private int maskW = 0;
  private int maskH = 0;

  // ---- person segmentation (part 2) ----
  private static final String TAG = "BGMASK";
  private static final int SEG_SIZE = 256;          // size of the small picture sent to the AI
  private static final long SEG_MIN_INTERVAL_MS = 66; // at most ~15 AI updates per second

  private static final String COPY_VERTEX_SHADER =
      "attribute vec4 aPosition;\n"
          + "attribute vec4 aTextureCoord;\n"
          + "uniform mat4 uMVPMatrix;\n"
          + "uniform mat4 uSTMatrix;\n"
          + "varying vec2 vTextureCoord;\n"
          + "void main() {\n"
          + "  gl_Position = uMVPMatrix * aPosition;\n"
          + "  vTextureCoord = (uSTMatrix * aTextureCoord).xy;\n"
          + "}\n";

  private static final String COPY_FRAGMENT_SHADER =
      "precision mediump float;\n"
          + "uniform sampler2D uSampler;\n"
          + "varying vec2 vTextureCoord;\n"
          + "void main() {\n"
          + "  gl_FragColor = vec4(texture2D(uSampler, vTextureCoord).rgb, 1.0);\n"
          + "}\n";

  private volatile PersonMaskSegmenter personSegmenter = null;
  private int copyProgram = -1;
  private int copyPositionHandle = -1;
  private int copyTextureHandle = -1;
  private int copyMVPHandle = -1;
  private int copySTHandle = -1;
  private int copySamplerHandle = -1;
  private int segFbo = -1;
  private int segTex = -1;
  private ByteBuffer segReadBuffer = null;
  private long lastSegNanos = 0;

  public BackgroundMaskFilterRender() {
    squareVertex = ByteBuffer.allocateDirect(squareVertexDataFilter.length * FLOAT_SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer();
    squareVertex.put(squareVertexDataFilter).position(0);

    objectVertex = ByteBuffer.allocateDirect(objectCoords.length * FLOAT_SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer();
    objectVertex.put(objectCoords).position(0);

    Matrix.setIdentityM(MVPMatrix, 0);
    Matrix.setIdentityM(STMatrix, 0);
  }

  /** The picture shown behind the person. The bitmap is consumed (recycled) after upload. */
  public void setBackground(Bitmap bitmap) {
    if (bitmap == null) return;
    synchronized (lock) {
      pendingBackground = bitmap;
    }
  }

  /** White = keep camera (person), black = show background. Consumed after upload. */
  public void setMask(Bitmap bitmap) {
    if (bitmap == null) return;
    synchronized (lock) {
      pendingMask = bitmap;
    }
  }

  /**
   * Makes the mask follow the person using AI. Safe to call from the UI thread, before or
   * after streaming starts. Until the first AI result arrives the whole camera picture is shown.
   */
  public void enablePersonSegmentation() {
    if (personSegmenter != null) return;
    Bitmap white = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
    white.eraseColor(Color.WHITE);
    setMask(white);
    personSegmenter = new PersonMaskSegmenter(new PersonMaskSegmenter.Listener() {
      @Override
      public void onMask(Bitmap mask) {
        setMask(mask);
      }
    });
  }

  @Override
  protected void initGlFilter(Context context) {
    program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
    aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition");
    aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord");
    aTextureObjectHandle = GLES20.glGetAttribLocation(program, "aTextureObjectCoord");
    uMVPMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix");
    uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix");
    uSamplerHandle = GLES20.glGetUniformLocation(program, "uSampler");
    uBackgroundHandle = GLES20.glGetUniformLocation(program, "uBackground");
    uMaskHandle = GLES20.glGetUniformLocation(program, "uMask");
    uSegHandle = GLES20.glGetUniformLocation(program, "uSeg");
    uDebugHandle = GLES20.glGetUniformLocation(program, "uDebug");
    uSTFragHandle = GLES20.glGetUniformLocation(program, "uSTFrag");
  }

  @Override
  protected void drawFilter() {
    // Part 2: grab a small copy of the camera picture for the AI (before our own drawing setup).
    PersonMaskSegmenter segmenter = personSegmenter;
    if (segmenter != null && mode != MODE_OFF) {
      try {
        captureForSegmentation(segmenter);
      } catch (Exception e) {
        Log.e(TAG, "capture failed", e);
      }
    }

    Bitmap bg;
    Bitmap mask;
    synchronized (lock) {
      bg = pendingBackground;
      pendingBackground = null;
      mask = pendingMask;
      pendingMask = null;
    }
    if (bg != null) backgroundTex = replaceTexture(backgroundTex, bg);
    if (mask != null) maskTex = updateMaskTexture(maskTex, mask);

    GLES20.glUseProgram(program);

    squareVertex.position(SQUARE_VERTEX_DATA_POS_OFFSET);
    GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false,
        SQUARE_VERTEX_DATA_STRIDE_BYTES, squareVertex);
    GLES20.glEnableVertexAttribArray(aPositionHandle);

    squareVertex.position(SQUARE_VERTEX_DATA_UV_OFFSET);
    GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false,
        SQUARE_VERTEX_DATA_STRIDE_BYTES, squareVertex);
    GLES20.glEnableVertexAttribArray(aTextureHandle);

    objectVertex.position(0);
    GLES20.glVertexAttribPointer(aTextureObjectHandle, 2, GLES20.GL_FLOAT, false,
        2 * FLOAT_SIZE_BYTES, objectVertex);
    GLES20.glEnableVertexAttribArray(aTextureObjectHandle);

    GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, MVPMatrix, 0);
    GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, STMatrix, 0);
    GLES20.glUniformMatrix4fv(uSTFragHandle, 1, false, STMatrix, 0);

    // unit 0: camera image from the previous stage
    GLES20.glUniform1i(uSamplerHandle, 0);
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousTexId);

    // unit 1: background picture
    GLES20.glUniform1i(uBackgroundHandle, 1);
    GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, Math.max(backgroundTex, 0));

    // unit 2: mask
    GLES20.glUniform1i(uMaskHandle, 2);
    GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, Math.max(maskTex, 0));

    // unit 3: the small picture given to the AI (debug view only)
    GLES20.glUniform1i(uSegHandle, 3);
    GLES20.glActiveTexture(GLES20.GL_TEXTURE3);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, Math.max(segTex, 0));
    int m = mode;
    GLES20.glUniform1f(uDebugHandle, m == MODE_PIP ? 3f : (m == MODE_DEBUG ? 1f : (m == MODE_OFF ? 2f : 0f)));
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
  }

  @Override
  protected void disableResources() {
    GlUtil.disableResources(aTextureHandle, aTextureObjectHandle, aPositionHandle);
  }

  @Override
  public void release() {
    PersonMaskSegmenter segmenter = personSegmenter;
    personSegmenter = null;
    if (segmenter != null) segmenter.close();
    GLES20.glDeleteProgram(program);
    if (copyProgram > 0) GLES20.glDeleteProgram(copyProgram);
    copyProgram = -1;
    if (segFbo > 0) GLES20.glDeleteFramebuffers(1, new int[] { segFbo }, 0);
    segFbo = -1;
    deleteTexture(segTex);
    segTex = -1;
    deleteTexture(backgroundTex);
    deleteTexture(maskTex);
    backgroundTex = -1;
    maskTex = -1;
  }

  private int replaceTexture(int oldTexture, Bitmap bitmap) {
    deleteTexture(oldTexture);
    int[] ids = textureLoader.load(new Bitmap[] { bitmap });
    return ids[0];
  }

  /** Replaces the mask picture. Same-size pictures are copied into the existing texture. */
  private int updateMaskTexture(int oldTexture, Bitmap bitmap) {
    if (oldTexture > 0 && bitmap.getWidth() == maskW && bitmap.getHeight() == maskH) {
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, oldTexture);
      GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap);
      bitmap.recycle();
      return oldTexture;
    }
    maskW = bitmap.getWidth();
    maskH = bitmap.getHeight();
    return replaceTexture(oldTexture, bitmap);
  }

  /**
   * Draws the camera picture (exactly as this filter would) into a 256x256 texture, reads it
   * back and hands it to the AI. Skips if the AI is still busy or it is too soon.
   */
  private void captureForSegmentation(PersonMaskSegmenter segmenter) {
    if (segmenter.isBusy()) return;
    long now = System.nanoTime();
    if ((now - lastSegNanos) / 1000000L < SEG_MIN_INTERVAL_MS) return;
    lastSegNanos = now;

    if (copyProgram <= 0) {
      copyProgram = GlUtil.createProgram(COPY_VERTEX_SHADER, COPY_FRAGMENT_SHADER);
      copyPositionHandle = GLES20.glGetAttribLocation(copyProgram, "aPosition");
      copyTextureHandle = GLES20.glGetAttribLocation(copyProgram, "aTextureCoord");
      copyMVPHandle = GLES20.glGetUniformLocation(copyProgram, "uMVPMatrix");
      copySTHandle = GLES20.glGetUniformLocation(copyProgram, "uSTMatrix");
      copySamplerHandle = GLES20.glGetUniformLocation(copyProgram, "uSampler");
    }
    if (segFbo <= 0) {
      int[] fbo = new int[1];
      int[] tex = new int[1];
      GLES20.glGenFramebuffers(1, fbo, 0);
      GLES20.glGenTextures(1, tex, 0);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
      GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SEG_SIZE, SEG_SIZE, 0,
          GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
      GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
          GLES20.GL_TEXTURE_2D, tex[0], 0);
      int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
      if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
        Log.e(TAG, "segmentation framebuffer incomplete: " + status);
      }
      segFbo = fbo[0];
      segTex = tex[0];
      segReadBuffer = ByteBuffer.allocateDirect(SEG_SIZE * SEG_SIZE * 4)
          .order(ByteOrder.nativeOrder());
    }

    // Remember where the normal drawing was going so we can put it back.
    int[] prevFbo = new int[1];
    int[] prevViewport = new int[4];
    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0);
    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0);

    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, segFbo);
    GLES20.glViewport(0, 0, SEG_SIZE, SEG_SIZE);
    GLES20.glUseProgram(copyProgram);

    squareVertex.position(SQUARE_VERTEX_DATA_POS_OFFSET);
    GLES20.glVertexAttribPointer(copyPositionHandle, 3, GLES20.GL_FLOAT, false,
        SQUARE_VERTEX_DATA_STRIDE_BYTES, squareVertex);
    GLES20.glEnableVertexAttribArray(copyPositionHandle);
    squareVertex.position(SQUARE_VERTEX_DATA_UV_OFFSET);
    GLES20.glVertexAttribPointer(copyTextureHandle, 2, GLES20.GL_FLOAT, false,
        SQUARE_VERTEX_DATA_STRIDE_BYTES, squareVertex);
    GLES20.glEnableVertexAttribArray(copyTextureHandle);

    GLES20.glUniformMatrix4fv(copyMVPHandle, 1, false, MVPMatrix, 0);
    GLES20.glUniformMatrix4fv(copySTHandle, 1, false, STMatrix, 0);
    GLES20.glUniform1i(copySamplerHandle, 0);
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousTexId);

    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

    segReadBuffer.clear();
    GLES20.glReadPixels(0, 0, SEG_SIZE, SEG_SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
        segReadBuffer);

    GLES20.glDisableVertexAttribArray(copyPositionHandle);
    GLES20.glDisableVertexAttribArray(copyTextureHandle);
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0]);
    GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);

    // GL rows start at the bottom; the AI wants the picture upright, so flip while copying.
    int[] pixels = new int[SEG_SIZE * SEG_SIZE];
    for (int y = 0; y < SEG_SIZE; y++) {
      int srcRow = SEG_SIZE - 1 - y;
      for (int x = 0; x < SEG_SIZE; x++) {
        int i = (srcRow * SEG_SIZE + x) * 4;
        int r = segReadBuffer.get(i) & 0xFF;
        int g = segReadBuffer.get(i + 1) & 0xFF;
        int b = segReadBuffer.get(i + 2) & 0xFF;
        pixels[y * SEG_SIZE + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
      }
    }
    Bitmap small = Bitmap.createBitmap(SEG_SIZE, SEG_SIZE, Bitmap.Config.ARGB_8888);
    small.setPixels(pixels, 0, SEG_SIZE, 0, 0, SEG_SIZE, SEG_SIZE);
    segmenter.submit(small);
  }

  private void deleteTexture(int texture) {
    if (texture > 0) {
      GLES20.glDeleteTextures(1, new int[] { texture }, 0);
    }
  }

  // ---------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------

  /**
   * Loads a picture from the app's assets folder, scaled down if wider than maxWidth.
   * Returns null if it can't be loaded.
   */
  public static Bitmap loadFromAssets(Context context, String assetName, int maxWidth) {
    try (InputStream in = context.getAssets().open(assetName)) {
      Bitmap bitmap = BitmapFactory.decodeStream(in);
      if (bitmap == null) return null;
      if (bitmap.getWidth() > maxWidth) {
        int newHeight = Math.round(bitmap.getHeight() * (maxWidth / (float) bitmap.getWidth()));
        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, maxWidth, newHeight, true);
        if (scaled != bitmap) bitmap.recycle();
        bitmap = scaled;
      }
      return bitmap;
    } catch (IOException e) {
      return null;
    }
  }

  /**
   * Loads a picture the person chose from the phone (content Uri). Fixes the photo's rotation,
   * centre-crops it to 16:9 so it is not stretched, and scales it to maxWidth.
   * Returns null if it can't be loaded.
   */
  public static Bitmap loadFromUri(Context context, android.net.Uri uri, int maxWidth) {
    try {
      int rotation = 0;
      try (InputStream exifIn = context.getContentResolver().openInputStream(uri)) {
        if (exifIn != null) {
          android.media.ExifInterface exif = new android.media.ExifInterface(exifIn);
          int o = exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
              android.media.ExifInterface.ORIENTATION_NORMAL);
          if (o == android.media.ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
          else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
          else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
        }
      } catch (Exception ignored) {
      }

      BitmapFactory.Options bounds = new BitmapFactory.Options();
      bounds.inJustDecodeBounds = true;
      try (InputStream in = context.getContentResolver().openInputStream(uri)) {
        if (in == null) return null;
        BitmapFactory.decodeStream(in, null, bounds);
      }
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
      int sample = 1;
      while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxWidth * 2) sample *= 2;

      BitmapFactory.Options opts = new BitmapFactory.Options();
      opts.inSampleSize = sample;
      Bitmap src;
      try (InputStream in = context.getContentResolver().openInputStream(uri)) {
        if (in == null) return null;
        src = BitmapFactory.decodeStream(in, null, opts);
      }
      if (src == null) return null;

      if (rotation != 0) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        m.postRotate(rotation);
        Bitmap rotated = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
        if (rotated != src) src.recycle();
        src = rotated;
      }

      // centre-crop to 16:9
      float target = 16f / 9f;
      int cw = src.getWidth();
      int ch = src.getHeight();
      if (cw / (float) ch > target) {
        cw = Math.round(ch * target);
      } else {
        ch = Math.round(cw / target);
      }
      int x = (src.getWidth() - cw) / 2;
      int y = (src.getHeight() - ch) / 2;
      Bitmap cropped = Bitmap.createBitmap(src, x, y, cw, ch);
      if (cropped != src) src.recycle();

      int outW = Math.min(maxWidth, cropped.getWidth());
      int outH = Math.round(outW * 9f / 16f);
      Bitmap scaled = Bitmap.createScaledBitmap(cropped, outW, outH, true);
      if (scaled != cropped) cropped.recycle();
      return scaled;
    } catch (Exception | OutOfMemoryError e) {
      Log.e(TAG, "loadFromUri failed", e);
      return null;
    }
  }

  /** A soft white oval on black, standing in for the person mask during the part 1 test. */
  public static Bitmap makeTestOvalMask() {
    int w = 256;
    int h = 256;
    Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bitmap);
    canvas.drawColor(Color.BLACK);
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setColor(Color.WHITE);
    paint.setMaskFilter(new BlurMaskFilter(14f, BlurMaskFilter.Blur.NORMAL));
    canvas.drawOval(new RectF(w * 0.32f, h * 0.17f, w * 0.68f, h * 1.05f), paint);
    return bitmap;
  }
}
