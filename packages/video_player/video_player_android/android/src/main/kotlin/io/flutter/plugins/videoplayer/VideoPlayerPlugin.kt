// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
package io.flutter.plugins.videoplayer

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.util.LongSparseArray
import android.util.Rational
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.util.forEach
import androidx.core.util.isEmpty
import io.flutter.FlutterInjector
import io.flutter.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.FlutterPlugin.FlutterPluginBinding
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.PluginRegistry
import io.flutter.plugins.videoplayer.AndroidVideoPlayerApi.Companion.setUp
import io.flutter.plugins.videoplayer.VideoPlayerInstanceApi.Companion.setUp
import io.flutter.plugins.videoplayer.platformview.PlatformVideoViewFactory
import io.flutter.plugins.videoplayer.platformview.PlatformViewVideoPlayer
import io.flutter.plugins.videoplayer.texture.TextureVideoPlayer
import io.flutter.view.TextureRegistry
import io.flutter.view.TextureRegistry.SurfaceProducer

internal typealias PlatformViewPlayerConstructor =
    (
        context: Context,
        events: VideoPlayerCallbacks,
        asset: VideoAsset,
        options: VideoPlayerOptions) -> PlatformViewVideoPlayer

internal typealias TexturePlayerConstructor =
    (
        context: Context,
        events: VideoPlayerCallbacks,
        surfaceProducer: SurfaceProducer,
        asset: VideoAsset,
        options: VideoPlayerOptions) -> TextureVideoPlayer

/** Android platform implementation of the VideoPlayerPlugin. */
class VideoPlayerPlugin
/** Register this with the v2 embedding for the plugin to respond to lifecycle callbacks. */
: FlutterPlugin, AndroidVideoPlayerApi, ActivityAware {
  private val videoPlayers = LongSparseArray<VideoPlayer>()
  private var flutterState: FlutterState? = null
  private val sharedOptions = VideoPlayerOptions()
  private var nextPlayerIdentifier: Long = 1

  private var activity: Activity? = null
  private var activityPluginBinding: ActivityPluginBinding? = null
  private var activePipPlayer: VideoPlayer? = null
  private var pipActionReceiver: BroadcastReceiver? = null

  // Kept so the same instance can be removed again on detach.
  private val userLeaveHintListener = PluginRegistry.UserLeaveHintListener { onUserLeaveHint() }

  // VideoPlayer.PipDelegate is internal, so this public class cannot implement it directly.
  private val pipDelegate =
      object : VideoPlayer.PipDelegate {
        @RequiresApi(Build.VERSION_CODES.O)
        override fun enterPictureInPicture(
            player: VideoPlayer,
            aspectRatio: Rational,
            sourceRectHint: Rect?
        ) = this@VideoPlayerPlugin.enterPictureInPicture(player, aspectRatio, sourceRectHint)

        override fun onAutoStartPipEnabledChanged(player: VideoPlayer, enabled: Boolean) =
            this@VideoPlayerPlugin.onAutoStartPipEnabledChanged(player, enabled)

        override fun onPlayingStateChanged(player: VideoPlayer, isPlaying: Boolean) =
            this@VideoPlayerPlugin.onPlayingStateChanged(player, isPlaying)
      }

  private val createPlatformViewPlayer: PlatformViewPlayerConstructor
  private val createTexturePlayer: TexturePlayerConstructor

  constructor() : this(null, null)

  @VisibleForTesting
  internal constructor(
      createPlatformViewPlayer: PlatformViewPlayerConstructor?,
      createTexturePlayer: TexturePlayerConstructor?
  ) {
    this.createPlatformViewPlayer = createPlatformViewPlayer ?: PlatformViewVideoPlayer::create
    this.createTexturePlayer = createTexturePlayer ?: TextureVideoPlayer::create
  }

  override fun onAttachedToEngine(binding: FlutterPluginBinding) {
    val injector = FlutterInjector.instance()
    val flutterState =
        FlutterState(
            binding.applicationContext,
            binding.binaryMessenger,
            { asset: String -> injector.flutterLoader().getLookupKeyForAsset(asset) },
            { asset: String, packageName: String ->
              injector.flutterLoader().getLookupKeyForAsset(asset, packageName)
            },
            binding.textureRegistry)
    this.flutterState = flutterState
    flutterState.startListening(this, binding.binaryMessenger)

    binding.platformViewRegistry.registerViewFactory(
        "plugins.flutter.dev/video_player_android", PlatformVideoViewFactory(videoPlayers::get))
  }

  override fun onDetachedFromEngine(binding: FlutterPluginBinding) {
    if (flutterState == null) {
      Log.wtf(TAG, "Detached from the engine before registering to it.")
    }
    flutterState?.stopListening(binding.binaryMessenger)
    flutterState = null
    onDestroy()
  }

  private fun disposeAllPlayers() {
    // The PiP player goes with the others; do not leave auto-enter armed for it.
    if (activePipPlayer != null) {
      disarmAutoEnterPip()
    }
    videoPlayers.forEach { _, value -> value.dispose() }
    videoPlayers.clear()
  }

  // TODO(stuartmorgan): Fix the fact that this is called directly from an integration test, and
  //   make it private.
  @VisibleForTesting
  fun onDestroy() {
    // The whole FlutterView is being destroyed. Here we release resources acquired for all
    // instances
    // of VideoPlayer. Once https://github.com/flutter/flutter/issues/19358 is resolved this may
    // be replaced with just asserting that videoPlayers.isEmpty().
    // https://github.com/flutter/flutter/issues/20989 tracks this.
    disposeAllPlayers()
  }

  override fun initialize() {
    disposeAllPlayers()
  }

  override fun createForPlatformView(options: CreationOptions): Long {
    val flutterState =
        this.flutterState
            ?: throw IllegalStateException("Cannot create a player when no engine is attached")
    val videoAsset = videoAssetWithOptions(options)

    val id = nextPlayerIdentifier++
    val streamInstance = id.toString()
    val playerOptions = VideoPlayerOptions(sharedOptions)
    playerOptions.backBufferDurationMs = options.backBufferDurationMs

    val videoPlayer: VideoPlayer =
        createPlatformViewPlayer(
            flutterState.applicationContext,
            VideoPlayerEventCallbacks.bindTo(flutterState.binaryMessenger, streamInstance),
            videoAsset,
            playerOptions)

    registerPlayerInstance(videoPlayer, id, flutterState.binaryMessenger)
    return id
  }

  override fun createForTextureView(options: CreationOptions): TexturePlayerIds {
    val flutterState =
        this.flutterState
            ?: throw IllegalStateException("Cannot create a player when no engine is attached")
    val videoAsset = videoAssetWithOptions(options)

    val id = nextPlayerIdentifier++
    val streamInstance = id.toString()
    val handle = flutterState.textureRegistry.createSurfaceProducer()
    val playerOptions = VideoPlayerOptions(sharedOptions)
    playerOptions.backBufferDurationMs = options.backBufferDurationMs

    val videoPlayer: VideoPlayer =
        createTexturePlayer(
            flutterState.applicationContext,
            VideoPlayerEventCallbacks.bindTo(flutterState.binaryMessenger, streamInstance),
            handle,
            videoAsset,
            playerOptions)

    registerPlayerInstance(videoPlayer, id, flutterState.binaryMessenger)
    return TexturePlayerIds(id, handle.id())
  }

  private fun videoAssetWithOptions(options: CreationOptions): VideoAsset {
    val uri = options.uri
    if (uri.startsWith("asset:")) {
      return VideoAsset.fromAssetUrl(uri)
    } else if (uri.startsWith("rtsp:")) {
      return VideoAsset.fromRtspUrl(uri)
    } else {
      val streamingFormat =
          when (options.formatHint) {
            PlatformVideoFormat.SS -> VideoAsset.StreamingFormat.SMOOTH
            PlatformVideoFormat.DASH -> VideoAsset.StreamingFormat.DYNAMIC_ADAPTIVE
            PlatformVideoFormat.HLS -> VideoAsset.StreamingFormat.HTTP_LIVE
            null -> VideoAsset.StreamingFormat.UNKNOWN
          }
      return VideoAsset.fromRemoteUrl(uri, streamingFormat, options.httpHeaders, options.userAgent)
    }
  }

  private fun registerPlayerInstance(player: VideoPlayer, id: Long, messenger: BinaryMessenger) {
    // Set up the instance-specific API handler, and make sure it is removed when the player is
    // disposed.
    val channelSuffix = id.toString()
    setUp(messenger, player, channelSuffix)
    player.setDisposeHandler { VideoPlayerInstanceApi.setUp(messenger, null, channelSuffix) }

    // Provide the Activity-backed PiP delegate if we are already attached.
    if (activity != null) {
      player.setPipDelegate(pipDelegate)
    }

    videoPlayers.put(id, player)
  }

  private fun getPlayer(playerId: Long): VideoPlayer {
    val player = videoPlayers.get(playerId)

    // Avoid a very ugly un-debuggable NPE that results in returning a null player.
    if (player == null) {
      var message = "No player found with playerId <$playerId>"
      if (videoPlayers.isEmpty()) {
        message += " and no active players created by the plugin."
      }
      throw IllegalStateException(message)
    }

    return player
  }

  override fun dispose(playerId: Long) {
    val player = getPlayer(playerId)
    // If the player being disposed is the one that armed auto-enter PiP, disarm it on the Activity
    // first. Otherwise the Activity keeps autoEnterEnabled=true and the OS throws the whole Flutter
    // UI into a PiP window the next time the app is backgrounded.
    if (player === activePipPlayer) {
      disarmAutoEnterPip()
    }
    player.dispose()
    videoPlayers.remove(playerId)
  }

  /**
   * Forcibly disarms auto-enter PiP on the Activity and clears the active PiP player. Used when the
   * active PiP player is disposed so a lingering `autoEnterEnabled=true` flag can never throw the
   * whole Flutter UI into a PiP window on a later background event.
   */
  private fun disarmAutoEnterPip() {
    val activity = activity
    if (activity != null &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        !activity.isInPictureInPictureMode) {
      try {
        activity.setPictureInPictureParams(
            PictureInPictureParams.Builder().setAutoEnterEnabled(false).build())
      } catch (ignored: Exception) {
        // Defensive: some OEM ROMs throw on setPictureInPictureParams.
      }
    }
    activePipPlayer = null
    unregisterPipActionReceiver()
  }

  override fun setMixWithOthers(mixWithOthers: Boolean) {
    sharedOptions.mixWithOthers = mixWithOthers
  }

  override fun getLookupKeyForAsset(asset: String, packageName: String?): String {
    flutterState?.let {
      return (if (packageName == null) it.keyForAsset(asset)
      else it.keyForAssetAndPackageName(asset, packageName))
    }
    Log.wtf(TAG, "Called lookupKeyForAsset without an engine attached.")
    return ""
  }

  override fun isPictureInPictureSupported(): Boolean {
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
  }

  // ── ActivityAware ──────────────────────────────────────────────────────────

  override fun onAttachedToActivity(binding: ActivityPluginBinding) {
    activity = binding.activity
    activityPluginBinding = binding
    binding.addOnUserLeaveHintListener(userLeaveHintListener)
    updatePipDelegateForAllPlayers(pipDelegate)
  }

  override fun onDetachedFromActivityForConfigChanges() {
    detachActivity()
  }

  override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
    onAttachedToActivity(binding)
  }

  override fun onDetachedFromActivity() {
    detachActivity()
  }

  private fun detachActivity() {
    activityPluginBinding?.removeOnUserLeaveHintListener(userLeaveHintListener)
    activityPluginBinding = null
    updatePipDelegateForAllPlayers(null)
    activity = null
  }

  private fun updatePipDelegateForAllPlayers(delegate: VideoPlayer.PipDelegate?) {
    videoPlayers.forEach { _, player -> player.setPipDelegate(delegate) }
  }

  // ── PiP ────────────────────────────────────────────────────────────────────

  @RequiresApi(Build.VERSION_CODES.O)
  private fun enterPictureInPicture(
      player: VideoPlayer,
      aspectRatio: Rational,
      sourceRectHint: Rect?
  ) {
    val activity = activity ?: return

    activePipPlayer = player
    registerPipActionReceiver()

    val builder =
        PictureInPictureParams.Builder()
            .setAspectRatio(aspectRatio)
            .setActions(buildPipActions(player.isPlaying()))
    if (sourceRectHint != null) {
      builder.setSourceRectHint(sourceRectHint)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      // Off by default from Android 16; without it the video does not stay smooth while the
      // window resizes.
      builder.setSeamlessResizeEnabled(true)
    }
    activity.enterPictureInPictureMode(builder.build())
  }

  /**
   * Called synchronously whenever Dart calls `setAutomaticallyStartPictureInPicture`.
   *
   * On Android 12+ (API 31+): sets `autoEnterEnabled` on the Activity's PiP params so the system
   * enters PiP automatically when the user presses home — no `onUserLeaveHint` timing dependency
   * required.
   *
   * On Android 8–11 (API 26–30): pre-registers the active player and broadcast receiver so they are
   * ready before `onUserLeaveHint` fires, eliminating the async race.
   */
  private fun onAutoStartPipEnabledChanged(player: VideoPlayer, enabled: Boolean) {
    val activity = activity
    if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

    if (enabled) {
      activePipPlayer = player
      registerPipActionReceiver()

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
          activity.setPictureInPictureParams(
              PictureInPictureParams.Builder()
                  .setAutoEnterEnabled(true)
                  .setAspectRatio(player.getVideoAspectRatio())
                  .setActions(buildPipActions(player.isPlaying()))
                  .setSeamlessResizeEnabled(true)
                  .build())
        } catch (ignored: Exception) {
          // Defensive: some OEM ROMs throw on setPictureInPictureParams.
        }
      }
    } else {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
          activity.setPictureInPictureParams(
              PictureInPictureParams.Builder().setAutoEnterEnabled(false).build())
        } catch (ignored: Exception) {
          // Defensive: some OEM ROMs throw on setPictureInPictureParams.
        }
      }
      // Clean up only when we are NOT already inside a native PiP session. If we are,
      // onPictureInPictureModeChanged(false) will clean up instead.
      if (!activity.isInPictureInPictureMode) {
        activePipPlayer = null
        unregisterPipActionReceiver()
      }
    }
  }

  /**
   * Refreshes the PiP play/pause action button whenever the player's actual playback state changes.
   * Only acts while this is the active PiP player and the Activity is inside the PiP window, to
   * avoid redundant param churn.
   */
  private fun onPlayingStateChanged(player: VideoPlayer, isPlaying: Boolean) {
    val activity = activity
    if (activity == null ||
        player !== activePipPlayer ||
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
        !activity.isInPictureInPictureMode) {
      return
    }
    try {
      activity.setPictureInPictureParams(
          PictureInPictureParams.Builder().setActions(buildPipActions(isPlaying)).build())
    } catch (ignored: Exception) {
      // Defensive: some OEM ROMs throw on setPictureInPictureParams.
    }
  }

  /**
   * Called by `MainActivity.onPictureInPictureModeChanged`.
   *
   * Routes the system callback to the currently active PiP player so Flutter receives the
   * corresponding `startingPictureInPicture` / `stoppedPictureInPicture` events.
   */
  fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
    val player = activePipPlayer ?: return
    if (isInPictureInPictureMode) {
      player.notifyPictureInPictureStarted()
    } else {
      player.notifyPictureInPictureStopped()
      activePipPlayer = null
      unregisterPipActionReceiver()
    }
  }

  // ── PiP play/pause action helpers ──────────────────────────────────────────

  @RequiresApi(Build.VERSION_CODES.O)
  private fun registerPipActionReceiver() {
    val activity = activity
    if (pipActionReceiver != null || activity == null) return

    val receiver =
        object : BroadcastReceiver() {
          override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_PIP_PLAY_PAUSE) return
            // Only guard on the player — activity can be temporarily null during the brief
            // detach/reattach cycle on configuration change (e.g. PiP window resize). Play/pause
            // must still be delivered.
            val player = activePipPlayer ?: return

            val nowPlaying: Boolean
            when (intent.getIntExtra(EXTRA_PIP_ACTION, 0)) {
              PIP_ACTION_PAUSE -> {
                player.pause()
                nowPlaying = false
              }
              PIP_ACTION_PLAY -> {
                player.play()
                nowPlaying = true
              }
              else -> return
            }

            // Update the PiP window action button icon to reflect the new state. Skip the param
            // update if the activity reference was temporarily cleared; the button will sync on
            // the next param rebuild.
            this@VideoPlayerPlugin.activity?.setPictureInPictureParams(
                PictureInPictureParams.Builder().setActions(buildPipActions(nowPlaying)).build())
          }
        }
    pipActionReceiver = receiver

    val filter = IntentFilter(ACTION_PIP_PLAY_PAUSE)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      @Suppress("UnspecifiedRegisterReceiverFlag") activity.registerReceiver(receiver, filter)
    }
  }

  private fun unregisterPipActionReceiver() {
    val receiver = pipActionReceiver ?: return
    val activity = activity ?: return
    try {
      activity.unregisterReceiver(receiver)
    } catch (ignored: Exception) {
      // Receiver may have already been unregistered.
    }
    pipActionReceiver = null
  }

  @RequiresApi(Build.VERSION_CODES.O)
  private fun buildPipActions(isPlaying: Boolean): List<RemoteAction> {
    val activity = activity ?: return emptyList()

    val action = if (isPlaying) PIP_ACTION_PAUSE else PIP_ACTION_PLAY
    val intent = Intent(ACTION_PIP_PLAY_PAUSE).putExtra(EXTRA_PIP_ACTION, action)
    // Make the broadcast explicit. From Android 14 (API 34) implicit intents are not delivered to
    // runtime-registered RECEIVER_NOT_EXPORTED receivers, so without setPackage the PiP play/pause
    // button silently does nothing.
    intent.setPackage(activity.packageName)
    val pending =
        PendingIntent.getBroadcast(
            activity,
            if (isPlaying) PIP_REQUEST_CODE_PAUSE else PIP_REQUEST_CODE_PLAY,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val remoteAction =
        if (isPlaying) {
          RemoteAction(
              Icon.createWithResource(activity, android.R.drawable.ic_media_pause),
              "Pause",
              "Pause video",
              pending)
        } else {
          RemoteAction(
              Icon.createWithResource(activity, android.R.drawable.ic_media_play),
              "Play",
              "Play video",
              pending)
        }
    return listOf(remoteAction)
  }

  private fun onUserLeaveHint() {
    val activity = activity
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity == null) return
    val player = activePipPlayer

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      // Android 12+: autoEnterEnabled is set in onAutoStartPipEnabledChanged. The system enters
      // PiP automatically — no manual call needed here. However, we still update the PiP params
      // with the current play state so the correct play/pause button is shown in the PiP window.
      if (player != null) {
        try {
          activity.setPictureInPictureParams(
              PictureInPictureParams.Builder()
                  .setAutoEnterEnabled(true)
                  .setAspectRatio(player.getVideoAspectRatio())
                  .setActions(buildPipActions(player.isPlaying()))
                  .setSeamlessResizeEnabled(true)
                  .build())
        } catch (ignored: Exception) {
          // Defensive: some OEM ROMs throw on setPictureInPictureParams.
        }
      }
      return
    }

    // Android 8–11: activePipPlayer is pre-registered in onAutoStartPipEnabledChanged, so check it
    // directly without an async flag race.
    if (player != null && player.isPlaying()) {
      enterPictureInPicture(player, player.getVideoAspectRatio(), player.pipSourceRectHint)
    }
  }

  private class FlutterState(
      val applicationContext: Context,
      val binaryMessenger: BinaryMessenger,
      val keyForAsset: (String) -> String,
      val keyForAssetAndPackageName: (asset: String, packageName: String) -> String,
      val textureRegistry: TextureRegistry
  ) {
    fun startListening(methodCallHandler: VideoPlayerPlugin?, messenger: BinaryMessenger) {
      setUp(messenger, methodCallHandler)
    }

    fun stopListening(messenger: BinaryMessenger) {
      AndroidVideoPlayerApi.setUp(messenger, null)
    }
  }

  companion object {
    private const val TAG = "VideoPlayerPlugin"

    // PiP action broadcast constants
    private const val ACTION_PIP_PLAY_PAUSE = "io.flutter.plugins.videoplayer.PIP_PLAY_PAUSE"
    private const val EXTRA_PIP_ACTION = "pip_action"
    private const val PIP_ACTION_PAUSE = 1
    private const val PIP_ACTION_PLAY = 2
    private const val PIP_REQUEST_CODE_PAUSE = 101
    private const val PIP_REQUEST_CODE_PLAY = 102
  }
}
