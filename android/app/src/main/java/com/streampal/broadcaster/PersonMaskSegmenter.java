package com.streampal.broadcaster;

import android.graphics.Bitmap;
import android.util.Log;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Finds the person in a small camera picture (Google ML Kit selfie segmenter, model is built in).
 *
 * Give it a small upright picture with submit(). When the result is ready it calls the listener
 * with a mask picture: white = person, black = background. Runs off the main and GL threads.
 * Only one picture is worked on at a time; check isBusy() before submitting the next.
 */
public class PersonMaskSegmenter {

  private static final String TAG = "BGMASK";

  /** Receives each finished mask. Called on a background thread. The listener owns the bitmap. */
  public interface Listener {
    void onMask(Bitmap mask);
  }

  // How much of each new result is mixed into the running result (1.0 = no smoothing).
  private static final float SMOOTH_NEW = 0.9f;
  private static final float SMOOTH_FALL = 0.5f;
  // Confidence below LOW becomes background, above HIGH becomes person, in between is a soft edge.
  private static final float LOW = 0.25f;
  private static final float HIGH = 0.55f;

  private final Listener listener;
  private final Segmenter segmenter;
  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private final AtomicBoolean busy = new AtomicBoolean(false);
  private volatile boolean closed = false;

  private float[] smooth = null;
  private int[] pixels = null;

  public PersonMaskSegmenter(Listener listener) {
    this.listener = listener;
    SelfieSegmenterOptions options = new SelfieSegmenterOptions.Builder()
        .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
        .enableRawSizeMask()
        .build();
    segmenter = Segmentation.getClient(options);
  }

  public boolean isBusy() {
    return busy.get();
  }

  /** Takes ownership of the bitmap (it is recycled when finished). */
  public void submit(final Bitmap upright) {
    if (closed || !busy.compareAndSet(false, true)) {
      upright.recycle();
      return;
    }
    try {
      InputImage image = InputImage.fromBitmap(upright, 0);
      segmenter.process(image).addOnCompleteListener(executor, task -> {
        try {
          if (task.isSuccessful() && !closed) {
            convert(task.getResult());
          } else if (!task.isSuccessful()) {
            Log.w(TAG, "segmentation failed", task.getException());
          }
        } catch (Exception e) {
          Log.e(TAG, "mask conversion failed", e);
        } finally {
          upright.recycle();
          busy.set(false);
        }
      });
    } catch (Exception e) {
      Log.e(TAG, "submit failed", e);
      upright.recycle();
      busy.set(false);
    }
  }

  private void convert(SegmentationMask mask) {
    int w = mask.getWidth();
    int h = mask.getHeight();
    int count = w * h;
    if (smooth == null || smooth.length != count) {
      smooth = new float[count];
      pixels = new int[count];
    }
    ByteBuffer buffer = mask.getBuffer();
    buffer.rewind();
    for (int i = 0; i < count; i++) {
      float c = buffer.getFloat();
      float rate = (c > smooth[i]) ? SMOOTH_NEW : SMOOTH_FALL;
      smooth[i] += (c - smooth[i]) * rate;
      float t = (smooth[i] - LOW) / (HIGH - LOW);
      if (t < 0f) t = 0f;
      if (t > 1f) t = 1f;
      t = t * t * (3f - 2f * t); // smoothstep
      int g = (int) (t * 255f + 0.5f);
      pixels[i] = 0xFF000000 | (g << 16) | (g << 8) | g;
    }
    Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    out.setPixels(pixels, 0, w, 0, 0, w, h);
    listener.onMask(out);
  }

  public void close() {
    closed = true;
    try {
      segmenter.close();
    } catch (Exception ignored) {
    }
    executor.shutdown();
  }
}
