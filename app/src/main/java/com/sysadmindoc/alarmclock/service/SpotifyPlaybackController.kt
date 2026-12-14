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

    fun hasContext(target: String, sessions: List<MediaController>): Boolean =
        sessions.any { matches(it, target) }

    fun configureShuffle(sessions: List<MediaController>, shuffle: Boolean): Boolean {
        val c = sessions.singleOrNull() ?: return false
        val state = c.playbackState ?: return false
        val action = if (shuffle) "TURN_SHUFFLE_ON" else "TURN_SHUFFLE_OFF"
        val confirmed = if (shuffle) "TURN_SHUFFLE_OFF" else "TURN_SHUFFLE_ON"
        return try {
            if (state.customActions.any { it.action == action }) {
                c.transportControls.sendCustomAction(action, null)
                false
            } else state.customActions.any { it.action == confirmed }
        } catch (e: RuntimeException) {
            Log.w("SpotifyPlayback", "Shuffle configuration failed", e)
            false
        }
    }

    fun knownOtherContext(target: String, sessions: List<MediaController>): Boolean =
        sessions.any { c ->
            val uri = c.metadata?.getString("com.spotify.music.extra.CONTEXT_URI")
            uri != null && uri.isNotBlank() && !matches(c, target)
        }

    fun intermediatePlaying(sessions: List<MediaController>): Boolean =
        sessions.any { c ->
            c.playbackState?.state == PlaybackState.STATE_PLAYING &&
                c.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID)
                    ?.contains("4uLU6hMCjMI75M1A2tKUQC") == true
        }

    fun pauseIntermediate(sessions: List<MediaController>) {
        sessions.filter { it.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID)
            ?.contains("4uLU6hMCjMI75M1A2tKUQC") == true }.forEach {
            runCatching { it.transportControls.pause() }
        }
    }

    fun restart(target: String, sessions: List<MediaController>, shuffle: Boolean): Boolean {
        if (!hasContext(target, sessions) || !configureShuffle(sessions, shuffle)) return false
        requestPlayback(target, sessions)
        return true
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
