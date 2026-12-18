package com.obdcarinfo.app

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Base64
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Needed so Android lets the app see other apps' media sessions. Enabled by the user under
 * "Notification access". It doesn't read or keep any notifications.
 */
class MediaListener : NotificationListenerService()

/** What's playing in the phone's music apps, with play/pause/next/previous/seek. */
object MediaWatcher {

    private var msm: MediaSessionManager? = null
    private var component: ComponentName? = null
    private var controller: MediaController? = null
    private var appContext: Context? = null
    private val main = Handler(Looper.getMainLooper())

    /** Album art as a data URL; [artVersion] changes whenever it does. */
    @Volatile var art: String = ""; private set
    @Volatile var artVersion = 0; private set

    fun hasAccess(ctx: Context) = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> pick(list.orEmpty()) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = updateArt()
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            // switch to another app's session if this one stopped and another is playing
            if (state?.state != PlaybackState.STATE_PLAYING) refresh()
        }
        override fun onSessionDestroyed() = refresh()
    }

    fun start(ctx: Context) {
        appContext = ctx.applicationContext
        if (msm != null || !hasAccess(ctx)) return
        val m = ctx.getSystemService(MediaSessionManager::class.java) ?: return
        val c = ComponentName(ctx, MediaListener::class.java)
        runCatching {
            m.addOnActiveSessionsChangedListener(sessionsListener, c, main)
            msm = m; component = c
            pick(m.getActiveSessions(c))
        }
    }

    fun stop() {
        runCatching { msm?.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(callback)
        controller = null; msm = null
    }

    private fun refresh() {
        val m = msm ?: return
        val c = component ?: return
        runCatching { pick(m.getActiveSessions(c)) }
    }

    private fun pick(list: List<MediaController>) {
        val best = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        if (best?.sessionToken == controller?.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = best
        best?.registerCallback(callback, main)
        updateArt()
    }

    private fun updateArt() {
        val md = controller?.metadata
        val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val url = bmp?.let { toDataUrl(it) } ?: ""
        if (url != art) { art = url; artVersion++ }
    }

    private fun toDataUrl(b: Bitmap): String? = runCatching {
        val k = 160f / maxOf(b.width, b.height)
        val s = if (k < 1f) Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true) else b
        val out = ByteArrayOutputStream()
        s.compress(Bitmap.CompressFormat.JPEG, 85, out)
        "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    fun json(ctx: Context): JSONObject {
        val o = JSONObject().put("access", hasAccess(ctx))
        if (msm == null && hasAccess(ctx)) start(ctx)
        val c = controller ?: return o.put("active", false)
        val md = c.metadata
        val st = c.playbackState
        val playing = st?.state == PlaybackState.STATE_PLAYING
        var pos = st?.position ?: 0L
        if (playing && st != null && st.lastPositionUpdateTime > 0) {
            pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        val dur = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val app = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0)).toString()
        }.getOrDefault(c.packageName)
        return o.put("active", md != null || st != null)
            .put("title", md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: "")
            .put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "")
            .put("app", app).put("dur", dur).put("pos", if (dur > 0) pos.coerceIn(0, dur) else pos.coerceAtLeast(0)).put("playing", playing)
    }

    fun command(cmd: String, arg: Long) {
        main.post {
            val t = controller?.transportControls ?: return@post
            when (cmd) {
                "play" -> t.play()
                "pause" -> t.pause()
                "next" -> t.skipToNext()
                "prev" -> t.skipToPrevious()
                "seek" -> t.seekTo(arg)
            }
        }
    }
}
