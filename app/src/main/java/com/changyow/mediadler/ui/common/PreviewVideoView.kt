package com.changyow.mediadler.ui.common

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.compose.ui.unit.IntSize
import com.changyow.mediadler.core.model.VideoPart
import java.io.IOException

internal class PreviewVideoView(
    context: Context,
    private val uri: Uri,
    private val videoParts: List<VideoPart>,
    private val canPlay: () -> Boolean,
    private val onSize: (IntSize) -> Unit,
    private val onDuration: (Int) -> Unit,
    private val onPosition: (Int) -> Unit,
    private val onPlaying: (Boolean) -> Unit,
    private val onFailure: () -> Unit,
    startMs: Int = 0,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private val offsets = videoParts.runningFold(0) { start, part -> Math.toIntExact(start + part.durationMs) }
    private var partIndex = 0
    private var duration = offsets.last()
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var completed = false
    private var playWhenReady = true
    private var resumePosition = startMs
    private var pendingSeek: Int? = null

    val position: Int
        get() = when {
            completed -> duration
            !prepared -> resumePosition
            else -> pendingSeek ?: (offsets[partIndex] + checkNotNull(player).currentPosition).coerceIn(0, duration)
        }

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    fun play() {
        playWhenReady = true
        if (completed) seek(0)
        val media = player?.takeIf { prepared && pendingSeek == null && canPlay() } ?: return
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
        completed = false
        resumePosition = milliseconds.coerceIn(0, duration)
        onPosition(resumePosition)
        val target = if (videoParts.isEmpty()) 0 else
            offsets.indexOfLast { it <= resumePosition }.coerceAtMost(videoParts.lastIndex)
        if (target != partIndex) {
            partIndex = target
            surface?.let(::preparePart)
        } else if (prepared) {
            pendingSeek = resumePosition
            checkNotNull(player).seekTo((resumePosition - offsets[partIndex]).toLong(), MediaPlayer.SEEK_CLOSEST)
        }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        preparePart(Surface(texture).also { surface = it })
    }

    private fun preparePart(videoSurface: Surface) {
        releasePlayer()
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
                if (videoParts.isEmpty()) duration = it.duration.coerceAtLeast(0)
                onDuration(duration)
                if (!completed && (!playWhenReady || resumePosition > offsets[partIndex])) seek(resumePosition)
                else if (playWhenReady) play()
            }
            media.setOnSeekCompleteListener {
                pendingSeek = null
                onPosition(position)
                if (playWhenReady && !it.isPlaying) play()
            }
            media.setOnCompletionListener {
                if (partIndex < videoParts.lastIndex) {
                    seek(offsets[partIndex + 1])
                } else {
                    completed = true
                    playWhenReady = false
                    onPosition(duration)
                    updatePlaying(false)
                }
            }
            media.setOnErrorListener { _, _, _ ->
                fail()
                true
            }
            val source = if (videoParts.isEmpty()) uri else Uri.parse(videoParts[partIndex].uri)
            media.setDataSource(context, source)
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

    private fun releasePlayer() {
        prepared = false
        pendingSeek = null
        player?.release()
        player = null
    }

    fun release() {
        releasePlayer()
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
