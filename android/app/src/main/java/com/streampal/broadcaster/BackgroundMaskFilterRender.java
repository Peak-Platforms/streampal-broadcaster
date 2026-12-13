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
import android.opengl.Matrix;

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
 * Part 1: the mask is a fixed test oval (no AI).
 * Part 2 (later): the mask will come from person segmentation.
 */
public class BackgroundMaskFilterRender extends BaseFilterRender {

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
          + "varying vec2 vTextureCoord;\n"
          + "varying vec2 vTextureObjectCoord;\n"
          + "void main() {\n"
          + "  vec4 cam = texture2D(uSampler, vTextureCoord);\n"
          + "  vec4 bg = texture2D(uBackground, vTextureObjectCoord);\n"
          + "  float m = texture2D(uMask, vTextureObjectCoord).r;\n"
          + "  gl_FragColor = vec4(mix(bg.rgb, cam.rgb, m), 1.0);\n"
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

  private final FloatBuffer objectVertex;
  private final TextureLoader textureLoader = new TextureLoader();

  private int backgroundTex = -1;
  private int maskTex = -1;

  private final Object lock = new Object();
  private Bitmap pendingBackground = null;
  private Bitmap pendingMask = null;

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
  }

  @Override
  protected void drawFilter() {
    Bitmap bg;
    Bitmap mask;
    synchronized (lock) {
      bg = pendingBackground;
      pendingBackground = null;
      mask = pendingMask;
      pendingMask = null;
    }
    if (bg != null) backgroundTex = replaceTexture(backgroundTex, bg);
    if (mask != null) maskTex = replaceTexture(maskTex, mask);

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
  }

  @Override
  protected void disableResources() {
    GlUtil.disableResources(aTextureHandle, aTextureObjectHandle, aPositionHandle);
  }

  @Override
  public void release() {
    GLES20.glDeleteProgram(program);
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
    canvas.drawOval(new RectF(w * 0.26f, h * 0.04f, w * 0.74f, h * 1.10f), paint);
    return bitmap;
  }
}
