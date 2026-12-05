// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.videoplayer;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Unit tests for {@link QualityStepDown}. */
public class QualityStepDownTest {
  private static final int NONE = QualityStepDown.NO_CHANGE;

  @Test
  public void softwareDecoderCapsAt720pOnce() {
    QualityStepDown stepDown = new QualityStepDown();

    assertEquals(720, stepDown.onSoftwareDecoder(0));
    assertEquals(NONE, stepDown.onSoftwareDecoder(1_000));
    assertEquals(720, stepDown.cap());
  }

  @Test
  public void occasionalDropsDoNotLowerQuality() {
    QualityStepDown stepDown = new QualityStepDown();

    // 4 dropped frames every 2 s (the 720p run on a throttled emulator) stays under the limit.
    for (long t = 0; t <= 60_000; t += 2_000) {
      assertEquals(NONE, stepDown.onSample(t, 1080, 4, 0));
    }
    assertEquals(Integer.MAX_VALUE, stepDown.cap());
  }

  @Test
  public void sustainedDropsStepDownOneLevel() {
    QualityStepDown stepDown = new QualityStepDown();

    assertEquals(NONE, stepDown.onSample(0, 1080, 10, 0));
    assertEquals(NONE, stepDown.onSample(2_000, 1080, 10, 0));
    assertEquals(720, stepDown.onSample(4_000, 1080, 10, 0));
  }

  @Test
  public void repeatedUnderrunsStepDown() {
    QualityStepDown stepDown = new QualityStepDown();

    assertEquals(NONE, stepDown.onSample(0, 1080, 0, 2));
    assertEquals(720, stepDown.onSample(2_000, 1080, 0, 1));
  }

  @Test
  public void samplesOlderThanTheWindowAreForgotten() {
    QualityStepDown stepDown = new QualityStepDown();

    assertEquals(NONE, stepDown.onSample(0, 1080, 20, 2));
    // 12 s later the first sample is outside the 10 s window.
    assertEquals(NONE, stepDown.onSample(12_000, 1080, 20, 2));
  }

  @Test
  public void waitsForTheCooldownBeforeTheNextStep() {
    QualityStepDown stepDown = new QualityStepDown();

    assertEquals(720, stepDown.onSample(0, 1080, 40, 0));
    // Still struggling at 720p, but too soon after the last step.
    assertEquals(NONE, stepDown.onSample(2_000, 720, 40, 0));
    assertEquals(NONE, stepDown.onSample(10_000, 720, 40, 0));
    assertEquals(480, stepDown.onSample(16_000, 720, 40, 0));
    assertEquals(360, stepDown.onSample(32_000, 480, 40, 0));
    // Nothing lower than 360p.
    assertEquals(NONE, stepDown.onSample(48_000, 360, 40, 0));
    assertEquals(360, stepDown.cap());
  }

  @Test
  public void stepsBelowTheQualityActuallyPlaying() {
    QualityStepDown stepDown = new QualityStepDown();

    // Already at 480p (e.g. on a slow network): the next step down is 360p.
    assertEquals(360, stepDown.onSample(0, 480, 40, 0));
  }

  @Test
  public void ignoresTheSecondsAfterASeek() {
    QualityStepDown stepDown = new QualityStepDown();

    stepDown.onDiscontinuity(0);
    assertEquals(NONE, stepDown.onSample(1_000, 1080, 40, 3));
    assertEquals(NONE, stepDown.onSample(2_999, 1080, 40, 3));
    assertEquals(720, stepDown.onSample(3_000, 1080, 40, 0));
  }

  @Test
  public void portraitVideoUsesTheShortSide() {
    QualityStepDown stepDown = new QualityStepDown();

    // A 1080x1920 portrait video reports its short side.
    assertEquals(720, stepDown.onSample(0, 1080, 40, 0));
  }

  @Test
  public void longSideAssumes16By9() {
    assertEquals(1280, QualityStepDown.longSideFor(720));
    assertEquals(854, QualityStepDown.longSideFor(480));
    assertEquals(640, QualityStepDown.longSideFor(360));
  }
}
