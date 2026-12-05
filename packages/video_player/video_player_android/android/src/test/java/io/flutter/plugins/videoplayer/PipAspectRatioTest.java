// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.util.Rational;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class PipAspectRatioTest {
  // The aspect ratios Android accepts for picture-in-picture, inclusive.
  private static final float ANDROID_MAX = 2.39f;
  private static final float ANDROID_MIN = 1 / 2.39f;

  @Test
  public void keepsShapesAndroidAccepts() {
    assertEquals(new Rational(16, 9), PipAspectRatio.of(1920, 1080));
    assertEquals(new Rational(9, 16), PipAspectRatio.of(1080, 1920));
    assertEquals(new Rational(1, 1), PipAspectRatio.of(720, 720));
    assertEquals(new Rational(4, 3), PipAspectRatio.of(640, 480));
    // 2.35:1, the widest common cinema shape.
    assertEquals(new Rational(1920, 817), PipAspectRatio.of(1920, 817));
  }

  @Test
  public void limitsWiderShapes() {
    assertEquals(new Rational(238, 100), PipAspectRatio.of(1920, 800));
    assertEquals(new Rational(238, 100), PipAspectRatio.of(1200, 400));
    assertEquals(new Rational(238, 100), PipAspectRatio.of(Integer.MAX_VALUE, 1));
  }

  @Test
  public void limitsTallerShapes() {
    assertEquals(new Rational(100, 238), PipAspectRatio.of(800, 1920));
    assertEquals(new Rational(100, 238), PipAspectRatio.of(400, 1200));
    assertEquals(new Rational(100, 238), PipAspectRatio.of(1, Integer.MAX_VALUE));
  }

  @Test
  public void alwaysWithinWhatAndroidAccepts() {
    int[][] sizes = {
      {1920, 1080}, {1080, 1920}, {1920, 800}, {800, 1920}, {1200, 400}, {400, 1200},
      {1920, 803}, {803, 1920}, {1, 1}, {Integer.MAX_VALUE, 1}, {1, Integer.MAX_VALUE},
    };
    for (int[] size : sizes) {
      float ratio = PipAspectRatio.of(size[0], size[1]).floatValue();
      assertTrue(
          size[0] + "x" + size[1] + " gives " + ratio,
          ratio <= ANDROID_MAX && ratio >= ANDROID_MIN);
    }
  }
}
