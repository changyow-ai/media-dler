package com.changyow.mediadler.ui.common

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.compose.ui.unit.IntSize
import java.io.IOException

internal class PreviewVideoView(
    context: Context,
    private val uri: Uri,
    startMs: Int,
    private val canPlay: () -> Boolean,
    private val onSize: (IntSize) -> Unit,
    private val onDuration: (Int) -> Unit,
    private val onPosition: (Int) -> Unit,
    private val onPlaying: (Boolean) -> Unit,
    private val onFailure: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var completed = false
    private var playWhenReady = true
    private var resumePosition = startMs
    private var pendingSeek: Int? = null

    val position: Int
        get() = pendingSeek ?: if (prepared) player?.currentPosition ?: 0 else resumePosition

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    fun play() {
        playWhenReady = true
        val media = player?.takeIf { prepared && canPlay() } ?: return
        if (completed) seek(0)
        media.start()
        updatePlaying(true)
    }

    fun pause() {
        playWhenReady = false
        player?.takeIf { prepared && it.isPlaying }?.pause()
        onPosition(position)
        updatePlaying(false)
    }

    fun seek(milliseconds: Int) {
        val media = player?.takeIf { prepared } ?: return
        completed = false
        pendingSeek = milliseconds
        media.seekTo(milliseconds.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        val videoSurface = Surface(texture).also { surface = it }
        val media = MediaPlayer().also { player = it }
        try {
            media.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
            media.setSurface(videoSurface)
            media.setOnVideoSizeChangedListener { _, videoWidth, videoHeight ->
                if (videoWidth > 0 && videoHeight > 0) onSize(IntSize(videoWidth, videoHeight))
            }
            media.setOnPreparedListener {
                prepared = true
                if (it.videoWidth > 0 && it.videoHeight > 0) onSize(IntSize(it.videoWidth, it.videoHeight))
                onDuration(it.duration.coerceAtLeast(0))
                if (resumePosition > 0) seek(resumePosition)
                else if (playWhenReady) play()
            }
            media.setOnSeekCompleteListener {
                pendingSeek = null
                onPosition(position)
                if (playWhenReady && !it.isPlaying) play()
            }
            media.setOnCompletionListener {
                completed = true
                onPosition(it.duration.coerceAtLeast(0))
                updatePlaying(false)
            }
            media.setOnErrorListener { _, _, _ ->
                fail()
                true
            }
            media.setDataSource(context, uri)
            media.prepareAsync()
        } catch (_: IOException) {
            fail()
        } catch (_: RuntimeException) {
            fail()
        }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        resumePosition = position
        release()
        return true
    }

    fun release() {
        prepared = false
        completed = false
        pendingSeek = null
        player?.release()
        player = null
        surface?.release()
        surface = null
        updatePlaying(false)
    }

    private fun fail() {
        release()
        onFailure()
    }

    private fun updatePlaying(playing: Boolean) {
        keepScreenOn = playing
        onPlaying(playing)
    }
}
