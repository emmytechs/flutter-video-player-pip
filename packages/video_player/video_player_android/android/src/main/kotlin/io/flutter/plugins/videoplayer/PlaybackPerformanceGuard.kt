// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
package io.flutter.plugins.videoplayer

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Lowers the maximum video quality when the device cannot decode the current quality in time.
 *
 * When a phone cannot keep up with a high-bitrate rendition (typically a 1080p stream that has
 * fallen back to a software decoder), ExoPlayer drops frames and the audio track runs dry. Viewers
 * hear crackle and see the voice run ahead of the picture. A lower quality fixes both, so this
 * listener caps the track selector's maximum video size, as decided by [QualityStepDown]:
 * - at 720p as soon as a software video decoder is in use; and
 * - one step lower (720p, 480p, 360p) whenever, within 10 seconds of steady playback, at least 30
 *   frames drop or the audio track underruns three times while data is still buffered (so a
 *   network stall does not count).
 *
 * It only acts on adaptive streams with lower renditions to switch to, and never raises quality
 * again for the lifetime of the player.
 */
@UnstableApi
internal class PlaybackPerformanceGuard
private constructor(
    private val player: ExoPlayer,
    private val trackSelector: DefaultTrackSelector
) : AnalyticsListener {
  private val stepDown = QualityStepDown()
  private val handler = Handler(Looper.getMainLooper())

  private var videoMimeType: String? = null
  private var lastDroppedFrames = 0
  private var pendingDroppedFrames = 0
  private var pendingUnderruns = 0
  private var hasBeenReady = false
  private var released = false

  private val sampler: Runnable =
      object : Runnable {
        override fun run() {
          if (released) {
            return
          }
          sample()
          handler.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
      }

  fun release() {
    released = true
    handler.removeCallbacks(sampler)
    player.removeAnalyticsListener(this)
  }

  private fun sample() {
    player.videoDecoderCounters?.let { counters ->
      counters.ensureUpdated()
      pendingDroppedFrames += max(0, counters.droppedBufferCount - lastDroppedFrames)
      lastDroppedFrames = counters.droppedBufferCount
    }
    // An overloaded device rebuffers for a moment every second or so. Keep what was counted
    // meanwhile and report it at the next sample taken while playing.
    if (!player.isPlaying || player.playbackState != Player.STATE_READY) {
      return
    }
    val dropped = pendingDroppedFrames
    val underruns = pendingUnderruns
    pendingDroppedFrames = 0
    pendingUnderruns = 0

    val format = player.videoFormat
    val shortSide = if (format == null) 0 else min(format.width, format.height)
    apply(
        stepDown.onSample(SystemClock.elapsedRealtime(), shortSide, dropped, underruns),
        String.format(
            Locale.US,
            "struggling at %dp (dropped frames and audio underruns over the last 10 s)",
            shortSide))
  }

  private fun apply(cap: Int, reason: String) {
    if (cap == QualityStepDown.NO_CHANGE) {
      return
    }
    val longSide = QualityStepDown.longSideFor(cap)
    trackSelector.setParameters(
        trackSelector.buildUponParameters().setMaxVideoSize(longSide, longSide))
    Log.i(TAG, "Capping video quality at ${cap}p: $reason")
  }

  private fun isSoftwareDecoder(decoderName: String): Boolean {
    // The first decoder is reported before the format it decodes, so the common video types are
    // looked up as well.
    val mimeTypes =
        listOf(
            videoMimeType,
            MimeTypes.VIDEO_H264,
            MimeTypes.VIDEO_H265,
            MimeTypes.VIDEO_VP9,
            MimeTypes.VIDEO_AV1)
    for (mimeType in mimeTypes) {
      if (mimeType == null) {
        continue
      }
      try {
        val infos = MediaCodecUtil.getDecoderInfos(mimeType, false, false)
        infos
            .firstOrNull { it.name == decoderName }
            ?.let {
              return it.softwareOnly
            }
      } catch (ignored: MediaCodecUtil.DecoderQueryException) {
        // Try the next type, then fall back to the name below.
      }
    }
    val name = decoderName.lowercase(Locale.US)
    return name.startsWith("omx.google.") ||
        name.startsWith("c2.android.") ||
        name.startsWith("c2.google.") ||
        name.startsWith("omx.ffmpeg.")
  }

  override fun onVideoInputFormatChanged(
      eventTime: AnalyticsListener.EventTime,
      format: Format,
      decoderReuseEvaluation: DecoderReuseEvaluation?
  ) {
    videoMimeType = format.sampleMimeType
  }

  override fun onVideoDecoderInitialized(
      eventTime: AnalyticsListener.EventTime,
      decoderName: String,
      initializedTimestampMs: Long,
      initializationDurationMs: Long
  ) {
    if (isSoftwareDecoder(decoderName)) {
      apply(
          stepDown.onSoftwareDecoder(SystemClock.elapsedRealtime()),
          "software video decoder $decoderName")
    }
  }

  override fun onAudioUnderrun(
      eventTime: AnalyticsListener.EventTime,
      bufferSize: Int,
      bufferSizeMs: Long,
      elapsedSinceLastFeedMs: Long
  ) {
    if (player.playbackState == Player.STATE_READY &&
        player.totalBufferedDuration >= MIN_BUFFERED_FOR_DEVICE_UNDERRUN_MS) {
      pendingUnderruns++
    }
  }

  override fun onPositionDiscontinuity(
      eventTime: AnalyticsListener.EventTime,
      oldPosition: Player.PositionInfo,
      newPosition: Player.PositionInfo,
      reason: Int
  ) {
    if (reason == Player.DISCONTINUITY_REASON_SEEK ||
        reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
      settle()
    }
  }

  override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
    // Joining the stream drops a few late frames. Later rebuffers are not reset here: an
    // overloaded device rebuffers constantly, and that is exactly what should be counted.
    if (state == Player.STATE_READY && !hasBeenReady) {
      hasBeenReady = true
      settle()
    }
  }

  private fun settle() {
    pendingDroppedFrames = 0
    pendingUnderruns = 0
    stepDown.onDiscontinuity(SystemClock.elapsedRealtime())
  }

  companion object {
    private const val TAG = "VideoPlayerQuality"
    private const val SAMPLE_INTERVAL_MS = 2_000L

    /** Underruns with less than this buffered are caused by the network, not by the device. */
    private const val MIN_BUFFERED_FOR_DEVICE_UNDERRUN_MS = 2_000L

    fun attach(player: ExoPlayer, trackSelector: DefaultTrackSelector): PlaybackPerformanceGuard {
      val guard = PlaybackPerformanceGuard(player, trackSelector)
      player.addAnalyticsListener(guard)
      guard.handler.postDelayed(guard.sampler, SAMPLE_INTERVAL_MS)
      return guard
    }
  }
}
