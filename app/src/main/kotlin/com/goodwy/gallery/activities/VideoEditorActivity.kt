package com.goodwy.gallery.activities

import android.annotation.SuppressLint
import android.app.ProgressDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.canhub.cropper.CropImageView
import com.goodwy.commons.extensions.getAlertDialogBuilder
import com.goodwy.commons.extensions.getFilenameFromPath
import com.goodwy.commons.extensions.getParentPath
import com.goodwy.commons.extensions.rescanPaths
import com.goodwy.commons.extensions.toast
import com.goodwy.commons.helpers.ensureBackgroundThread
import com.goodwy.gallery.R
import com.goodwy.gallery.databinding.ActivityVideoEditorBinding
import com.google.android.material.button.MaterialButton
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class VideoEditorActivity : SimpleActivity() {

    private lateinit var binding: ActivityVideoEditorBinding
    private var videoPath: String = ""
    private var exoPlayer: ExoPlayer? = null
    private var durationMs: Long = 0L
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var sourceVideoMimeType: String? = null
    private var sourceVideoBitrate: Int = 0

    private var startCutMs: Long = 0L
    private var endCutMs: Long = 0L

    private var selectedCropRect: Rect? = null
    private var selectedSpeed: Float = 1.0f

    private var isMuted: Boolean = false
    private var isPlaying: Boolean = false

    private val progressHandler = Handler(Looper.getMainLooper())
    private var isDraggingStart = false
    private var isDraggingEnd = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        videoPath = intent.getStringExtra("video_path") ?: intent.data?.path ?: ""
        if (videoPath.isEmpty() || !File(videoPath).exists()) {
            toast(R.string.failed_to_save_video)
            finish()
            return
        }

        extractVideoMetadata()
        setupTopBar()
        setupPlayer()
        setupTimeline()
        setupPrecisionButtons()
        setupBottomTabs()
        setupSaveButton()
        generateFilmstripThumbnails()
    }

    private fun extractVideoMetadata() {
        var retrieverBitrate = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoPath)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            retrieverBitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0

            val isRotated90 = rotation == 90 || rotation == 270
            videoWidth = if (isRotated90) rawHeight else rawWidth
            videoHeight = if (isRotated90) rawWidth else rawHeight
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        var videoTrackBitrate = 0
        var hasAudioTrack = false
        var audioTrackBitrate = 128_000
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(videoPath)
            var foundVideo = false
            var foundAudio = false
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!foundVideo && mime.startsWith("video/")) {
                    foundVideo = true
                    sourceVideoMimeType = mime
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        videoTrackBitrate = format.getInteger(MediaFormat.KEY_BIT_RATE)
                    }
                } else if (!foundAudio && mime.startsWith("audio/")) {
                    foundAudio = true
                    hasAudioTrack = true
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        val abr = format.getInteger(MediaFormat.KEY_BIT_RATE)
                        if (abr > 0) {
                            audioTrackBitrate = abr
                        }
                    }
                }
                if (foundVideo && foundAudio) break
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }

        sourceVideoBitrate = if (videoTrackBitrate > 0) {
            videoTrackBitrate
        } else {
            val totalBitrate = if (retrieverBitrate > 0) {
                retrieverBitrate
            } else if (durationMs > 0L) {
                ((File(videoPath).length() * 8000L) / durationMs).toInt()
            } else {
                0
            }
            if (totalBitrate > 0) {
                val estAudio = if (hasAudioTrack) audioTrackBitrate else 0
                (totalBitrate - estAudio).coerceAtLeast((totalBitrate * 0.75).toInt())
            } else {
                0
            }
        }

        startCutMs = 0L
        endCutMs = durationMs
    }

    private fun setupTopBar() {
        binding.btnBack.setOnClickListener {
            finish()
        }
    }

    private fun setupPlayer() {
        val player = ExoPlayer.Builder(this).build()
        exoPlayer = player

        binding.editorVideoSurface.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                player.setVideoSurface(android.view.Surface(surface))
            }

            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                player.setVideoSurface(null)
                return true
            }

            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) {}
        }

        val mediaItem = MediaItem.fromUri(Uri.fromFile(File(videoPath)))
        player.setMediaItem(mediaItem)
        player.prepare()

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                binding.btnPlayPause.setImageResource(
                    if (playing) R.drawable.ic_pause_vector else R.drawable.ic_play_vector
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    player.seekTo(startCutMs)
                    player.pause()
                }
            }
        })

        binding.btnPlayPause.setOnClickListener {
            if (player.isPlaying) {
                player.pause()
            } else {
                if (player.currentPosition < startCutMs || player.currentPosition >= endCutMs) {
                    player.seekTo(startCutMs)
                }
                player.play()
            }
        }

        binding.btnToggleMute.setOnClickListener {
            isMuted = !isMuted
            player.volume = if (isMuted) 0f else 1f
            binding.btnToggleMute.setImageResource(
                if (isMuted) R.drawable.ic_vector_no_sound else R.drawable.ic_volume_up_vector
            )
        }

        binding.btnFullscreen.setOnClickListener {
            val lp = binding.editorVideoSurface.layoutParams
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            binding.editorVideoSurface.layoutParams = lp
        }

        // Loop check inside playback range
        progressHandler.post(object : Runnable {
            override fun run() {
                val current = player.currentPosition
                if (player.isPlaying && current >= endCutMs) {
                    player.seekTo(startCutMs)
                }
                progressHandler.postDelayed(this, 100)
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTimeline() {
        updateTimeLabels()

        binding.timelineContainer.post {
            updateHandlePositions()
        }

        binding.handleStart.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingStart = true
                    exoPlayer?.pause()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingStart && durationMs > 0) {
                        val containerWidth = binding.timelineContainer.width - binding.handleStart.width - binding.handleEnd.width
                        val rawX = event.rawX - binding.timelineContainer.left - (binding.handleStart.width / 2)
                        val ratio = (rawX / containerWidth).coerceIn(0f, 1f)
                        val newStartMs = (ratio * durationMs).toLong()
                        if (newStartMs < endCutMs - 500L) {
                            startCutMs = newStartMs
                            updateHandlePositions()
                            updateTimeLabels()
                            exoPlayer?.seekTo(startCutMs)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingStart = false
                    true
                }
                else -> false
            }
        }

        binding.handleEnd.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingEnd = true
                    exoPlayer?.pause()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingEnd && durationMs > 0) {
                        val containerWidth = binding.timelineContainer.width - binding.handleStart.width - binding.handleEnd.width
                        val rawX = event.rawX - binding.timelineContainer.left - binding.handleStart.width - (binding.handleEnd.width / 2)
                        val ratio = (rawX / containerWidth).coerceIn(0f, 1f)
                        val newEndMs = (ratio * durationMs).toLong()
                        if (newEndMs > startCutMs + 500L) {
                            endCutMs = min(durationMs, newEndMs)
                            updateHandlePositions()
                            updateTimeLabels()
                            exoPlayer?.seekTo(endCutMs)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingEnd = false
                    true
                }
                else -> false
            }
        }
    }

    private fun updateHandlePositions() {
        val containerWidth = binding.timelineContainer.width
        if (containerWidth <= 0 || durationMs <= 0) return

        val handleW = binding.handleStart.width
        val trackWidth = containerWidth - (handleW * 2)

        val startRatio = (startCutMs.toFloat() / durationMs).coerceIn(0f, 1f)
        val endRatio = (endCutMs.toFloat() / durationMs).coerceIn(0f, 1f)

        val startX = (startRatio * trackWidth).toInt()
        val endX = (handleW + (endRatio * trackWidth)).toInt()

        binding.handleStart.translationX = startX.toFloat()
        binding.handleEnd.translationX = endX.toFloat()

        val highlightParams = binding.trimHighlightRect.layoutParams as ViewGroup.MarginLayoutParams
        highlightParams.marginStart = startX
        highlightParams.width = max(0, endX + handleW - startX)
        binding.trimHighlightRect.layoutParams = highlightParams
    }

    private fun updateTimeLabels() {
        binding.tvStartTime.text = formatTimestamp(startCutMs)
        binding.tvEndTime.text = formatTimestamp(endCutMs)
        val total = max(0L, endCutMs - startCutMs)
        binding.tvTotalDuration.text = "Total ${formatTimestamp(total)}"
    }

    private fun setupPrecisionButtons() {
        val stepMs = 200L

        binding.btnStartMinus.setOnClickListener {
            startCutMs = max(0L, startCutMs - stepMs)
            updateHandlePositions()
            updateTimeLabels()
            exoPlayer?.seekTo(startCutMs)
        }

        binding.btnStartPlus.setOnClickListener {
            if (startCutMs + stepMs < endCutMs - 500L) {
                startCutMs += stepMs
                updateHandlePositions()
                updateTimeLabels()
                exoPlayer?.seekTo(startCutMs)
            }
        }

        binding.btnEndMinus.setOnClickListener {
            if (endCutMs - stepMs > startCutMs + 500L) {
                endCutMs -= stepMs
                updateHandlePositions()
                updateTimeLabels()
                exoPlayer?.seekTo(endCutMs)
            }
        }

        binding.btnEndPlus.setOnClickListener {
            endCutMs = min(durationMs, endCutMs + stepMs)
            updateHandlePositions()
            updateTimeLabels()
            exoPlayer?.seekTo(endCutMs)
        }
    }

    private fun setupBottomTabs() {
        binding.tabTrim.setOnClickListener {
            selectTab("trim")
        }

        binding.tabCrop.setOnClickListener {
            selectTab("crop")
            openInteractiveCropDialog()
        }

        binding.tabSpeed.setOnClickListener {
            selectTab("speed")
        }

        binding.speedOptionsGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedSpeed = when (checkedId) {
                R.id.speed05x -> 0.5f
                R.id.speed15x -> 1.5f
                R.id.speed2x -> 2.0f
                else -> 1.0f
            }
            exoPlayer?.setPlaybackSpeed(selectedSpeed)
        }
    }

    private fun selectTab(tab: String) {
        binding.tabTrim.setBackgroundResource(if (tab == "trim") R.drawable.bg_pill_button_selected else R.drawable.bg_pill_button)
        binding.tabCrop.setBackgroundResource(if (tab == "crop") R.drawable.bg_pill_button_selected else R.drawable.bg_pill_button)
        binding.tabSpeed.setBackgroundResource(if (tab == "speed") R.drawable.bg_pill_button_selected else R.drawable.bg_pill_button)

        binding.speedOptionsGroup.visibility = if (tab == "speed") View.VISIBLE else View.GONE
    }

    private fun openInteractiveCropDialog() {
        exoPlayer?.pause()
        val retriever = MediaMetadataRetriever()
        var frameBitmap: Bitmap? = null
        try {
            retriever.setDataSource(videoPath)
            frameBitmap = retriever.getFrameAtTime(startCutMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (videoWidth <= 0 || videoHeight <= 0) {
                videoWidth = frameBitmap?.width ?: 0
                videoHeight = frameBitmap?.height ?: 0
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        val safeFrame = frameBitmap
        if (safeFrame == null) {
            toast("Could not extract frame for cropping")
            return
        }

        val cropView = LayoutInflater.from(this).inflate(R.layout.dialog_interactive_crop, null)
        val cropImageView = cropView.findViewById<CropImageView>(R.id.videoInteractiveCropImageView)
        val btnCancel = cropView.findViewById<MaterialButton>(R.id.btnCancelInteractiveCrop)
        val btnApply = cropView.findViewById<MaterialButton>(R.id.btnApplyInteractiveCrop)

        cropImageView.setImageBitmap(safeFrame)
        cropImageView.setFixedAspectRatio(false)

        val dialog = getAlertDialogBuilder()
            .setView(cropView)
            .create()

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        btnApply.setOnClickListener {
            val rect = cropImageView.cropRect
            if (rect != null) {
                val bmpW = safeFrame.width.coerceAtLeast(1)
                val bmpH = safeFrame.height.coerceAtLeast(1)
                val dispW = if (videoWidth > 0) videoWidth else bmpW
                val dispH = if (videoHeight > 0) videoHeight else bmpH
                val scaleX = dispW.toFloat() / bmpW.toFloat()
                val scaleY = dispH.toFloat() / bmpH.toFloat()

                val mappedLeft = (rect.left * scaleX).roundToInt().coerceIn(0, max(0, dispW - 2))
                val mappedTop = (rect.top * scaleY).roundToInt().coerceIn(0, max(0, dispH - 2))
                val mappedRight = (rect.right * scaleX).roundToInt().coerceIn(mappedLeft + 2, dispW)
                val mappedBottom = (rect.bottom * scaleY).roundToInt().coerceIn(mappedTop + 2, dispH)

                val rawW = (mappedRight - mappedLeft).coerceIn(2, dispW)
                val rawH = (mappedBottom - mappedTop).coerceIn(2, dispH)
                val evenW = (rawW and 1.inv()).coerceAtLeast(2)
                val evenH = (rawH and 1.inv()).coerceAtLeast(2)
                val left = (mappedLeft and 1.inv()).coerceIn(0, max(0, dispW - evenW))
                val top = (mappedTop and 1.inv()).coerceIn(0, max(0, dispH - evenH))
                val finalRect = Rect(left, top, left + evenW, top + evenH)

                selectedCropRect = if (finalRect.width() >= dispW - 2 && finalRect.height() >= dispH - 2) {
                    null
                } else {
                    finalRect
                }
                toast("Crop applied: ${finalRect.width()}x${finalRect.height()}")
            }
            dialog.dismiss()
        }

        dialog.show()
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    private fun generateFilmstripThumbnails() {
        ensureBackgroundThread {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoPath)
                val thumbCount = 7
                val step = if (durationMs > 0) durationMs / thumbCount else 1000L
                val thumbs = mutableListOf<Bitmap>()

                for (i in 0 until thumbCount) {
                    val timeUs = (i * step) * 1000L
                    val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    if (bmp != null) {
                        thumbs.add(bmp)
                    }
                }

                runOnUiThread {
                    binding.filmstripLayout.removeAllViews()
                    for (bmp in thumbs) {
                        val iv = ImageView(this@VideoEditorActivity).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            setImageBitmap(bmp)
                        }
                        binding.filmstripLayout.addView(iv)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }
    }

    private fun setupSaveButton() {
        binding.btnSaveEditedVideo.setOnClickListener {
            if (startCutMs >= endCutMs) {
                toast("Start time must be less than end time")
                return@setOnClickListener
            }

            exoPlayer?.pause()

            val parent = videoPath.getParentPath()
            val baseName = videoPath.getFilenameFromPath().substringBeforeLast('.')
            val outputPath = File(parent, "${baseName}_edited.mp4").absolutePath

            val progressDialog = ProgressDialog(this).apply {
                setMessage(getString(com.goodwy.commons.R.string.saving))
                setCancelable(false)
                show()
            }

            transformVideo(
                inputPath = videoPath,
                outputPath = outputPath,
                startMs = startCutMs,
                endMs = endCutMs,
                cropRect = selectedCropRect,
                speed = selectedSpeed,
                removeAudio = isMuted
            ) { success ->
                runOnUiThread {
                    try { progressDialog.dismiss() } catch (_: Exception) {}
                    if (success) {
                        rescanPaths(arrayListOf(outputPath)) {
                            toast(R.string.video_saved_successfully)
                            setResult(RESULT_OK, Intent().apply { putExtra("new_path", outputPath) })
                            finish()
                        }
                    } else {
                        toast(R.string.failed_to_save_video)
                    }
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun transformVideo(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        endMs: Long,
        cropRect: Rect?,
        speed: Float,
        removeAudio: Boolean,
        onComplete: (Boolean) -> Unit
    ) {
        try {
            val isTrimmed = startMs > 0L || (durationMs > 0L && endMs < durationMs - 50L)
            val mediaItemBuilder = MediaItem.Builder()
                .setUri(Uri.fromFile(File(inputPath)))

            if (isTrimmed) {
                val clippingConfig = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
                mediaItemBuilder.setClippingConfiguration(clippingConfig)
            }
            val mediaItem = mediaItemBuilder.build()

            val videoEffects = mutableListOf<Effect>()
            var cropW = videoWidth
            var cropH = videoHeight
            var areaRatio = 1.0

            if (cropRect != null && videoWidth > 0 && videoHeight > 0) {
                val left = (cropRect.left.toFloat() / videoWidth) * 2f - 1f
                val right = (cropRect.right.toFloat() / videoWidth) * 2f - 1f
                val top = 1f - (cropRect.top.toFloat() / videoHeight) * 2f
                val bottom = 1f - (cropRect.bottom.toFloat() / videoHeight) * 2f
                videoEffects.add(Crop(left, right, bottom, top))
                cropW = cropRect.width().coerceAtLeast(2)
                cropH = cropRect.height().coerceAtLeast(2)
                areaRatio = ((cropW.toDouble() * cropH.toDouble()) /
                    (videoWidth.toDouble() * videoHeight.toDouble())).coerceIn(0.05, 1.0)
            }

            val editedBuilder = EditedMediaItem.Builder(mediaItem)
                .setEffects(Effects(emptyList(), videoEffects))
                .setRemoveAudio(removeAudio)

            if (abs(speed - 1.0f) > 0.01f) {
                val constantSpeed = speed
                editedBuilder.setSpeed(object : SpeedProvider {
                    override fun getSpeed(presentationTimeUs: Long): Float = constantSpeed

                    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
                })
            }

            val editedMediaItem = editedBuilder.build()

            val outputFile = File(outputPath)
            if (outputFile.exists()) {
                outputFile.delete()
            }

            val speedScale = speed.toDouble().pow(0.4).coerceIn(0.75, 1.35)
            val targetBitrate = if (sourceVideoBitrate > 0) {
                val rawTarget = (sourceVideoBitrate.toDouble() * areaRatio.pow(0.8) * speedScale * 1.08).roundToInt()
                val minAllowed = min(sourceVideoBitrate, 300_000)
                val maxAllowed = min((sourceVideoBitrate * 1.15).roundToInt(), 50_000_000)
                rawTarget.coerceIn(minAllowed, maxAllowed)
            } else {
                val pixels = max(1L, cropW.toLong() * cropH.toLong())
                (pixels * 5L).coerceIn(1_500_000L, 20_000_000L).toInt()
            }

            val videoEncoderSettings = VideoEncoderSettings.Builder()
                .setBitrate(targetBitrate)
                .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                .build()

            val encoderFactory = DefaultEncoderFactory.Builder(this)
                .setRequestedVideoEncoderSettings(videoEncoderSettings)
                .setEnableFallback(true)
                .build()

            val muxerFactory = InAppMp4Muxer.Factory()
                .setAttemptStreamableOutputEnabled(false)

            val mainHandler = Handler(Looper.getMainLooper())
            val transformerBuilder = Transformer.Builder(this)
                .setEncoderFactory(encoderFactory)
                .setMuxerFactory(muxerFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        mainHandler.post { onComplete(true) }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        exportException.printStackTrace()
                        mainHandler.post { onComplete(false) }
                    }
                })

            if (sourceVideoMimeType == MimeTypes.VIDEO_H265 || sourceVideoMimeType == MimeTypes.VIDEO_H264) {
                transformerBuilder.setVideoMimeType(sourceVideoMimeType!!)
            }

            val transformer = transformerBuilder.build()

            mainHandler.post {
                try {
                    transformer.start(editedMediaItem, outputPath)
                } catch (e: Exception) {
                    e.printStackTrace()
                    onComplete(false)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            onComplete(false)
        }
    }

    private fun formatTimestamp(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    override fun onDestroy() {
        super.onDestroy()
        progressHandler.removeCallbacksAndMessages(null)
        exoPlayer?.release()
        exoPlayer = null
    }
}
