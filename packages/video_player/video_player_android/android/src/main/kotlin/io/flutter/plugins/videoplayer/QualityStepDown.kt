// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
package io.flutter.plugins.videoplayer

import androidx.annotation.VisibleForTesting
import kotlin.math.ceil
import kotlin.math.min

/**
 * Decides when to lower the maximum video quality because the device cannot keep up.
 *
 * This holds the decision logic only, so it can be unit tested without a player.
 * [PlaybackPerformanceGuard] feeds it what the player reports and applies the caps it returns.
 *
 * A cap is a quality step such as 720 (720p). It applies to the shorter side of the picture, so it
 * works for portrait video too. Caps only ever go down for the lifetime of a player, so quality
 * never flaps between steps.
 */
internal class QualityStepDown {
  private class Sample(val timeMs: Long, val droppedFrames: Int, val underruns: Int)

  private val samples = ArrayDeque<Sample>()
  private var cap = Int.MAX_VALUE
  private var settleUntilMs = 0L
  private var lastCapMs = Long.MIN_VALUE / 2

  /** The current cap, or [Int.MAX_VALUE] when quality is not capped. */
  fun cap(): Int = cap

  /**
   * Called when the video decoder in use is a software decoder.
   *
   * Software decoding of anything above 720p is what overloads low-end phones, so this caps at
   * 720p straight away rather than waiting for frames to drop.
   *
   * @return the new cap, or [NO_CHANGE].
   */
  fun onSoftwareDecoder(nowMs: Long): Int = capTo(STEPS[0], nowMs)

  /** Called after a seek or rebuffer: the next few seconds are not representative. */
  fun onDiscontinuity(nowMs: Long) {
    settleUntilMs = nowMs + SETTLE_MS
    samples.clear()
  }

  /**
   * Called every couple of seconds while playing steadily.
   *
   * @param nowMs the current time.
   * @param videoShortSide the shorter side of the video now playing, or 0 if unknown.
   * @param droppedFrames frames dropped since the previous sample.
   * @param underruns audio underruns since the previous sample that happened with data buffered.
   * @return the new cap, or [NO_CHANGE].
   */
  fun onSample(nowMs: Long, videoShortSide: Int, droppedFrames: Int, underruns: Int): Int {
    if (nowMs < settleUntilMs) {
      return NO_CHANGE
    }
    samples.addLast(Sample(nowMs, droppedFrames, underruns))
    while (samples.isNotEmpty() && nowMs - samples.first().timeMs > WINDOW_MS) {
      samples.removeFirst()
    }

    val dropped = samples.sumOf { it.droppedFrames }
    val underrun = samples.sumOf { it.underruns }
    if (dropped < DROPPED_FRAMES_LIMIT && underrun < UNDERRUN_LIMIT) {
      return NO_CHANGE
    }
    if (nowMs - lastCapMs < COOLDOWN_MS) {
      return NO_CHANGE
    }

    val current = if (videoShortSide > 0) min(videoShortSide, cap) else cap
    for (step in STEPS) {
      if (step < current) {
        return capTo(step, nowMs)
      }
    }
    return NO_CHANGE
  }

  private fun capTo(newCap: Int, nowMs: Long): Int {
    if (newCap >= cap) {
      return NO_CHANGE
    }
    cap = newCap
    lastCapMs = nowMs
    samples.clear()
    return newCap
  }

  companion object {
    /** Quality steps to move down through, highest first. */
    @VisibleForTesting @JvmField val STEPS = intArrayOf(720, 480, 360)

    /** How far back samples are counted. */
    @VisibleForTesting const val WINDOW_MS = 10_000L

    /** Dropped frames within [WINDOW_MS] that count as struggling (10% at 30 fps). */
    @VisibleForTesting const val DROPPED_FRAMES_LIMIT = 30

    /** Audio underruns within [WINDOW_MS] that count as struggling. */
    @VisibleForTesting const val UNDERRUN_LIMIT = 3

    /** Minimum time between two steps, so a lower quality has a chance to settle. */
    @VisibleForTesting const val COOLDOWN_MS = 15_000L

    /** Time ignored after a seek or rebuffer, when dropping late frames is normal. */
    @VisibleForTesting const val SETTLE_MS = 3_000L

    /** Returned when the cap does not change. */
    const val NO_CHANGE = -1

    /** The longest side allowed for a cap, assuming 16:9: 720 → 1280, 480 → 854, 360 → 640. */
    @JvmStatic fun longSideFor(cap: Int): Int = ceil(cap * 16 / 9.0).toInt()
  }
}
