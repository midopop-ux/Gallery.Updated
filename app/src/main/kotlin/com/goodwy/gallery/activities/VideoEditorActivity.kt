package com.goodwy.gallery.activities

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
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
import com.goodwy.commons.extensions.adjustAlpha
import com.goodwy.commons.extensions.applyColorFilter
import com.goodwy.commons.extensions.getAlertDialogBuilder
import com.goodwy.commons.extensions.getContrastColor
import com.goodwy.commons.extensions.getFilenameFromPath
import com.goodwy.commons.extensions.getParentPath
import com.goodwy.commons.extensions.getProperPrimaryColor
import com.goodwy.commons.extensions.getProperTextColor
import com.goodwy.commons.extensions.rescanPaths
import com.goodwy.commons.extensions.setupDialogStuff
import com.goodwy.commons.extensions.toast
import com.goodwy.commons.helpers.ensureBackgroundThread
import com.goodwy.commons.views.MyTextView
import com.goodwy.gallery.R
import com.goodwy.gallery.databinding.ActivityVideoEditorBinding
import com.google.android.material.button.MaterialButton
import java.io.File
import java.util.ArrayDeque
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
    private var isFullscreenPreview: Boolean = false
    private var savingDialog: AlertDialog? = null
    private var previewSurface: android.view.Surface? = null
    private var navBarBottomInset: Int = 0
    private var baseOverlayBottomPad: Int = 0

    private data class VideoEditSnapshot(
        val startCutMs: Long,
        val endCutMs: Long,
        val selectedCropRect: Rect?,
        val selectedSpeed: Float,
        val isMuted: Boolean
    )

    private val progressHandler = Handler(Looper.getMainLooper())
    private var isDraggingStart = false
    private var isDraggingEnd = false
    private var dragStartSnapshot: VideoEditSnapshot? = null
    private var isRestoringHistory = false
    private val undoStack = ArrayDeque<VideoEditSnapshot>()
    private val redoStack = ArrayDeque<VideoEditSnapshot>()
    private val maxHistorySize = 20

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupEdgeToEdge(
            padTopSystem = listOf(binding.editorTopBar),
            padBottomSystem = listOf(binding.bottomControlsCard)
        )
        baseOverlayBottomPad = binding.previewOverlayControls.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.videoPreviewHolder) { _, insets ->
            navBarBottomInset = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            if (isFullscreenPreview) {
                binding.previewOverlayControls.updatePadding(bottom = baseOverlayBottomPad + navBarBottomInset)
            }
            insets
        }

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
        applyEditorTheme()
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

    private fun captureEditSnapshot(): VideoEditSnapshot = VideoEditSnapshot(
        startCutMs = startCutMs,
        endCutMs = endCutMs,
        selectedCropRect = selectedCropRect?.let { Rect(it) },
        selectedSpeed = selectedSpeed,
        isMuted = isMuted
    )

    private fun pushHistorySnapshot(snapshot: VideoEditSnapshot = captureEditSnapshot()) {
        if (undoStack.lastOrNull() == snapshot) return
        undoStack.addLast(snapshot)
        if (undoStack.size > maxHistorySize) {
            undoStack.removeFirst()
        }
        redoStack.clear()
        updateHistoryButtons()
    }

    private fun undoEdit() {
        if (undoStack.isEmpty()) return
        redoStack.addLast(captureEditSnapshot())
        restoreEditSnapshot(undoStack.removeLast())
    }

    private fun redoEdit() {
        if (redoStack.isEmpty()) return
        undoStack.addLast(captureEditSnapshot())
        restoreEditSnapshot(redoStack.removeLast())
    }

    private fun restoreEditSnapshot(snapshot: VideoEditSnapshot) {
        val trimChanged = startCutMs != snapshot.startCutMs || endCutMs != snapshot.endCutMs
        isRestoringHistory = true
        try {
            startCutMs = snapshot.startCutMs
            endCutMs = snapshot.endCutMs
            selectedCropRect = snapshot.selectedCropRect?.let { Rect(it) }
            selectedSpeed = snapshot.selectedSpeed
            isMuted = snapshot.isMuted

            updateHandlePositions()
            updateTimeLabels()
            val speedRadioId = when (selectedSpeed) {
                0.5f -> R.id.speed05x
                1.5f -> R.id.speed15x
                2.0f -> R.id.speed2x
                else -> R.id.speed1x
            }
            binding.speedOptionsGroup.check(speedRadioId)
            exoPlayer?.setPlaybackSpeed(selectedSpeed)
            exoPlayer?.volume = if (isMuted) 0f else 1f
            binding.btnToggleMute.setImageResource(
                if (isMuted) R.drawable.ic_vector_no_sound else R.drawable.ic_volume_up_vector
            )
            if (trimChanged) {
                exoPlayer?.seekTo(startCutMs)
            }
        } finally {
            isRestoringHistory = false
        }
        updateHistoryButtons()
    }

    private fun updateHistoryButtons() {
        val canUndo = undoStack.isNotEmpty()
        val canRedo = redoStack.isNotEmpty()
        binding.btnUndo.isEnabled = canUndo
        binding.btnUndo.alpha = if (canUndo) 1.0f else 0.3f
        binding.btnRedo.isEnabled = canRedo
        binding.btnRedo.alpha = if (canRedo) 1.0f else 0.3f
    }

    private fun setupTopBar() {
        binding.btnBack.setImageResource(com.goodwy.commons.R.drawable.ic_chevron_left_vector)
        binding.btnBack.setOnClickListener {
            finish()
        }
        binding.btnUndo.setOnClickListener { undoEdit() }
        binding.btnRedo.setOnClickListener { redoEdit() }
        updateHistoryButtons()
    }

    private fun setupPlayer() {
        val player = ExoPlayer.Builder(this).build()
        exoPlayer = player

        binding.videoPreviewHolder.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateVideoSurfaceAspectRatio()
        }

        binding.editorVideoSurface.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                previewSurface?.release()
                val newSurface = android.view.Surface(surface)
                previewSurface = newSurface
                player.setVideoSurface(newSurface)
                updateVideoSurfaceAspectRatio()
            }

            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                player.setVideoSurface(null)
                previewSurface?.release()
                previewSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) {}
        }

        if (binding.editorVideoSurface.isAvailable) {
            binding.editorVideoSurface.surfaceTexture?.let { texture ->
                previewSurface?.release()
                val newSurface = android.view.Surface(texture)
                previewSurface = newSurface
                player.setVideoSurface(newSurface)
            }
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

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                @Suppress("DEPRECATION")
                val rotated = videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270
                val w = if (rotated) videoSize.height else videoSize.width
                val h = if (rotated) videoSize.width else videoSize.height
                if ((videoWidth <= 0 || videoHeight <= 0) && w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                }
                updateVideoSurfaceAspectRatio()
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
            pushHistorySnapshot()
            isMuted = !isMuted
            player.volume = if (isMuted) 0f else 1f
            binding.btnToggleMute.setImageResource(
                if (isMuted) R.drawable.ic_vector_no_sound else R.drawable.ic_volume_up_vector
            )
        }

        binding.btnFullscreen.setOnClickListener {
            setFullscreenPreview(!isFullscreenPreview)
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

    private fun updateVideoSurfaceAspectRatio() {
        val holderW = binding.videoPreviewHolder.width
        val holderH = binding.videoPreviewHolder.height
        if (holderW <= 0 || holderH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val scale = min(holderW.toFloat() / videoWidth.toFloat(), holderH.toFloat() / videoHeight.toFloat())
        val targetW = (videoWidth * scale).roundToInt().coerceAtLeast(1)
        val targetH = (videoHeight * scale).roundToInt().coerceAtLeast(1)

        val lp = binding.editorVideoSurface.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            binding.editorVideoSurface.layoutParams = lp
        }
    }

    private fun setFullscreenPreview(enabled: Boolean) {
        isFullscreenPreview = enabled
        binding.editorTopBar.visibility = if (enabled) View.GONE else View.VISIBLE
        binding.bottomControlsCard.visibility = if (enabled) View.GONE else View.VISIBLE
        binding.previewOverlayControls.updatePadding(
            bottom = baseOverlayBottomPad + if (enabled) navBarBottomInset else 0
        )
        binding.videoPreviewHolder.post {
            updateVideoSurfaceAspectRatio()
        }
    }

    private fun applyEditorTheme() {
        val accentColor = getProperPrimaryColor()
        val contrastColor = accentColor.getContrastColor()
        val accentList = ColorStateList.valueOf(accentColor)

        binding.btnSaveEditedVideo.backgroundTintList = accentList
        binding.btnSaveEditedVideo.setTextColor(contrastColor)
        binding.btnSaveEditedVideo.iconTint = ColorStateList.valueOf(contrastColor)

        binding.handleStart.backgroundTintList = accentList
        binding.handleStart.applyColorFilter(contrastColor)
        binding.handleEnd.backgroundTintList = accentList
        binding.handleEnd.applyColorFilter(contrastColor)

        val density = resources.displayMetrics.density
        binding.trimHighlightRect.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setStroke((2f * density).roundToInt().coerceAtLeast(1), accentColor)
            setColor(accentColor.adjustAlpha(0.15f))
        }

        listOf(binding.speed05x, binding.speed1x, binding.speed15x, binding.speed2x).forEach { rb ->
            rb.buttonTintList = accentList
        }
        selectTab(if (binding.speedOptionsGroup.visibility == View.VISIBLE) "speed" else "trim")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTimeline() {
        updateTimeLabels()

        binding.timelineContainer.post {
            updateHandlePositions()
        }
        binding.timelineContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateHandlePositions()
        }

        binding.handleStart.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingStart = true
                    dragStartSnapshot = captureEditSnapshot()
                    exoPlayer?.pause()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingStart && durationMs > 0) {
                        val loc = IntArray(2)
                        binding.timelineContainer.getLocationOnScreen(loc)
                        val trackWidth = (binding.timelineContainer.width - binding.handleStart.width - binding.handleEnd.width).coerceAtLeast(1)
                        val rawX = event.rawX - loc[0] - (binding.handleStart.width / 2f)
                        val ratio = (rawX / trackWidth).coerceIn(0f, 1f)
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
                    dragStartSnapshot?.let { before ->
                        if (before.startCutMs != startCutMs || before.endCutMs != endCutMs) {
                            pushHistorySnapshot(before)
                        }
                        dragStartSnapshot = null
                    }
                    true
                }
                else -> false
            }
        }

        binding.handleEnd.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingEnd = true
                    dragStartSnapshot = captureEditSnapshot()
                    exoPlayer?.pause()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingEnd && durationMs > 0) {
                        val loc = IntArray(2)
                        binding.timelineContainer.getLocationOnScreen(loc)
                        val trackWidth = (binding.timelineContainer.width - binding.handleStart.width - binding.handleEnd.width).coerceAtLeast(1)
                        val rawX = event.rawX - loc[0] - binding.handleStart.width - (binding.handleEnd.width / 2f)
                        val ratio = (rawX / trackWidth).coerceIn(0f, 1f)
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
                    dragStartSnapshot?.let { before ->
                        if (before.startCutMs != startCutMs || before.endCutMs != endCutMs) {
                            pushHistorySnapshot(before)
                        }
                        dragStartSnapshot = null
                    }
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
        highlightParams.leftMargin = startX
        highlightParams.width = max(0, endX + handleW - startX)
        binding.trimHighlightRect.layoutParams = highlightParams
    }

    private fun updateTimeLabels() {
        binding.tvStartTime.text = formatTimestamp(startCutMs)
        binding.tvEndTime.text = formatTimestamp(endCutMs)
        val total = max(0L, endCutMs - startCutMs)
        binding.tvTotalDuration.text = getString(R.string.total_duration_format, formatTimestamp(total))
    }

    private fun setupPrecisionButtons() {
        val stepMs = 200L

        binding.btnStartMinus.setOnClickListener {
            val newStart = max(0L, startCutMs - stepMs)
            if (newStart != startCutMs) {
                pushHistorySnapshot()
                startCutMs = newStart
                updateHandlePositions()
                updateTimeLabels()
                exoPlayer?.seekTo(startCutMs)
            }
        }

        binding.btnStartPlus.setOnClickListener {
            if (startCutMs + stepMs < endCutMs - 500L) {
                pushHistorySnapshot()
                startCutMs += stepMs
                updateHandlePositions()
                updateTimeLabels()
                exoPlayer?.seekTo(startCutMs)
            }
        }

        binding.btnEndMinus.setOnClickListener {
            if (endCutMs - stepMs > startCutMs + 500L) {
                pushHistorySnapshot()
                endCutMs -= stepMs
                updateHandlePositions()
                updateTimeLabels()
                exoPlayer?.seekTo(endCutMs)
            }
        }

        binding.btnEndPlus.setOnClickListener {
            val newEnd = min(durationMs, endCutMs + stepMs)
            if (newEnd != endCutMs) {
                pushHistorySnapshot()
                endCutMs = newEnd
                updateHandlePositions()
                updateTimeLabels()
                exoPlayer?.seekTo(endCutMs)
            }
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
            val newSpeed = when (checkedId) {
                R.id.speed05x -> 0.5f
                R.id.speed15x -> 1.5f
                R.id.speed2x -> 2.0f
                else -> 1.0f
            }
            if (!isRestoringHistory && newSpeed != selectedSpeed) {
                pushHistorySnapshot()
            }
            selectedSpeed = newSpeed
            exoPlayer?.setPlaybackSpeed(selectedSpeed)
        }
    }

    private fun selectTab(tab: String) {
        val accentColor = getProperPrimaryColor()
        val contrastColor = accentColor.getContrastColor()
        val selectedTint = ColorStateList.valueOf(accentColor)
        val unselectedTint = ColorStateList.valueOf(Color.parseColor("#2A2A2A"))

        fun applyTabStyle(view: android.widget.TextView, selected: Boolean) {
            view.setBackgroundResource(if (selected) R.drawable.bg_pill_button_selected else R.drawable.bg_pill_button)
            view.backgroundTintList = if (selected) selectedTint else unselectedTint
            view.setTextColor(if (selected) contrastColor else Color.WHITE)
        }

        applyTabStyle(binding.tabTrim, tab == "trim")
        applyTabStyle(binding.tabCrop, tab == "crop")
        applyTabStyle(binding.tabSpeed, tab == "speed")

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
            toast(R.string.could_not_extract_frame)
            return
        }

        val cropView = LayoutInflater.from(this).inflate(R.layout.dialog_interactive_crop, null)
        val cropImageView = cropView.findViewById<CropImageView>(R.id.videoInteractiveCropImageView)
        val controlsHolder = cropView.findViewById<View>(R.id.cropControlsHolder)
        val btnCancel = cropView.findViewById<MaterialButton>(R.id.btnCancelInteractiveCrop)
        val btnApply = cropView.findViewById<MaterialButton>(R.id.btnApplyInteractiveCrop)

        val accentColor = getProperPrimaryColor()
        btnApply.backgroundTintList = ColorStateList.valueOf(accentColor)
        btnApply.setTextColor(accentColor.getContrastColor())

        val baseBottomPad = controlsHolder.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(controlsHolder) { view, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = baseBottomPad + navInsets.bottom)
            insets
        }

        cropImageView.setImageBitmap(safeFrame)
        cropImageView.setFixedAspectRatio(false)

        val prevCrop = selectedCropRect
        if (prevCrop != null && videoWidth > 0 && videoHeight > 0) {
            cropImageView.post {
                val sx = safeFrame.width.toFloat() / videoWidth.toFloat()
                val sy = safeFrame.height.toFloat() / videoHeight.toFloat()
                cropImageView.cropRect = Rect(
                    (prevCrop.left * sx).roundToInt().coerceIn(0, max(0, safeFrame.width - 1)),
                    (prevCrop.top * sy).roundToInt().coerceIn(0, max(0, safeFrame.height - 1)),
                    (prevCrop.right * sx).roundToInt().coerceIn(1, safeFrame.width),
                    (prevCrop.bottom * sy).roundToInt().coerceIn(1, safeFrame.height)
                )
            }
        }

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

                val newCropRect = if (finalRect.width() >= dispW - 2 && finalRect.height() >= dispH - 2) {
                    null
                } else {
                    finalRect
                }
                if (newCropRect != selectedCropRect) {
                    pushHistorySnapshot()
                    selectedCropRect = newCropRect
                }
                toast(getString(R.string.crop_applied_format, finalRect.width(), finalRect.height()))
            }
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            selectTab(if (binding.speedOptionsGroup.visibility == View.VISIBLE) "speed" else "trim")
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.parseColor("#121212")))
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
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

    private fun showSavingDialog() {
        dismissSavingDialog()
        val accentColor = getProperPrimaryColor()
        val textColor = getProperTextColor()
        val pad = resources.getDimensionPixelSize(com.goodwy.commons.R.dimen.activity_margin)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(this@VideoEditorActivity).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(accentColor)
            })
            addView(MyTextView(this@VideoEditorActivity).apply {
                text = getString(com.goodwy.commons.R.string.saving)
                setTextColor(textColor)
                textSize = 15f
                setPadding(pad, 0, 0, 0)
            })
        }
        getAlertDialogBuilder()
            .setCancelable(false)
            .apply {
                setupDialogStuff(container, this) { alertDialog ->
                    alertDialog.setCancelable(false)
                    alertDialog.setCanceledOnTouchOutside(false)
                    savingDialog = alertDialog
                }
            }
    }

    private fun dismissSavingDialog() {
        try {
            savingDialog?.dismiss()
        } catch (_: Exception) {}
        savingDialog = null
    }

    private fun setupSaveButton() {
        binding.btnSaveEditedVideo.setOnClickListener {
            if (startCutMs >= endCutMs) {
                toast(R.string.invalid_trim_range)
                return@setOnClickListener
            }

            exoPlayer?.pause()

            val parent = videoPath.getParentPath()
            val baseName = videoPath.getFilenameFromPath().substringBeforeLast('.')
            val outputPath = File(parent, "${baseName}_edited.mp4").absolutePath

            showSavingDialog()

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
                    dismissSavingDialog()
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
            val tempOutputFile = File(outputFile.parentFile, ".${outputFile.nameWithoutExtension}_${System.currentTimeMillis()}.tmp.mp4")
            if (tempOutputFile.exists()) {
                tempOutputFile.delete()
            }

            val preferredMime = sourceVideoMimeType
            val needsH264Fallback = preferredMime == MimeTypes.VIDEO_H265 &&
                !hasCapableVideoEncoder(MimeTypes.VIDEO_H265, cropW, cropH)
            val effectiveMime = when {
                needsH264Fallback -> MimeTypes.VIDEO_H264
                preferredMime == MimeTypes.VIDEO_H265 || preferredMime == MimeTypes.VIDEO_H264 -> preferredMime
                else -> null
            }

            val speedScale = speed.toDouble().pow(0.4).coerceIn(0.75, 1.35)
            val codecMultiplier = if (needsH264Fallback) 1.40 else 1.0
            val targetBitrate = if (sourceVideoBitrate > 0) {
                val baseHeadroom = if (sourceVideoBitrate < 4_000_000) 1.15 else 1.08
                val rawTarget = (sourceVideoBitrate.toDouble() * areaRatio.pow(0.8) * speedScale * baseHeadroom * codecMultiplier).roundToInt()
                val minAllowed = min(sourceVideoBitrate, 300_000)
                val speedMaxFactor = if (speed > 1.01f) (1.15 * speedScale).coerceAtMost(1.60) else 1.15
                val maxAllowed = min((sourceVideoBitrate * speedMaxFactor * codecMultiplier).roundToInt(), 50_000_000)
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
                        ensureBackgroundThread {
                            val committed = try {
                                if (tempOutputFile.exists() && tempOutputFile.length() > 0L) {
                                    if (outputFile.exists()) {
                                        outputFile.delete()
                                    }
                                    if (!tempOutputFile.renameTo(outputFile)) {
                                        tempOutputFile.copyTo(outputFile, overwrite = true)
                                        tempOutputFile.delete()
                                    }
                                    outputFile.exists() && outputFile.length() > 0L
                                } else {
                                    false
                                }
                            } catch (_: Exception) {
                                false
                            }
                            if (!committed) {
                                try { tempOutputFile.delete() } catch (_: Exception) {}
                            }
                            mainHandler.post { onComplete(committed) }
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        try { tempOutputFile.delete() } catch (_: Exception) {}
                        exportException.printStackTrace()
                        mainHandler.post { onComplete(false) }
                    }
                })

            if (effectiveMime != null) {
                transformerBuilder.setVideoMimeType(effectiveMime)
            }

            val transformer = transformerBuilder.build()

            mainHandler.post {
                try {
                    transformer.start(editedMediaItem, tempOutputFile.absolutePath)
                } catch (e: Exception) {
                    try { tempOutputFile.delete() } catch (_: Exception) {}
                    e.printStackTrace()
                    onComplete(false)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            onComplete(false)
        }
    }

    private fun hasCapableVideoEncoder(mime: String, width: Int, height: Int): Boolean {
        return try {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            codecList.codecInfos.any { info ->
                if (!info.isEncoder) return@any false
                if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) return@any false
                val caps = try {
                    info.getCapabilitiesForType(mime).videoCapabilities
                } catch (_: Exception) {
                    null
                }
                caps != null && (width <= 0 || height <= 0 || caps.isSizeSupported(width, height) || caps.isSizeSupported(height, width))
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun formatTimestamp(ms: Long): String {
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    override fun onPause() {
        super.onPause()
        exoPlayer?.pause()
    }

    override fun onBackPressed() {
        if (isFullscreenPreview) {
            setFullscreenPreview(false)
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        dismissSavingDialog()
        progressHandler.removeCallbacksAndMessages(null)
        exoPlayer?.release()
        exoPlayer = null
        previewSurface?.release()
        previewSurface = null
    }
}
