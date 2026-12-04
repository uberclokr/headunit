package com.xterra.helm.cameras

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.xterra.helm.ui.theme.HelmColors
import kotlinx.coroutines.delay

/**
 * Camera pane entry point. Low-latency cams get the raw
 * RTSP→MediaCodec pipeline ([LowLatencyPlayer], ~100–180 ms glass-to-glass);
 * if that pipeline rejects the stream (exotic codec, no decoder) the pane
 * falls back to LibVLC ([RtspView]) for the rest of its life. Non-critical
 * cams go straight to LibVLC, whose buffering buys stability.
 */
@Composable
fun CamView(
    url: String, lowLatency: Boolean,
    modifier: Modifier = Modifier, mirror: Boolean = false,
) {
    var fallback by remember(url) { mutableStateOf(false) }
    if (!lowLatency || fallback) {
        RtspView(url, lowLatency = lowLatency, modifier = modifier, mirror = mirror)
        return
    }

    var player by remember { mutableStateOf<LowLatencyPlayer?>(null) }
    var stalled by remember { mutableStateOf(false) }

    fun open(surface: Surface) {
        player?.release()
        player = LowLatencyPlayer(url, surface,
            onUnsupported = { why ->
                Log.w("Helm", "llcam fallback to LibVLC ($why): $url")
                fallback = true
            }).also { it.start() }
    }

    // Banner driver: no rendered frame for 4 s → "reconnecting" (the player
    // itself is already cycling; this is just the operator-facing truth).
    LaunchedEffect(url) {
        while (true) {
            delay(1_000)
            val p = player
            stalled = p != null &&
                System.currentTimeMillis() - p.lastFrameAtMs.get() > 4_000
        }
    }

    Box(modifier.fillMaxSize()) {
        key(url, mirror) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    if (mirror) TextureView(ctx).also { tv ->
                        tv.scaleX = -1f
                        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                st: SurfaceTexture, w: Int, h: Int,
                            ) = open(Surface(st))
                            override fun onSurfaceTextureSizeChanged(
                                st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                player?.release(); player = null
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    } else SurfaceView(ctx).also { sv ->
                        sv.holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) = open(h.surface)
                            override fun surfaceChanged(
                                h: SurfaceHolder, fmt: Int, w: Int, hh: Int) {}
                            override fun surfaceDestroyed(h: SurfaceHolder) {
                                player?.release(); player = null
                            }
                        })
                    }
                },
            )
        }
        if (stalled) Box(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(HelmColors.Panel.copy(alpha = 0.85f))
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            Text("stream stalled — reconnecting…",
                style = MaterialTheme.typography.labelSmall, color = HelmColors.Alert)
        }
    }

    DisposableEffect(Unit) {
        onDispose { player?.release(); player = null }
    }
}
