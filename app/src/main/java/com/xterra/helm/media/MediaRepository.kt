package com.xterra.helm.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class NowPlaying(
    val app: String = "",
    val packageName: String = "",
    val title: String = "",
    val artist: String = "",
    val art: Bitmap? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
)

/**
 * Universal transport control. Any app that posts a MediaSession —
 * YouTube Music, Audible, Spotify, podcast apps, VLC — shows up here.
 * Requires the user to grant Notification Access to Helm once
 * (Settings → Notifications → Device & app notifications → Helm).
 */
class MediaRepository(private val context: Context) {

    private val _sessions = MutableStateFlow<List<NowPlaying>>(emptyList())
    val sessions: StateFlow<List<NowPlaying>> = _sessions

    private val _active = MutableStateFlow(NowPlaying())
    val active: StateFlow<NowPlaying> = _active

    private var controllers: List<MediaController> = emptyList()
    private val msm by lazy {
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    }
    private val listenerComponent by lazy {
        ComponentName(context, HelmNotificationListener::class.java)
    }

    fun start() {
        refresh()
        try {
            msm.addOnActiveSessionsChangedListener({ refresh() }, listenerComponent)
        } catch (_: SecurityException) { /* notification access not yet granted */ }
    }

    fun refresh() {
        controllers = try {
            msm.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) { emptyList() }

        val list = controllers.map { c ->
            val md = c.metadata
            NowPlaying(
                app = c.packageName.substringAfterLast('.'),
                packageName = c.packageName,
                title = md?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "",
                artist = md?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: "",
                art = md?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART),
                playing = c.playbackState?.state == PlaybackState.STATE_PLAYING,
                positionMs = c.playbackState?.position ?: 0,
                durationMs = md?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0,
            )
        }
        _sessions.value = list
        _active.value = list.firstOrNull { it.playing } ?: list.firstOrNull() ?: NowPlaying()
    }

    private fun controllerFor(pkg: String) = controllers.firstOrNull { it.packageName == pkg }

    data class MediaApp(val pkg: String, val label: String, val icon: Bitmap?)

    /**
     * Every installed audio app, discovered dynamically: anything exposing a
     * MediaBrowserService is a media player (that's how Android Auto
     * enumerates them) — Spotify, YT Music, Audible, NPR One, VLC, podcast
     * apps… System providers with no launcher (Bluetooth) and the
     * Assistant/Google search provider are filtered out. Cached after the
     * first call; the installed set doesn't change at runtime.
     */
    private var mediaAppsCache: List<MediaApp>? = null
    fun installedMediaApps(): List<MediaApp> = mediaAppsCache ?: run {
        val pm = context.packageManager
        val deny = setOf("com.android.bluetooth",
            "com.google.android.googlequicksearchbox")
        // Media apps that ship NO MediaBrowserService, so the query below
        // can't discover them (verified on-device 2026-12-04: Plex exposes
        // none). Pinned onto the picker when installed.
        val pinned = listOf("com.plexapp.android")
        val list = (pm.queryIntentServices(
            Intent("android.media.browse.MediaBrowserService"), 0)
            .map { it.serviceInfo.packageName } + pinned).distinct()
            .filter { it !in deny && pm.getLaunchIntentForPackage(it) != null }
            .mapNotNull { pkg ->
                runCatching {
                    val ai = pm.getApplicationInfo(pkg, 0)
                    MediaApp(pkg, pm.getApplicationLabel(ai).toString(),
                        drawableToBitmap(pm.getApplicationIcon(ai)))
                }.getOrNull()
            }.sortedBy { it.label.lowercase() }
        mediaAppsCache = list
        list
    }

    private fun drawableToBitmap(d: Drawable): Bitmap? = runCatching {
        (d as? BitmapDrawable)?.bitmap ?: run {
            val w = d.intrinsicWidth.coerceIn(1, 192)
            val h = d.intrinsicHeight.coerceIn(1, 192)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                Canvas(bmp).let { c -> d.setBounds(0, 0, c.width, c.height); d.draw(c) }
            }
        }
    }.getOrNull()

    fun playPause(pkg: String) {
        val c = controllerFor(pkg) ?: return
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING)
            c.transportControls.pause() else c.transportControls.play()
        refresh()
    }
    /** Hard stop (not pause) — frees the session so the picker makes sense. */
    fun stop(pkg: String) { controllerFor(pkg)?.transportControls?.stop(); refresh() }
    fun next(pkg: String) { controllerFor(pkg)?.transportControls?.skipToNext(); refresh() }
    fun prev(pkg: String) { controllerFor(pkg)?.transportControls?.skipToPrevious(); refresh() }
    fun seek(pkg: String, posMs: Long) { controllerFor(pkg)?.transportControls?.seekTo(posMs) }
}
