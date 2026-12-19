package com.goodwy.gallery.activities

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.ViewGroup
import android.widget.RelativeLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.REQUEST_CODE_SPEECH_INPUT
import com.goodwy.commons.helpers.VIEW_TYPE_GRID
import com.goodwy.commons.helpers.ensureBackgroundThread
import com.goodwy.commons.models.FileDirItem
import com.goodwy.commons.views.MyGridLayoutManager
import com.goodwy.gallery.R
import com.goodwy.gallery.adapters.MediaAdapter
import com.goodwy.gallery.asynctasks.GetMediaAsynctask
import com.goodwy.gallery.databinding.ActivitySearchBinding
import com.goodwy.gallery.extensions.*
import com.goodwy.gallery.helpers.GridSpacingItemDecoration
import com.goodwy.gallery.helpers.MediaFetcher
import com.goodwy.gallery.helpers.PATH
import com.goodwy.gallery.helpers.SHOW_ALL
import com.goodwy.gallery.helpers.VIDEO_PLAYER_APP
import com.goodwy.gallery.helpers.VIDEO_PLAYER_SYSTEM
import com.goodwy.gallery.interfaces.MediaOperationsListener
import com.goodwy.gallery.models.Medium
import com.goodwy.gallery.models.ThumbnailItem
import java.io.File
import java.util.Objects

class SearchActivity : SimpleActivity(), MediaOperationsListener {
    companion object {
        private const val SEARCH_DEBOUNCE_MS = 300L
    }

    override var isSearchBarEnabled = true

    private var mLastSearchedText = ""
    private val mSearchHandler = Handler(Looper.getMainLooper())
    private var mSearchGeneration = 0

    private var mCurrAsyncTask: GetMediaAsynctask? = null
    private var mAllMedia = ArrayList<ThumbnailItem>()
    private val pendingDeletedPaths: MutableSet<String> =
        java.util.Collections.synchronizedSet(HashSet<String>())
    private var isSpeechToTextAvailable = false
    private var wasKeyboardVisible = false

    private val binding by viewBinding(ActivitySearchBinding::inflate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        setupOptionsMenu()

        val scrollHorizontally = config.scrollHorizontally
        val view = if (scrollHorizontally) binding.searchFastscroller else binding.searchGrid
        setupEdgeToEdge(
            padTopSystem = listOf(binding.searchMenu),
            padBottomImeAndSystem = listOf(view)
        )
        binding.searchEmptyTextPlaceholder.setTextColor(getProperTextColor())
        getAllMedia()
        binding.searchFastscroller.updateColors(getProperPrimaryColor())

        if (scrollHorizontally) setupKeyboardListener()
    }

    override fun onResume() {
        super.onResume()
        updateMenuColors()
    }

    override fun onDestroy() {
        super.onDestroy()
        mCurrAsyncTask?.stopFetching()
        mSearchHandler.removeCallbacksAndMessages(null)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, resultData: Intent?) {
        super.onActivityResult(requestCode, resultCode, resultData)
        if (requestCode == REQUEST_CODE_SPEECH_INPUT && resultCode == RESULT_OK) {
            if (resultData != null) {
                val res = resultData.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                val speechToText = res?.firstOrNull().orEmpty()
                if (speechToText.isNotEmpty()) {
                    binding.searchMenu.setText(speechToText)
                }
            }
        }
    }

    private fun setupOptionsMenu() {
        binding.searchMenu.requireToolbar().inflateMenu(R.menu.menu_search)
        binding.searchMenu.toggleHideOnScroll(config.hideTopBarWhenScroll)

        if (baseConfig.useSpeechToText) {
            isSpeechToTextAvailable = isSpeechToTextAvailable()
            binding.searchMenu.showSpeechToText = isSpeechToTextAvailable
        }

        binding.searchMenu.setupMenu()
        binding.searchMenu.toggleForceArrowBackIcon(true)
        binding.searchMenu.focusView()
        binding.searchMenu.updateHintText(getString(com.goodwy.commons.R.string.search_files))

        binding.searchMenu.onSpeechToTextClickListener = {
            speechToText()
        }

        binding.searchMenu.onNavigateBackClickListener = {
            if (binding.searchMenu.getCurrentQuery().isEmpty()) {
                finish()
            } else {
                binding.searchMenu.closeSearch()
            }
        }

        binding.searchMenu.onSearchTextChangedListener = { text ->
            mLastSearchedText = text
            scheduleTextChanged(text)
            binding.searchMenu.clearSearch()
        }

        binding.searchMenu.requireToolbar().setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.toggle_filename -> toggleFilenameVisibility()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun updateMenuColors() {
        binding.searchMenu.updateColors()
    }

    // debounce keystrokes instead of re-filtering the whole media list on every one,
    // and drop results from a stale (superseded) search instead of letting them
    // overwrite a more recent one that happened to finish first
    private fun scheduleTextChanged(text: String) {
        val generation = ++mSearchGeneration
        mSearchHandler.removeCallbacksAndMessages(null)
        mSearchHandler.postDelayed({ textChanged(text, generation) }, SEARCH_DEBOUNCE_MS)
    }

    private fun textChanged(text: String, generation: Int) {
        ensureBackgroundThread {
            try {
                val filtered = mAllMedia.filter { it is Medium && it.name.contains(text, true) } as ArrayList
                filtered.sortBy { it is Medium && !it.name.startsWith(text, true) }
                val grouped = MediaFetcher(applicationContext).groupMedia(filtered as ArrayList<Medium>, "")
                runOnUiThread {
                    if (generation != mSearchGeneration) {
                        return@runOnUiThread
                    }

                    if (grouped.isEmpty()) {
                        binding.searchEmptyTextPlaceholder.text = getString(com.goodwy.commons.R.string.no_items_found)
                        binding.searchEmptyTextPlaceholder.beVisible()
                    } else {
                        binding.searchEmptyTextPlaceholder.beGone()
                    }

                    handleGridSpacing(grouped)
                    getMediaAdapter()?.updateMedia(grouped)
                }
            } catch (ignored: Exception) {
            }
        }
    }

    private fun setupAdapter() {
        val currAdapter = binding.searchGrid.adapter
        if (currAdapter == null) {
            MediaAdapter(this, mAllMedia.clone() as ArrayList<ThumbnailItem>, this, false, false, "", binding.searchGrid) {
                if (it is Medium) {
                    itemClicked(it.path)
                }
            }.apply {
                binding.searchGrid.adapter = this
            }
            setupLayoutManager()
            handleGridSpacing(mAllMedia)
        } else if (mLastSearchedText.isEmpty()) {
            (currAdapter as MediaAdapter).updateMedia(mAllMedia)
            handleGridSpacing(mAllMedia)
        } else {
            textChanged(mLastSearchedText, ++mSearchGeneration)
        }

        setupScrollDirection()
    }

    private fun handleGridSpacing(media: ArrayList<ThumbnailItem>) {
        val viewType = config.getFolderViewType(SHOW_ALL)
        if (viewType == VIEW_TYPE_GRID) {
            if (binding.searchGrid.itemDecorationCount > 0) {
                binding.searchGrid.removeItemDecorationAt(0)
            }

            val spanCount = config.mediaColumnCnt
            val spacing = config.thumbnailSpacing
            val decoration = GridSpacingItemDecoration(spanCount, spacing, config.scrollHorizontally, config.fileRoundedCorners, media, true)
            binding.searchGrid.addItemDecoration(decoration)
        }
    }

    private fun getMediaAdapter() = binding.searchGrid.adapter as? MediaAdapter

    private fun toggleFilenameVisibility() {
        config.displayFileNames = !config.displayFileNames
        getMediaAdapter()?.updateDisplayFilenames(config.displayFileNames)
    }

    private fun itemClicked(path: String) {
        if (!path.isVideoFast()) {
            openInViewPager(path)
            return
        }

        if (config.gestureVideoPlayer) {
            launchGesturePlayer(path)
        } else {
            openInViewPager(path)
        }
    }

    private fun openInViewPager(path: String) {
        Intent(this, ViewPagerActivity::class.java).apply {
            putExtra(PATH, path)
            putExtra(SHOW_ALL, false)
            startActivity(this)
        }
    }

    private fun setupLayoutManager() {
        val viewType = config.getFolderViewType(SHOW_ALL)
        if (viewType == VIEW_TYPE_GRID) {
            setupGridLayoutManager()
        } else {
            setupListLayoutManager()
        }
    }

    private fun setupGridLayoutManager() {
        val layoutManager = binding.searchGrid.layoutManager as MyGridLayoutManager
        if (config.scrollHorizontally) {
            layoutManager.orientation = RecyclerView.HORIZONTAL
            binding.searchGrid.layoutParams = RelativeLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
        } else {
            layoutManager.orientation = RecyclerView.VERTICAL
            binding.searchGrid.layoutParams = RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        layoutManager.spanCount = config.mediaColumnCnt
        val adapter = getMediaAdapter()
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (adapter?.isASectionTitle(position) == true) {
                    layoutManager.spanCount
                } else {
                    1
                }
            }
        }
    }

    private fun setupListLayoutManager() {
        val layoutManager = binding.searchGrid.layoutManager as MyGridLayoutManager
        layoutManager.spanCount = 1
        layoutManager.orientation = RecyclerView.VERTICAL
    }

    private fun setupScrollDirection() {
        val viewType = config.getFolderViewType(SHOW_ALL)
        val scrollHorizontally = config.scrollHorizontally && viewType == VIEW_TYPE_GRID
        binding.searchFastscroller.setScrollVertically(!scrollHorizontally)
    }

    private fun prunePendingDeleted(items: ArrayList<ThumbnailItem>, isFreshResult: Boolean): ArrayList<ThumbnailItem> {
        return synchronized(pendingDeletedPaths) {
            if (pendingDeletedPaths.isEmpty()) return@synchronized items
            if (isFreshResult) {
                val presentPaths = items.filterIsInstance<Medium>().mapTo(HashSet()) { it.path }
                pendingDeletedPaths.retainAll(presentPaths)
            }
            if (pendingDeletedPaths.isNotEmpty()) {
                MediaAdapter.pruneDeletedMedia(items, HashSet(pendingDeletedPaths)).first
            } else {
                items
            }
        }
    }

    private fun getAllMedia() {
        getCachedMedia("") {
            if (it.isNotEmpty()) {
                mAllMedia = prunePendingDeleted(it.clone() as ArrayList<ThumbnailItem>, isFreshResult = false)
            }
            runOnUiThread {
                setupAdapter()
            }
            startAsyncTask(false)
        }
    }

    private fun startAsyncTask(updateItems: Boolean) {
        mCurrAsyncTask?.stopFetching()
        val task = GetMediaAsynctask(applicationContext, "", showAll = true) {
            mAllMedia = prunePendingDeleted(it.clone() as ArrayList<ThumbnailItem>, isFreshResult = true)
            if (updateItems) {
                textChanged(mLastSearchedText, ++mSearchGeneration)
            }
        }
        mCurrAsyncTask = task
        task.execute()
    }

    override fun refreshItems() {
        startAsyncTask(true)
    }

    override fun tryDeleteFiles(fileDirItems: ArrayList<FileDirItem>, skipRecycleBin: Boolean) {
        val filtered = fileDirItems.filter { File(it.path).isFile && it.path.isMediaFile() } as ArrayList
        if (filtered.isEmpty()) {
            runOnUiThread { refreshItems() }
            return
        }

        val deletingPaths = filtered.map { it.path }
        pendingDeletedPaths.addAll(deletingPaths)
        mAllMedia = MediaAdapter.pruneDeletedMedia(mAllMedia, deletingPaths.toHashSet()).first

        if (config.useRecycleBin && !skipRecycleBin && !filtered.first().path.startsWith(galleryRecycleBinPath)) {
            val movingItems = resources.getQuantityString(com.goodwy.commons.R.plurals.moving_items_into_bin, filtered.size, filtered.size)
            toast(movingItems)

            movePathsInRecycleBin(deletingPaths as ArrayList<String>) {
                if (it) {
                    deleteFilteredFiles(filtered)
                } else {
                    pendingDeletedPaths.removeAll(deletingPaths.toSet())
                    toast(com.goodwy.commons.R.string.unknown_error_occurred)
                    runOnUiThread { refreshItems() }
                }
            }
        } else {
            val deletingItems = resources.getQuantityString(com.goodwy.commons.R.plurals.deleting_items, filtered.size, filtered.size)
            toast(deletingItems)
            deleteFilteredFiles(filtered)
        }
    }

    private fun deleteFilteredFiles(filtered: ArrayList<FileDirItem>) {
        val deletedPaths = filtered.mapTo(HashSet()) { it.path }
        deleteFiles(filtered) {
            if (!it) {
                pendingDeletedPaths.removeAll(deletedPaths)
                toast(com.goodwy.commons.R.string.unknown_error_occurred)
                runOnUiThread { refreshItems() }
                return@deleteFiles
            }

            mAllMedia = MediaAdapter.pruneDeletedMedia(mAllMedia, deletedPaths).first
            runOnUiThread {
                if (mLastSearchedText.isEmpty()) {
                    getMediaAdapter()?.updateMedia(mAllMedia)
                } else {
                    textChanged(mLastSearchedText, ++mSearchGeneration)
                }
            }

            ensureBackgroundThread {
                val useRecycleBin = config.useRecycleBin
                val parentPaths = HashSet<String>()
                filtered.forEach {
                    val parent = it.path.getParentPath()
                    if (parent.isNotEmpty()) {
                        parentPaths.add(parent)
                    }
                    if (it.path.startsWith(galleryRecycleBinPath) || !useRecycleBin) {
                        deleteDBPath(it.path)
                    }
                }
                parentPaths.forEach { parentPath ->
                    if (File(parentPath).exists()) {
                        updateDirectoryPath(parentPath)
                    }
                }
            }
        }
    }

    override fun selectedPaths(paths: ArrayList<String>) {}

    override fun updateMediaGridDecoration(media: ArrayList<ThumbnailItem>) {}

    // Goodwy
    private fun setupKeyboardListener() {
        binding.root.viewTreeObserver.addOnGlobalLayoutListener {
            val rootView = binding.root
            val displayMetrics = resources.displayMetrics
            val screenHeight = displayMetrics.heightPixels

            // We obtain the height of the visible area
            val rect = android.graphics.Rect()
            rootView.getWindowVisibleDisplayFrame(rect)

            // Calculate the height of the invisible area (potentially the keyboard)
            val heightDiff = screenHeight - rect.bottom

            val isKeyboardVisible = heightDiff > 200.dpToPx(this)

            if (wasKeyboardVisible && !isKeyboardVisible) {
                // The keyboard has just disappeared.
                onKeyboardHidden()
            }

            wasKeyboardVisible = isKeyboardVisible
        }
    }

    private fun onKeyboardHidden() {
        if (config.scrollHorizontally) {
            recreateLayoutManager()
        }
    }

    private fun recreateLayoutManager() {
        if (config.scrollHorizontally) {
            val oldAdapter = binding.searchGrid.adapter
            val scrollPosition = (binding.searchGrid.layoutManager as? GridLayoutManager)?.findFirstVisibleItemPosition() ?: 0

            // Save the adapter
            binding.searchGrid.adapter = null

            // Creating a new layoutManager
            val newLayoutManager = MyGridLayoutManager(this, config.mediaColumnCnt).apply {
                orientation = RecyclerView.HORIZONTAL
                spanCount = config.mediaColumnCnt
            }

            binding.searchGrid.layoutManager = newLayoutManager
            binding.searchGrid.adapter = oldAdapter
            binding.searchGrid.scrollToPosition(scrollPosition)
        }
    }
}
