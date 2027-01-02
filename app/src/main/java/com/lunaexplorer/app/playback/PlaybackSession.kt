package com.lunaexplorer.app.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import com.lunaexplorer.app.MainActivity
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

// The viewer owns the player; this releases only the session, whose ID must be unique while live.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackSession(
    private val context: Context,
    private val player: Player,
    private val id: String,
    private val privateSession: Boolean = false,
    private val playbackAllowed: () -> Boolean = { true },
    private val onRefused: () -> Unit,
) {
    var session: MediaSession? = null
        private set
    var started = false
        private set
    private var vaultControls: VaultPlaybackControls? = null
    private var revokeControls: (() -> Unit)? = null

    val published: Boolean get() = session != null

    fun open() {
        if (session != null) return
        var active = true
        val canControl = { active && playbackAllowed() }
        val controls = if (privateSession) VaultPlaybackControls(player, canControl) else null
        val built = MediaSession.Builder(context, controls ?: PlaybackControls(player, canControl))
            .setId(id)
            .setSessionActivity(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setMediaButtonPreferences(listOf(
                seekButton(CommandButton.ICON_SKIP_BACK_10, Player.COMMAND_SEEK_BACK,
                    "Back 10 seconds", CommandButton.SLOT_BACK),
                seekButton(CommandButton.ICON_SKIP_FORWARD_10, Player.COMMAND_SEEK_FORWARD,
                    "Forward 10 seconds", CommandButton.SLOT_FORWARD)))
            .setCallback(LunaSessionCallback)
            .build()
        session = built
        controls?.attach()
        vaultControls = controls
        revokeControls = { active = false }
        BackgroundPlayback.publish(built) {
            started = false
            onRefused()
        }
    }

    fun close() {
        val open = session ?: return
        revokeControls?.invoke()
        revokeControls = null
        session = null
        started = false
        BackgroundPlayback.withdraw(context, open)
        vaultControls?.detach()
        vaultControls = null
        open.release()
    }

    // Ask on every start because Android may have stopped the service.
    fun start(): Boolean {
        if (session == null) return true
        started = BackgroundPlayback.start(context)
        return started
    }

    fun stop() {
        if (!started) return
        started = false
        BackgroundPlayback.stop(context)
    }

    private fun seekButton(icon: Int, command: Int, label: String, slot: Int): CommandButton =
        CommandButton.Builder(icon).setPlayerCommand(command).setDisplayName(label).setSlots(slot).build()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class PlaybackControls(player: Player, private val canControl: () -> Boolean) : ForwardingPlayer(player) {
    private inline fun whenAllowed(action: () -> Unit) {
        if (canControl()) action()
    }

    override fun prepare() = whenAllowed { super.prepare() }
    override fun play() = whenAllowed { super.play() }
    override fun pause() = whenAllowed { super.pause() }
    override fun stop() = whenAllowed { super.stop() }
    override fun setPlayWhenReady(playWhenReady: Boolean) = whenAllowed { super.setPlayWhenReady(playWhenReady) }
    override fun seekTo(positionMs: Long) = whenAllowed { super.seekTo(positionMs) }
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) = whenAllowed { super.seekTo(mediaItemIndex, positionMs) }
    override fun seekBack() = whenAllowed { super.seekBack() }
    override fun seekForward() = whenAllowed { super.seekForward() }
    override fun seekToDefaultPosition() = whenAllowed { super.seekToDefaultPosition() }
    override fun seekToDefaultPosition(mediaItemIndex: Int) = whenAllowed { super.seekToDefaultPosition(mediaItemIndex) }
    override fun seekToPrevious() = whenAllowed { super.seekToPrevious() }
    override fun seekToPreviousMediaItem() = whenAllowed { super.seekToPreviousMediaItem() }
    override fun seekToNext() = whenAllowed { super.seekToNext() }
    override fun seekToNextMediaItem() = whenAllowed { super.seekToNextMediaItem() }
}

// System media controllers get transport state only, including when embedded tags contain cover art or lyrics.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VaultPlaybackControls(private val playback: Player, private val playbackAllowed: () -> Boolean) :
    SimpleBasePlayer(playback.applicationLooper) {
    private val metadata = MediaMetadata.Builder().setTitle("Vault").build()
    private val item = MediaItem.Builder().setMediaMetadata(metadata).build()
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = invalidateState()
    }

    fun attach() = playback.addListener(listener)
    fun detach() = playback.removeListener(listener)

    override fun getState(): State {
        val duration = playback.duration
        val commands = Player.Commands.Builder().addAll(Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
        for (command in intArrayOf(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) {
            commands.addIf(command, playbackAllowed() && playback.isCommandAvailable(command))
        }
        return State.Builder().setAvailableCommands(commands.build())
            .setPlaylist(listOf(MediaItemData.Builder("vault").setMediaItem(item).setMediaMetadata(metadata)
                .setIsSeekable(playback.isCurrentMediaItemSeekable)
                .setDurationUs(if (duration < 0) C.TIME_UNSET else duration * 1000).build()))
            .setContentPositionMs { playback.currentPosition }
            .setContentBufferedPositionMs { playback.bufferedPosition }
            .setSeekBackIncrementMs(playback.seekBackIncrement)
            .setSeekForwardIncrementMs(playback.seekForwardIncrement)
            .setPlaybackSuppressionReason(playback.playbackSuppressionReason)
            .setPlayWhenReady(playback.playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playback.playbackState)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playbackAllowed()) playback.playWhenReady = playWhenReady
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (playbackAllowed()) when (seekCommand) {
            Player.COMMAND_SEEK_BACK -> playback.seekBack()
            Player.COMMAND_SEEK_FORWARD -> playback.seekForward()
            else -> playback.seekTo(positionMs)
        }
        return Futures.immediateVoidFuture()
    }

}

// Remote controllers may seek and pause; file choice, speed and repeat belong to the viewer.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object LunaSessionCallback : MediaSession.Callback {
    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val builder = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
        val commands = builder.build().availablePlayerCommands.buildUpon()
            .removeAll(Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
            .build()
        return builder.setAvailablePlayerCommands(commands).build()
    }
}
