// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
package io.flutter.plugins.videoplayer

import android.util.Rational

/**
 * The aspect ratio to give the picture-in-picture window for a video.
 *
 * Android only accepts picture-in-picture aspect ratios between 1:2.39 and 2.39:1. Outside that
 * range, entering picture-in-picture throws an IllegalArgumentException. On Android 8–11, where the
 * plugin enters picture-in-picture itself when the app goes to the background, that crashes the
 * app; on Android 12+ picture-in-picture silently fails to start. A video wider or taller than that
 * gets the nearest allowed shape instead, and is letterboxed in the window.
 */
internal object PipAspectRatio {
  // The widest ratio used, 2.38:1. Slightly inside Android's 2.39 so that float rounding in the
  // system's own check can never reject it.
  private const val LIMIT_NUMERATOR = 238
  private const val LIMIT_DENOMINATOR = 100

  /** The aspect ratio for a picture [width] by [height] pixels, both greater than zero. */
  @JvmStatic
  fun of(width: Int, height: Int): Rational {
    // Compared as Long so that large dimensions cannot overflow.
    if (width.toLong() * LIMIT_DENOMINATOR > height.toLong() * LIMIT_NUMERATOR) {
      return Rational(LIMIT_NUMERATOR, LIMIT_DENOMINATOR)
    }
    if (height.toLong() * LIMIT_DENOMINATOR > width.toLong() * LIMIT_NUMERATOR) {
      return Rational(LIMIT_DENOMINATOR, LIMIT_NUMERATOR)
    }
    return Rational(width, height)
  }
}
