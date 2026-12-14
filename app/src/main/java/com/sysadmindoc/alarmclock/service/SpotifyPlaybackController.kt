package com.sysadmindoc.alarmclock.service

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.service.notification.NotificationListenerService
import android.util.Log
import com.sysadmindoc.alarmclock.domain.SpotifyUriNormalizer

// Opt-in Android notification access is required for cross-app media sessions.
// No notification contents are read or retained by this service.
class SpotifySessionAccessService : NotificationListenerService()

internal class SpotifyPlaybackController(private val context: Context) {
    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val component = ComponentName(context, SpotifySessionAccessService::class.java)

    fun sessions(): List<MediaController>? = try {
        manager?.getActiveSessions(component)?.filter { it.packageName == "com.spotify.music" }?.also { sessions ->
            Log.d("SpotifyPlayback", "Session access granted; Spotify sessions=${sessions.size}")
            sessions.forEach { controller ->
                val state = controller.playbackState
                val metadata = controller.metadata
                Log.d("SpotifyPlayback", "state=${state?.state} actions=${state?.actions} metadataKeys=${metadata?.keySet()?.toList()}")
                Log.d("SpotifyPlayback", "customActionIds=${state?.customActions?.map { it.action }}")
            }
        }
    } catch (_: SecurityException) {
        Log.d("SpotifyPlayback", "Notification access unavailable")
        null
    } catch (e: RuntimeException) {
        Log.w("SpotifyPlayback", "Session lookup failed", e)
        null
    }

    private fun matches(controller: MediaController, target: String): Boolean {
        val metadata = controller.metadata ?: return false
        return metadata.keySet().any { key ->
            val value = runCatching { metadata.getString(key) }.getOrNull()
            value != null && SpotifyUriNormalizer.playlistContext(value) == target
        }
    }

    fun confirmed(target: String, sessions: List<MediaController>): Boolean =
        sessions.any { matches(it, target) && it.playbackState?.state == PlaybackState.STATE_PLAYING }

    fun playing(sessions: List<MediaController>): Boolean =
        sessions.any { it.playbackState?.state == PlaybackState.STATE_PLAYING }

    private var shuffleOffConfirmed = false

    fun restart(target: String, sessions: List<MediaController>, shuffle: Boolean): Boolean {
        val c = sessions.firstOrNull { matches(it, target) } ?: return false
        val state = c.playbackState ?: return false
        return try {
            if (shuffle && !shuffleOffConfirmed) {
                if (state.customActions.any { it.action == "TURN_SHUFFLE_OFF" }) {
                    c.transportControls.sendCustomAction("TURN_SHUFFLE_OFF", null)
                    Log.d("SpotifyPlayback", "Requested shuffle reset; waiting for OFF")
                    return false
                }
                if (state.customActions.none { it.action == "TURN_SHUFFLE_ON" }) return false
                shuffleOffConfirmed = true
                Log.d("SpotifyPlayback", "Shuffle OFF confirmed; rebuilding shuffled order")
            }
            val action = if (shuffle) "TURN_SHUFFLE_ON" else "TURN_SHUFFLE_OFF"
            if (state.customActions.any { it.action == action }) {
                c.transportControls.sendCustomAction(action, null)
                Log.d("SpotifyPlayback", "Requested $action; waiting for confirmation")
                return false
            }
            if (shuffle) {
                if (state.customActions.none { it.action == "TURN_SHUFFLE_OFF" }) return false
                if (state.actions and PlaybackState.ACTION_SEEK_TO != 0L) c.transportControls.seekTo(0)
                if (state.state != PlaybackState.STATE_PLAYING) {
                    if (state.actions and PlaybackState.ACTION_PLAY == 0L) return false
                    c.transportControls.play()
                }
                Log.d("SpotifyPlayback", "Shuffle confirmed; playback requested without skipping")
                return true
            }
            Log.d("SpotifyPlayback", "Queue size=${c.queue?.size} active=${state.activeQueueItemId}")
            val queue = c.queue.orEmpty()
            val candidate = queue.firstOrNull()
            if (candidate != null && state.actions and PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM != 0L) {
                c.transportControls.skipToQueueItem(candidate.queueId)
                Log.d("SpotifyPlayback", "Requested queue restart item=${candidate.queueId}")
            } else {
                Log.d("SpotifyPlayback", "Queue selection unavailable; restarting current track")
            }
            if (state.actions and PlaybackState.ACTION_SEEK_TO != 0L) {
                c.transportControls.seekTo(0)
            }
            if (state.state != PlaybackState.STATE_PLAYING &&
                state.actions and PlaybackState.ACTION_PLAY != 0L) c.transportControls.play()
            true
        } catch (e: RuntimeException) {
            Log.w("SpotifyPlayback", "Restart failed", e)
            false
        }
    }

    fun pauseMatching(target: String, sessions: List<MediaController>) {
        sessions.firstOrNull { matches(it, target) }?.let { c ->
            runCatching { c.transportControls.pause() }
        }
    }

    // Never issue a generic play command unless the requested context is known.
    fun requestPlayback(target: String, sessions: List<MediaController>) {
        val controller = sessions.firstOrNull { matches(it, target) }
            ?: sessions.singleOrNull() ?: return
        val state = controller.playbackState ?: return
        try {
            if (matches(controller, target)) {
                if (state.state != PlaybackState.STATE_PLAYING &&
                    state.actions and PlaybackState.ACTION_PLAY != 0L) {
                    controller.transportControls.play()
                    Log.d("SpotifyPlayback", "Requested resume of matching playlist")
                }
            } else if (state.actions and PlaybackState.ACTION_PLAY_FROM_URI != 0L) {
                controller.transportControls.playFromUri(Uri.parse(target), null)
                Log.d("SpotifyPlayback", "Requested explicit playlist URI")
            } else {
                Log.d("SpotifyPlayback", "Playlist context unknown; no generic resume")
            }
        } catch (e: RuntimeException) {
            Log.w("SpotifyPlayback", "Playback command failed", e)
        }
    }
}
