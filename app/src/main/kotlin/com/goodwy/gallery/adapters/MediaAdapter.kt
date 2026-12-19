package com.goodwy.gallery.adapters

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.Target
import com.goodwy.gallery.extensions.updateDateTimeForPaths
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.qtalk.recyclerviewfastscroller.RecyclerViewFastScroller
import com.goodwy.commons.activities.BaseSimpleActivity
import com.goodwy.commons.adapters.MyRecyclerViewAdapter
import com.goodwy.commons.dialogs.PropertiesDialog
import com.goodwy.commons.dialogs.RenameDialog
import com.goodwy.commons.dialogs.RenameItemDialog
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.*
import com.goodwy.commons.interfaces.ItemTouchHelperContract
import com.goodwy.commons.models.FileDirItem
import com.goodwy.commons.views.MyRecyclerView
import com.goodwy.gallery.R
import com.goodwy.gallery.activities.EditActivity
import com.goodwy.gallery.activities.ViewPagerActivity
import com.goodwy.gallery.databinding.*
import com.goodwy.gallery.dialogs.DeleteWithRememberDialog
import com.goodwy.gallery.extensions.*
import com.goodwy.gallery.helpers.*
import com.goodwy.gallery.interfaces.MediaOperationsListener
import com.goodwy.gallery.models.Medium
import com.goodwy.gallery.models.ThumbnailItem
import com.goodwy.gallery.models.ThumbnailSection

class MediaAdapter(
    activity: BaseSimpleActivity,
    var media: ArrayList<ThumbnailItem>,
    val listener: MediaOperationsListener?,
    val isAGetIntent: Boolean,
    val allowMultiplePicks: Boolean,
    val path: String,
    private val mediaRecyclerView: MyRecyclerView,
    val swipeRefreshLayout: SwipeRefreshLayout? = null,
    itemClick: (Any) -> Unit
) : MyRecyclerViewAdapter(activity, mediaRecyclerView, itemClick), ItemTouchHelperContract,
    RecyclerViewFastScroller.OnPopupTextUpdate {

    private val ITEM_SECTION = 0
    private val ITEM_MEDIUM_VIDEO_PORTRAIT = 1
    private val ITEM_MEDIUM_PHOTO = 2

    private val config = activity.config
    private val viewType = config.getFolderViewType(if (config.showAll) SHOW_ALL else path)
    private val isListViewType = viewType == VIEW_TYPE_LIST
    private var rotatedImagePaths = ArrayList<String>()
    private var currentMediaHash = media.hashCode()
    private val hasOTGConnected = activity.hasOTGConnected()

    private var scrollHorizontally = config.scrollHorizontally
    private var animateGifs = config.animateGifs
    private var cropThumbnails = config.cropThumbnails
    private var displayFilenames = config.displayFileNames
    private var showFileTypes = config.showThumbnailFileTypes

    var sorting = config.getFolderSorting(if (config.showAll) SHOW_ALL else path)
    var dateFormat = config.dateFormat
    var timeFormat = activity.getTimeFormat()
    var actModeCallbacks = actModeCallback

    private val keyToPositionCache = mutableMapOf<Int, Int>()
    private val preloadTargets = mutableListOf<Target<*>>()
    private val adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var updateMediaJob: Job? = null

    private val highPriorityLookAheadItems = 12
    private val prefetchItemBudget = 48
    private val prefetchSizeBudgetBytes = 24L * 1024L * 1024L
    private val prefetchDebounceMs = 100L
    private var cachedThumbnailSize = 0
    private val selectionKeyByPath = mutableMapOf<String, Int>()
    private val pathBySelectionKey = mutableMapOf<Int, String>()
    private var nextSelectionKey = 1

    init {
        setupDragListener(true)
        rebuildPositionCaches()
    }

    override fun getActionMenuId() = R.menu.cab_media

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = if (viewType == ITEM_SECTION) {
            ThumbnailSectionBinding.inflate(layoutInflater, parent, false)
        } else {
            if (isListViewType) {
                if (viewType == ITEM_MEDIUM_PHOTO) {
                    PhotoItemListBinding.inflate(layoutInflater, parent, false)
                } else {
                    VideoItemListBinding.inflate(layoutInflater, parent, false)
                }
            } else {
                if (viewType == ITEM_MEDIUM_PHOTO) {
                    PhotoItemGridBinding.inflate(layoutInflater, parent, false)
                } else {
                    VideoItemGridBinding.inflate(layoutInflater, parent, false)
                }
            }
        }
        return createViewHolder(binding.root)
    }

    override fun onBindViewHolder(holder: MyRecyclerViewAdapter.ViewHolder, position: Int) {
        val tmbItem = media.getOrNull(position) ?: return
        val allowLongPress = (!isAGetIntent || allowMultiplePicks) && tmbItem is Medium
        holder.bindView(tmbItem, tmbItem is Medium, allowLongPress) { itemView, adapterPosition ->
            if (tmbItem is Medium) {
                setupThumbnail(itemView, tmbItem, adapterPosition)
            } else {
                setupSection(itemView, tmbItem as ThumbnailSection)
            }
        }
        bindViewHolder(holder)
    }

    override fun getItemCount() = media.size

    override fun getItemViewType(position: Int): Int {
        val tmbItem = media[position]
        return when {
            tmbItem is ThumbnailSection -> ITEM_SECTION
            (tmbItem as Medium).isVideo() || tmbItem.isPortrait() -> ITEM_MEDIUM_VIDEO_PORTRAIT
            else -> ITEM_MEDIUM_PHOTO
        }
    }

    override fun prepareActionMode(menu: Menu) {
        val selectedItems = getSelectedItems()
        listener?.onSelectionChanged(selectedItems)
        if (selectedItems.isEmpty()) {
            return
        }

        val isOneItemSelected = isOneItemSelected()
        val selectedPaths = selectedItems.map { it.path } as ArrayList<String>
        val isInRecycleBin = selectedItems.firstOrNull()?.getIsInRecycleBin() == true
        val photoCount = selectedItems.filterIsInstance<Medium>().count { !it.isVideo() }
        menu.apply {
            findItem(R.id.cab_rename).isVisible = !isInRecycleBin
            findItem(R.id.cab_add_to_favorites).isVisible = !isInRecycleBin
            findItem(R.id.cab_fix_date_taken).isVisible = !isInRecycleBin
            findItem(R.id.cab_change_date_time).isVisible = !isInRecycleBin
            findItem(R.id.cab_move_to).isVisible = !isInRecycleBin
            findItem(R.id.cab_open_with).isVisible = isOneItemSelected
            findItem(R.id.cab_edit).isVisible = isOneItemSelected
            findItem(R.id.cab_freestyle_collage)?.isVisible = !isInRecycleBin && photoCount >= 2
            findItem(R.id.cab_set_as).isVisible = isOneItemSelected
            findItem(R.id.cab_resize).isVisible = canResize(selectedItems)
            findItem(R.id.cab_confirm_selection).isVisible = isAGetIntent && allowMultiplePicks && selectedKeys.isNotEmpty()
            findItem(R.id.cab_restore_recycle_bin_files).isVisible = selectedPaths.all { it.startsWith(activity.galleryRecycleBinPath) }
            findItem(R.id.cab_create_shortcut).isVisible = isOneItemSelected

            checkHideBtnVisibility(this, selectedItems)
            checkFavoriteBtnVisibility(this, selectedItems)

            com.goodwy.gallery.dialogs.MenuCustomizer.applyMenuCustomization(activity, "cab_media", this)
        }
    }

    private fun customizeCabMenu() {
        val allItems = mutableListOf<com.goodwy.gallery.dialogs.CustomMenuItem>()
        val menu = actMode?.menu ?: return
        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            if (item.itemId != R.id.menu_customize_options && item.title != null) {
                allItems.add(com.goodwy.gallery.dialogs.CustomMenuItem(item.itemId, item.title.toString(), item.icon))
            }
        }
        com.goodwy.gallery.dialogs.MenuCustomizer.showDialog(activity, "cab_media", allItems) {
            actMode?.invalidate()
        }
    }

    override fun actionItemPressed(id: Int) {
        if (id == R.id.menu_customize_options) {
            customizeCabMenu()
            return
        }

        if (selectedKeys.isEmpty()) {
            return
        }

        when (id) {
            R.id.cab_confirm_selection -> confirmSelection()
            R.id.cab_properties -> showProperties()
            R.id.cab_rename -> checkMediaManagementAndRename()
            R.id.cab_edit -> editFile()
            R.id.cab_freestyle_collage -> startCollage()
            R.id.cab_hide -> toggleFileVisibility(true)
            R.id.cab_unhide -> toggleFileVisibility(false)
            R.id.cab_add_to_favorites -> toggleFavorites(true)
            R.id.cab_remove_from_favorites -> toggleFavorites(false)
            R.id.cab_restore_recycle_bin_files -> restoreFiles()
            R.id.cab_share -> shareMedia()
            R.id.cab_rotate_right -> rotateSelection(90)
            R.id.cab_rotate_left -> rotateSelection(270)
            R.id.cab_rotate_one_eighty -> rotateSelection(180)
            R.id.cab_copy_to -> checkMediaManagementAndCopy(true)
            R.id.cab_move_to -> moveFilesTo()
            R.id.cab_create_shortcut -> createShortcut()
            R.id.cab_select_all -> selectAll()
            R.id.cab_open_with -> openPath()
            R.id.cab_fix_date_taken -> fixDateTaken()
            R.id.cab_change_date_time -> changeDateTime()
            R.id.cab_set_as -> setAs()
            R.id.cab_resize -> resize()
            R.id.cab_delete -> checkDeleteConfirmation()
        }
    }

    override fun getSelectableItemCount() = media.count { it is Medium }

    override fun getIsItemSelectable(position: Int) = !isASectionTitle(position)

    override fun getItemSelectionKey(position: Int) = (media.getOrNull(position) as? Medium)?.path?.let(::getOrCreateSelectionKey)

//    override fun getItemKeyPosition(key: Int) = media.indexOfFirst { (it as? Medium)?.path?.hashCode() == key }
    override fun getItemKeyPosition(key: Int): Int {
        val path = pathBySelectionKey[key]
        return keyToPositionCache[key] ?: media.indexOfFirst { (it as? Medium)?.path == path }
    }

    override fun onActionModeCreated() {
        swipeRefreshLayout?.isRefreshing = false
        swipeRefreshLayout?.isEnabled = false
    }

    override fun onActionModeDestroyed() {
        swipeRefreshLayout?.isEnabled = activity.config.enablePullToRefresh
        rebuildSelectionKeyCache()
        listener?.onSelectionChanged(emptyList())
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        if (!activity.isDestroyed) {
            val tmb = holder.itemView.findViewById<ImageView>(R.id.medium_thumbnail)
            if (tmb != null) {
                Glide.with(activity).clear(tmb)
                tmb.tag = null
                tmb.setImageDrawable(null)
                tmb.scaleType = if (cropThumbnails) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            }
        }
    }

    private val prefetchHandler = Handler(Looper.getMainLooper())
    private val prefetchOnScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            super.onScrolled(recyclerView, dx, dy)
            prefetchHandler.removeCallbacksAndMessages(null)
            prefetchHandler.postDelayed({ prefetchVisibleRangeThumbnails() }, prefetchDebounceMs)
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        prefetchHandler.removeCallbacksAndMessages(null)
        recyclerView.removeOnScrollListener(prefetchOnScrollListener)
        adapterScope.cancel()
        clearPrefetchRequests()
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerView.addOnScrollListener(prefetchOnScrollListener)
        prefetchVisibleRangeThumbnails()
    }

    fun isASectionTitle(position: Int) = media.getOrNull(position) is ThumbnailSection

    private fun checkHideBtnVisibility(menu: Menu, selectedItems: ArrayList<Medium>) {
        val isInRecycleBin = selectedItems.firstOrNull()?.getIsInRecycleBin() == true
        menu.findItem(R.id.cab_hide).isVisible = (!isRPlus() || isExternalStorageManager()) && !isInRecycleBin && selectedItems.any { !it.isHidden() }
        menu.findItem(R.id.cab_unhide).isVisible = (!isRPlus() || isExternalStorageManager()) && !isInRecycleBin && selectedItems.any { it.isHidden() }
    }

    private fun checkFavoriteBtnVisibility(menu: Menu, selectedItems: ArrayList<Medium>) {
        menu.findItem(R.id.cab_add_to_favorites).isVisible = selectedItems.none { it.getIsInRecycleBin() } && selectedItems.any { !it.isFavorite }
        menu.findItem(R.id.cab_remove_from_favorites).isVisible = selectedItems.none { it.getIsInRecycleBin() } && selectedItems.any { it.isFavorite }
    }

    private fun confirmSelection() {
        listener?.selectedPaths(getSelectedPaths())
    }

    private fun showProperties() {
        if (selectedKeys.size <= 1) {
            val path = getFirstSelectedItemPath() ?: return
            PropertiesDialog(activity, path, config.shouldShowHidden)
        } else {
            val paths = getSelectedPaths()
            PropertiesDialog(activity, paths, config.shouldShowHidden)
        }
    }

    private fun checkMediaManagementAndRename() {
        activity.handleMediaManagementPrompt {
            renameFile()
        }
    }

    private fun renameFile() {
        val firstPath = getFirstSelectedItemPath() ?: return

        val isSDOrOtgRootFolder = activity.isAStorageRootFolder(firstPath.getParentPath()) && !firstPath.startsWith(activity.internalStoragePath)
        if (isRPlus() && isSDOrOtgRootFolder && !isExternalStorageManager()) {
            activity.toast(com.goodwy.commons.R.string.rename_in_sd_card_system_restriction, Toast.LENGTH_LONG)
            finishActMode()
            return
        }

        if (selectedKeys.size == 1) {
            RenameItemDialog(activity, firstPath) {
                ensureBackgroundThread {
                    activity.updateDBMediaPath(firstPath, it)

                    activity.runOnUiThread {
                        listener?.refreshItems()
                        finishActMode()
                    }
                }
            }
        } else {
            RenameDialog(activity, getSelectedPaths(), true) {
                listener?.refreshItems()
                finishActMode()
            }
        }
    }

    private fun editFile() {
        val path = getFirstSelectedItemPath() ?: return
        activity.openEditor(path)
    }

    private fun startCollage() {
        val selectedItems = getSelectedItems()
        val photoPaths = selectedItems.filterIsInstance<Medium>().filter { !it.isVideo() }.map { it.path }
        if (photoPaths.size >= 2) {
            finishActMode()
            Intent(activity, EditActivity::class.java).apply {
                putExtra(EditActivity.EXTRA_IS_COLLAGE, true)
                putStringArrayListExtra(EditActivity.EXTRA_COLLAGE_PATHS, ArrayList(photoPaths))
                activity.startActivity(this)
            }
        }
    }

    private fun openPath() {
        val path = getFirstSelectedItemPath() ?: return
        activity.openPath(path, true)
    }

    private fun setAs() {
        val path = getFirstSelectedItemPath() ?: return
        activity.setAs(path)
    }

    private fun resize() {
        val paths = getSelectedItems().filter { it.isImage() }.map { it.path }
        if (isOneItemSelected()) {
            val path = paths.first()
            activity.launchResizeImageDialog(path) {
                finishActMode()
                listener?.refreshItems()
            }
        } else {
            activity.launchResizeMultipleImagesDialog(paths) {
                finishActMode()
                listener?.refreshItems()
            }
        }
    }

    private fun canResize(selectedItems: ArrayList<Medium>): Boolean {
        val selectionContainsImages = selectedItems.any { it.isImage() }
        if (!selectionContainsImages) {
            return false
        }

        val parentPath = selectedItems.first { it.isImage() }.parentPath
        val isCommonParent = selectedItems.all { parentPath == it.parentPath }
        val isRestrictedDir = activity.isRestrictedWithSAFSdk30(parentPath)
        return isExternalStorageManager() || (isCommonParent && !isRestrictedDir)
    }

    private fun toggleFileVisibility(hide: Boolean) {
        ensureBackgroundThread {
            getSelectedItems().forEach {
                activity.toggleFileVisibility(it.path, hide)
            }
            activity.runOnUiThread {
                listener?.refreshItems()
                finishActMode()
            }
        }
    }

    private fun toggleFavorites(add: Boolean) {
        ensureBackgroundThread {
            val selectedItems = getSelectedItems()
            selectedItems.forEach { it.isFavorite = add }
            activity.updateFavorites(selectedItems.map { it.path }, add)
            activity.runOnUiThread {
                listener?.refreshItems()
                finishActMode()
            }
        }
    }

    private fun restoreFiles() {
        val paths = getSelectedPaths()
        if (paths.size > 1) {
            activity.showRestoreConfirmationDialog(paths.size) {
                doRestoreFiles(paths)
            }
        } else {
            doRestoreFiles(paths)
        }
    }

    private fun doRestoreFiles(paths: ArrayList<String>) {
        activity.restoreRecycleBinPaths(paths) {
            listener?.refreshItems()
            finishActMode()
        }
    }

    private fun shareMedia() {
        if (selectedKeys.size == 1 && selectedKeys.first() != -1) {
            activity.shareMediumPath(getSelectedItems().first().path)
        } else if (selectedKeys.size > 1) {
            activity.shareMediaPaths(getSelectedPaths())
        }
    }

    private fun handleRotate(paths: List<String>, degrees: Int) {
        var fileCnt = paths.size
        rotatedImagePaths.clear()
        activity.toast(com.goodwy.commons.R.string.saving)
        ensureBackgroundThread {
            paths.forEach {
                rotatedImagePaths.add(it)
                activity.saveRotatedImageToFile(it, it, degrees, true) {
                    fileCnt--
                    if (fileCnt == 0) {
                        activity.runOnUiThread {
                            listener?.refreshItems()
                            finishActMode()
                        }
                    }
                }
            }
        }
    }

    private fun rotateSelection(degrees: Int) {
        val paths = getSelectedPaths().filter { it.isImageFast() }

        if (paths.any { activity.needsStupidWritePermissions(it) }) {
            activity.handleSAFDialog(paths.first { activity.needsStupidWritePermissions(it) }) {
                if (it) {
                    handleRotate(paths, degrees)
                }
            }
        } else {
            handleRotate(paths, degrees)
        }
    }

    private fun moveFilesTo() {
        activity.handleDeletePasswordProtection {
            checkMediaManagementAndCopy(false)
        }
    }

    private fun checkMediaManagementAndCopy(isCopyOperation: Boolean) {
        activity.handleMediaManagementPrompt {
            copyMoveTo(isCopyOperation)
        }
    }

    private fun copyMoveTo(isCopyOperation: Boolean) {
        val paths = getSelectedPaths()

        val galleryRecycleBinPath = activity.galleryRecycleBinPath
        val fileDirItems = paths.asSequence().filter { isCopyOperation || !it.startsWith(galleryRecycleBinPath) }.map {
            FileDirItem(it, it.getFilenameFromPath())
        }.toMutableList() as ArrayList

        if (!isCopyOperation && paths.any { it.startsWith(galleryRecycleBinPath) }) {
            activity.toast(com.goodwy.commons.R.string.moving_recycle_bin_items_disabled, Toast.LENGTH_LONG)
        }

        if (fileDirItems.isEmpty()) {
            return
        }

        activity.tryCopyMoveFilesTo(fileDirItems, isCopyOperation) {
            val destinationPath = it
            config.tempFolderPath = ""
            activity.applicationContext.rescanFolderMedia(destinationPath)
            activity.applicationContext.rescanFolderMedia(fileDirItems.first().getParentPath())

            val newPaths = fileDirItems.map { "$destinationPath/${it.name}" }.toMutableList() as ArrayList<String>
            activity.rescanPaths(newPaths) {
                activity.fixDateTaken(newPaths, false)
            }

            if (!isCopyOperation) {
                listener?.refreshItems()
                activity.updateFavoritePaths(fileDirItems, destinationPath)
            }
        }
    }

    private fun createShortcut() {
        val manager = activity.getSystemService(ShortcutManager::class.java)
        if (manager.isRequestPinShortcutSupported) {
            val path = getSelectedPaths().first()
            val drawable = androidx.core.content.ContextCompat.getDrawable(activity, R.drawable.shortcut_image)!!.mutate()
            activity.getShortcutImage(path, drawable) {
                val intent = Intent(activity, ViewPagerActivity::class.java).apply {
                    putExtra(PATH, path)
                    putExtra(SHOW_ALL, config.showAll)
                    putExtra(SHOW_FAVORITES, path == FAVORITES)
                    putExtra(SHOW_RECYCLE_BIN, path == RECYCLE_BIN)
                    action = Intent.ACTION_VIEW
                    flags = flags or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }

                val shortcut = ShortcutInfo.Builder(activity, path)
                    .setShortLabel(path.getFilenameFromPath())
                    .setIcon(Icon.createWithBitmap(drawable.convertToBitmap()))
                    .setIntent(intent)
                    .build()

                manager.requestPinShortcut(shortcut, null)
            }
        }
    }

    private fun fixDateTaken() {
        ensureBackgroundThread {
            activity.fixDateTaken(getSelectedPaths(), true) {
                listener?.refreshItems()
                finishActMode()
            }
        }
    }

    private fun changeDateTime() {
        val selectedMedia = getSelectedItems()
        val firstMedium = selectedMedia.firstOrNull() ?: return
        val selectedPaths = getSelectedPaths()
        val initialLastModified = File(firstMedium.path).lastModified()
        val initialDateTaken = if (firstMedium.path.isImageFast()) {
            try {
                val exif = androidx.exifinterface.media.ExifInterface(firstMedium.path)
                val dateStr = exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME)
                if (dateStr != null) {
                    java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.ENGLISH).parse(dateStr)?.time ?: firstMedium.taken
                } else {
                    firstMedium.taken
                }
            } catch (_: Exception) {
                firstMedium.taken
            }
        } else {
            firstMedium.taken
        }

        com.goodwy.gallery.dialogs.ChangeDateTimeDialog(
            activity,
            initialDateTaken,
            initialLastModified
        ) { updateDateTaken, newDateTaken, updateLastModified, newLastModified ->
            activity.handleLockedFolderOpening(firstMedium.path) { success ->
                if (success) {
                    activity.updateDateTimeForPaths(
                        selectedPaths,
                        updateDateTaken,
                        newDateTaken,
                        updateLastModified,
                        newLastModified
                    ) {
                        for (medium in selectedMedia) {
                            if (updateDateTaken) medium.taken = newDateTaken
                            if (updateLastModified) medium.modified = newLastModified
                            Medium.markEdited(medium.path)
                        }
                        listener?.refreshItems()
                        finishActMode()
                    }
                }
            }
        }
    }

    private fun checkDeleteConfirmation() {
        activity.handleMediaManagementPrompt {
            if (config.isDeletePasswordProtectionOn) {
                activity.handleDeletePasswordProtection {
                    deleteFiles(config.tempSkipRecycleBin)
                }
            } else if (config.tempSkipDeleteConfirmation || config.skipDeleteConfirmation) {
                deleteFiles(config.tempSkipRecycleBin)
            } else {
                askConfirmDelete()
            }
        }
    }

    private fun askConfirmDelete() {
        val itemsCnt = selectedKeys.size
        val selectedMedia = getSelectedItems()
        val firstPath = selectedMedia.first().path
        val fileDirItem = selectedMedia.first().toFileDirItem()
        val size = fileDirItem.getProperSize(activity, countHidden = true).formatSize()
        val itemsAndSize = if (itemsCnt == 1) {
            fileDirItem.mediaStoreId = selectedMedia.first().mediaStoreId
            "\"${firstPath.getFilenameFromPath()}\" ($size)"
        } else {
            val fileDirItems = ArrayList<FileDirItem>(selectedMedia.size)
            selectedMedia.forEach { medium ->
                val curFileDirItem = medium.toFileDirItem()
                fileDirItems.add(curFileDirItem)
            }
            val fileSize = fileDirItems.sumByLong { it.getProperSize(activity, countHidden = true) }.formatSize()
            val deleteItemsString = resources.getQuantityString(com.goodwy.commons.R.plurals.delete_items, itemsCnt, itemsCnt)
            "$deleteItemsString ($fileSize)"
        }

        val isRecycleBin = firstPath.startsWith(activity.galleryRecycleBinPath)
        val baseString =
            if (config.useRecycleBin && !config.tempSkipRecycleBin && !isRecycleBin) com.goodwy.commons.R.string.move_to_recycle_bin_confirmation else com.goodwy.commons.R.string.deletion_confirmation
        val question = String.format(resources.getString(baseString), itemsAndSize)
        val showSkipRecycleBinOption = config.useRecycleBin && !isRecycleBin

        DeleteWithRememberDialog(activity, question, showSkipRecycleBinOption) { remember, skipRecycleBin ->
            config.tempSkipDeleteConfirmation = remember

            if (remember) {
                config.tempSkipRecycleBin = skipRecycleBin
            }

            deleteFiles(skipRecycleBin)
        }
    }

    private fun deleteFiles(skipRecycleBin: Boolean) {
        if (selectedKeys.isEmpty()) {
            return
        }

        val selectedItems = getSelectedItems()
        val selectedPaths = selectedItems.map { it.path } as ArrayList<String>
        val SAFPath = selectedPaths.firstOrNull { activity.needsStupidWritePermissions(it) } ?: getFirstSelectedItemPath() ?: return
        activity.handleSAFDialog(SAFPath) {
            if (!it) {
                return@handleSAFDialog
            }

            val sdk30SAFPath = selectedPaths.firstOrNull { activity.isAccessibleWithSAFSdk30(it) } ?: getFirstSelectedItemPath() ?: return@handleSAFDialog
            activity.checkManageMediaOrHandleSAFDialogSdk30(sdk30SAFPath) {
                if (!it) {
                    return@checkManageMediaOrHandleSAFDialogSdk30
                }

                val fileDirItems = ArrayList<FileDirItem>(selectedItems.size)
                val removePaths = HashSet<String>(selectedItems.size)
                selectedItems.forEach { medium ->
                    fileDirItems.add(medium.toFileDirItem())
                    removePaths.add(medium.path)
                }

                updateMediaJob?.cancel()
                clearPrefetchRequests()
                val (updatedMedia, removedPositions) = pruneDeletedMedia(media, removePaths)
                val changedSectionPositions = findChangedSectionPositions(media, removedPositions)
                media.clear()
                media.addAll(updatedMedia)
                rebuildPositionCaches()

                removeSelectedItems(removedPositions)
                notifyChangedSections(changedSectionPositions, removedPositions)
                listener?.updateMediaGridDecoration(media)
                currentMediaHash = media.hashCode()
                listener?.tryDeleteFiles(fileDirItems, skipRecycleBin)
            }
        }
    }

    companion object {
        fun pruneDeletedMedia(
            items: List<ThumbnailItem>,
            removePaths: Set<String>
        ): Pair<ArrayList<ThumbnailItem>, ArrayList<Int>> {
            val updated = ArrayList<ThumbnailItem>(items.size)
            val removedPositions = ArrayList<Int>(removePaths.size)
            var i = 0
            while (i < items.size) {
                val item = items[i]
                if (item is ThumbnailSection) {
                    val sectionIndex = i
                    val keptChildren = ArrayList<Medium>()
                    var j = i + 1
                    while (j < items.size && items[j] is Medium) {
                        val child = items[j] as Medium
                        if (child.path in removePaths) {
                            removedPositions.add(j)
                        } else {
                            keptChildren.add(child)
                        }
                        j++
                    }
                    if (keptChildren.isEmpty()) {
                        removedPositions.add(sectionIndex)
                    } else {
                        updated.add(ThumbnailSection(item.title, keptChildren.size))
                        updated.addAll(keptChildren)
                    }
                    i = j
                } else if (item is Medium) {
                    if (item.path in removePaths) {
                        removedPositions.add(i)
                    } else {
                        updated.add(item)
                    }
                    i++
                } else {
                    updated.add(item)
                    i++
                }
            }
            removedPositions.sortDescending()
            return Pair(updated, removedPositions)
        }
    }

    fun getSelectedItems() = selectedKeys.mapNotNull { getItemWithKey(it) } as ArrayList<Medium>

    fun getSelectedPaths() = getSelectedItems().map { it.path } as ArrayList<String>

    fun getSelectedPhotoPaths() = getSelectedItems().filter { !it.isVideo() }.map { it.path } as ArrayList<String>

    private fun getFirstSelectedItemPath() = getItemWithKey(selectedKeys.first())?.path

//    private fun getItemWithKey(key: Int): Medium? = media.firstOrNull { (it as? Medium)?.path?.hashCode() == key } as? Medium
    // Fix: at kotlin.collections.CollectionsKt___CollectionsKt.firstOrNull (CollectionsKt___Collections.kt:295)
    private fun getItemWithKey(key: Int): Medium? {
        val path = pathBySelectionKey[key] ?: return null
        return media.asSequence()
            .filterIsInstance<Medium>()
            .firstOrNull { it.path == path }
    }

    fun updateMedia(newMedia: ArrayList<ThumbnailItem>) {
        val thumbnailItems = newMedia.clone() as ArrayList<ThumbnailItem>
        clearPrefetchRequests()
        // hashCode() over the whole list and DiffUtil.calculateDiff() are both O(n)-or-worse
        // CPU work; for large libraries that's enough to drop frames if run inline on the main
        // thread, so compute them on a background dispatcher and only touch adapter state
        // (and dispatch RecyclerView updates) once back on the main thread. Cancel any
        // in-flight update first so a fast-changing folder never applies a diff computed
        // against an oldMedia snapshot that's already stale by the time it finishes.
        updateMediaJob?.cancel()
        updateMediaJob = adapterScope.launch {
            val newHash = withContext(Dispatchers.Default) { thumbnailItems.hashCode() }
            if (newHash != currentMediaHash || media.size != thumbnailItems.size) {
                val oldMedia = ArrayList(media)
                val diffResult = withContext(Dispatchers.Default) {
                    DiffUtil.calculateDiff(MediaDiffCallback(oldMedia, thumbnailItems))
                }
                currentMediaHash = newHash
                media = thumbnailItems
                diffResult.dispatchUpdatesTo(this@MediaAdapter)
            }
            rebuildPositionCaches()
            prefetchVisibleRangeThumbnails()
        }
    }

    private class MediaDiffCallback(
        private val oldList: List<ThumbnailItem>,
        private val newList: List<ThumbnailItem>
    ) : DiffUtil.Callback() {
        override fun getOldListSize() = oldList.size
        override fun getNewListSize() = newList.size

        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
            val old = oldList[oldItemPosition]
            val new = newList[newItemPosition]
            return when {
                old is Medium && new is Medium -> old.path == new.path
                old is ThumbnailSection && new is ThumbnailSection -> old.title == new.title
                else -> false
            }
        }

        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
            oldList[oldItemPosition] == newList[newItemPosition]
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateDisplayFilenames(displayFilenames: Boolean) {
        this.displayFilenames = displayFilenames
        notifyDataSetChanged()
    }

    fun updateAnimateGifs(animateGifs: Boolean) {
        this.animateGifs = animateGifs
        notifyDataSetChanged()
    }

    fun updateCropThumbnails(cropThumbnails: Boolean) {
        this.cropThumbnails = cropThumbnails
        notifyDataSetChanged()
    }

    fun updateShowFileTypes(showFileTypes: Boolean) {
        this.showFileTypes = showFileTypes
        notifyDataSetChanged()
    }

    private fun setupThumbnail(view: View, medium: Medium, adapterPosition: Int) {
        val selectionKey = getOrCreateSelectionKey(medium.path)
        val isSelected = selectedKeys.contains(selectionKey)
        bindItem(view, medium).apply {
            val padding = if (config.thumbnailSpacing <= 1) {
                config.thumbnailSpacing
            } else {
                0
            }

            if (!isListViewType) mediaItemHolder.setPadding(padding, padding, padding, padding)

            favorite.beVisibleIf(medium.isFavorite && config.markFavoriteItems)
            favorite.applyColorFilter(Color.WHITE)

            playPortraitOutline?.beVisibleIf(medium.isVideo() || medium.isPortrait())
            if (medium.isVideo()) {
                playPortraitOutline?.setImageResource(
                    if (isListViewType) {
                        R.drawable.ic_play_outline_vector
                    } else {
                        R.drawable.ic_play_vector
                    }
                )
                playPortraitOutline?.beVisible()
            } else if (medium.isPortrait()) {
                playPortraitOutline?.setImageResource(R.drawable.ic_portrait_photo_vector)
                playPortraitOutline?.beVisibleIf(showFileTypes)
            }

            if (showFileTypes && (medium.isGIF() || medium.isRaw() || medium.isSVG())) {
                fileType?.setText(
                    when (medium.type) {
                        TYPE_GIFS -> R.string.gif
                        TYPE_RAWS -> R.string.raw
                        else -> R.string.svg
                    }
                )
                fileType?.beVisible()
            } else {
                fileType?.beGone()
            }

            mediumName.beVisibleIf(displayFilenames || isListViewType)
            mediumName.text = medium.name
            mediumName.tag = medium.path

            val showVideoDuration = medium.isVideo() && config.showThumbnailVideoDuration
            if (showVideoDuration) {
                videoDuration?.text = medium.videoDuration.getFormattedDuration()
                if (isListViewType) videoDuration?.setTextColor(textColor)
            }
            videoDuration?.beVisibleIf(showVideoDuration)
            if (isListViewType) {
                videoDuration?.setTextColor(textColor)
            }

            mediumCheck.beVisibleIf(isSelected)
            if (isSelected) {
                mediumCheck.background?.applyColorFilter(properPrimaryColor)
                mediumCheck.applyColorFilter(contrastColor)
            }

            if (isListViewType) {
                mediaItemHolder.isSelected = isSelected
            }

            var path = medium.path
            if (hasOTGConnected && root.context.isPathOnOTG(path)) {
                path = path.getOTGPublicPath(root.context)
            }

            val roundedCorners = when {
                isListViewType -> ROUNDED_CORNERS_SMALL
                config.fileRoundedCorners -> ROUNDED_CORNERS_BIG
                else -> ROUNDED_CORNERS_NONE
            }

            mediumThumbnail.setBackgroundResource(
                when (roundedCorners) {
                    ROUNDED_CORNERS_SMALL -> R.drawable.placeholder_rounded_small
                    ROUNDED_CORNERS_BIG -> R.drawable.placeholder_rounded_big
                    else -> R.drawable.placeholder_square
                }
            )

            mediumThumbnail.scaleType = if (cropThumbnails) {
                ImageView.ScaleType.CENTER_CROP
            } else {
                ImageView.ScaleType.FIT_CENTER
            }

            mediumThumbnail.tag = path
            activity.loadImage(
                type = medium.type,
                path = path,
                target = mediumThumbnail,
                horizontalScroll = scrollHorizontally,
                animateGifs = animateGifs,
                cropThumbnails = cropThumbnails,
                roundCorners = roundedCorners,
                signature = medium.getKey(),
                highPriority = isHighPriorityPosition(adapterPosition),
                skipMemoryCacheAtPaths = rotatedImagePaths,
                thumbnailSize = cachedThumbnailSize,
                onError = {
                    if (mediumThumbnail.tag != path) return@loadImage
                    val rawPath = medium.path
                    if (!rawPath.startsWith("content://") && !activity.isPathOnOTG(rawPath)) {
                        ensureBackgroundThread {
                            val exists = try {
                                File(rawPath).exists()
                            } catch (_: Exception) {
                                true
                            }
                            activity.runOnUiThread {
                                if (activity.isDestroyed || activity.isFinishing || mediumThumbnail.tag != path) {
                                    return@runOnUiThread
                                }
                                if (!exists) {
                                    mediumThumbnail.setImageDrawable(null)
                                    removeMissingPath(rawPath)
                                } else {
                                    mediumThumbnail.scaleType = ImageView.ScaleType.CENTER
                                    mediumThumbnail.setImageDrawable(AppCompatResources.getDrawable(activity, R.drawable.ic_vector_warning_colored))
                                }
                            }
                        }
                    } else {
                        mediumThumbnail.scaleType = ImageView.ScaleType.CENTER
                        mediumThumbnail.setImageDrawable(AppCompatResources.getDrawable(activity, R.drawable.ic_vector_warning_colored))
                    }
                }
            )

            if (isListViewType) {
                mediumName.setTextColor(textColor)
                playPortraitOutline?.applyColorFilter(textColor)
            }
        }
    }

    private fun isHighPriorityPosition(position: Int): Boolean {
        val layoutManager = mediaRecyclerView.layoutManager as? LinearLayoutManager
        val firstVisible = layoutManager?.findFirstVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION } ?: 0
        return position in firstVisible..(firstVisible + highPriorityLookAheadItems)
    }

    private fun prefetchVisibleRangeThumbnails() {
        if (activity.isDestroyed || media.isEmpty()) {
            return
        }

        clearPrefetchRequests()

        val roundedCorners = when {
            isListViewType -> ROUNDED_CORNERS_SMALL
            config.fileRoundedCorners -> ROUNDED_CORNERS_BIG
            else -> ROUNDED_CORNERS_NONE
        }

        var prefetchedItems = 0
        var prefetchedSizeBytes = 0L

        val sampleChild = mediaRecyclerView.getChildAt(0)
        val thumbnailWidth = sampleChild?.width?.takeIf { it > 0 } ?: 300
        val thumbnailHeight = sampleChild?.height?.takeIf { it > 0 } ?: 300
        cachedThumbnailSize = maxOf(thumbnailWidth, thumbnailHeight)
        val estimatedBitmapBytesPerItem = thumbnailWidth.toLong() * thumbnailHeight.toLong() * 4L

        val layoutManager = mediaRecyclerView.layoutManager as? LinearLayoutManager
        val firstVisible = layoutManager?.findFirstVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION } ?: 0
        val startIndex = maxOf(0, firstVisible - prefetchItemBudget / 4)
        val endIndex = minOf(media.lastIndex, firstVisible + prefetchItemBudget)

        for (index in startIndex..endIndex) {
            if (prefetchedItems >= prefetchItemBudget || prefetchedSizeBytes >= prefetchSizeBudgetBytes) {
                break
            }

            val medium = media[index] as? Medium ?: continue

            if (prefetchedItems > 0 && prefetchedSizeBytes + estimatedBitmapBytesPerItem > prefetchSizeBudgetBytes) {
                break
            }

            var pathToLoad = medium.path
            if (hasOTGConnected && activity.isPathOnOTG(pathToLoad)) {
                pathToLoad = pathToLoad.getOTGPublicPath(activity)
            }

            val requestTarget = activity.preloadImageBase(
                path = pathToLoad,
                cropThumbnails = cropThumbnails,
                roundCorners = roundedCorners,
                signature = medium.getKey(),
                skipMemoryCache = rotatedImagePaths.contains(medium.path),
                thumbnailSize = thumbnailWidth
            )

            preloadTargets.add(requestTarget)
            prefetchedItems++
            prefetchedSizeBytes += estimatedBitmapBytesPerItem
        }
    }

    private fun clearPrefetchRequests() {
        if (preloadTargets.isEmpty() || activity.isDestroyed) {
            preloadTargets.clear()
            return
        }

        preloadTargets.forEach { Glide.with(activity).clear(it) }
        preloadTargets.clear()
    }

    private fun getOrCreateSelectionKey(path: String): Int {
        selectionKeyByPath[path]?.let { return it }

        while (nextSelectionKey == -1 || pathBySelectionKey.containsKey(nextSelectionKey)) {
            nextSelectionKey++
        }

        val selectionKey = nextSelectionKey++
        selectionKeyByPath[path] = selectionKey
        pathBySelectionKey[selectionKey] = path
        return selectionKey
    }

    private fun rebuildSelectionKeyCache() {
        val currentPaths = media.filterIsInstance<Medium>().mapTo(HashSet()) { it.path }
        val selectedPaths = selectedKeys.mapNotNull { pathBySelectionKey[it] }.toHashSet()
        val pathsToKeep = currentPaths + selectedPaths

        val iterator = selectionKeyByPath.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in pathsToKeep) {
                pathBySelectionKey.remove(entry.value)
                iterator.remove()
            }
        }

        currentPaths.forEach(::getOrCreateSelectionKey)
    }

    private fun rebuildPositionCaches() {
        rebuildSelectionKeyCache()
        keyToPositionCache.clear()
        media.forEachIndexed { index, item ->
            if (item is Medium) {
                keyToPositionCache[getOrCreateSelectionKey(item.path)] = index
            }
        }
    }

    private fun setupSection(view: View, section: ThumbnailSection) {
        ThumbnailSectionBinding.bind(view).apply {
            thumbnailSection.text = section.title
            thumbnailSection.setTextColor(textColor)

            thumbnailSection.setOnClickListener {
                val holderPos = (view.tag as? ViewHolder)?.adapterPosition
                val atHolder = if (holderPos != null && holderPos != RecyclerView.NO_POSITION) {
                    media.getOrNull(holderPos) as? ThumbnailSection
                } else {
                    null
                }
                val sectionIndex = if (atHolder != null && (atHolder === section || atHolder.title == section.title)) {
                    holderPos!!
                } else {
                    media.indexOfFirst { it === section }.takeIf { it != -1 }
                        ?: media.indexOfFirst { it is ThumbnailSection && it.title == section.title }
                }
                if (sectionIndex == -1) {
                    return@setOnClickListener
                }

                val sectionPositions = ArrayList<Int>()
                var idx = sectionIndex + 1
                while (idx < media.size && media[idx] is Medium) {
                    sectionPositions.add(idx)
                    idx++
                }
                if (sectionPositions.isEmpty()) {
                    return@setOnClickListener
                }

                val allSelected = sectionPositions.all { pos ->
                    val key = getItemSelectionKey(pos)
                    key != null && selectedKeys.contains(key)
                }
                val shouldSelect = !allSelected

                if (shouldSelect && selectedKeys.isEmpty()) {
                    activity.startActionMode(actModeCallback)
                }

                sectionPositions.forEach { pos ->
                    toggleItemSelection(shouldSelect, pos, false)
                }

                if (selectedKeys.isEmpty()) {
                    finishActMode()
                } else {
                    updateTitle()
                }
            }
        }
    }

    override fun onRowMoved(fromPosition: Int, toPosition: Int) {}

    override fun onRowSelected(myViewHolder: ViewHolder?) {
        swipeRefreshLayout?.isEnabled = false
    }

    override fun onRowClear(myViewHolder: ViewHolder?) {
        swipeRefreshLayout?.isEnabled = activity.config.enablePullToRefresh
    }

    override fun onChange(position: Int): String {
        var realIndex = position
        if (isASectionTitle(position)) {
            realIndex++
        }

        return if (realIndex >= 0 && realIndex < media.size) (media[realIndex] as? Medium)?.getBubbleText(sorting, activity, dateFormat, timeFormat) ?: ""
        else ""
    }

    private fun bindItem(view: View, medium: Medium): MediaItemBinding {
        return if (isListViewType) {
            if (!medium.isVideo() && !medium.isPortrait()) {
                PhotoItemListBinding.bind(view).toMediaItemBinding()
            } else {
                VideoItemListBinding.bind(view).toMediaItemBinding()
            }
        } else {
            if (!medium.isVideo() && !medium.isPortrait()) {
                PhotoItemGridBinding.bind(view).toMediaItemBinding()
            } else {
                VideoItemGridBinding.bind(view).toMediaItemBinding()
            }
        }
    }

    fun finishActionMode() {
        finishActMode()
    }

    private fun findChangedSectionPositions(
        items: List<ThumbnailItem>,
        removedPositions: List<Int>
    ): ArrayList<Int> {
        val removedSet = removedPositions.toHashSet()
        val changedSectionPositions = ArrayList<Int>()
        var idx = 0
        while (idx < items.size) {
            val item = items[idx]
            if (item is ThumbnailSection && idx !in removedSet) {
                var j = idx + 1
                var lostChild = false
                while (j < items.size && items[j] is Medium) {
                    if (j in removedSet) lostChild = true
                    j++
                }
                if (lostChild) changedSectionPositions.add(idx)
                idx = j
            } else {
                idx++
            }
        }
        return changedSectionPositions
    }

    private fun notifyChangedSections(
        changedSectionPositions: List<Int>,
        removedPositions: List<Int>
    ) {
        changedSectionPositions.forEach { oldSectionPos ->
            val removedBefore = removedPositions.count { it < oldSectionPos }
            val newPos = oldSectionPos - removedBefore
            if (newPos in media.indices) {
                notifyItemChanged(newPos)
            }
        }
    }

    private fun removeMissingPath(missingPath: String) {
        if (media.none { (it as? Medium)?.path == missingPath }) return
        updateMediaJob?.cancel()
        val (updatedMedia, removedPositions) = pruneDeletedMedia(media, hashSetOf(missingPath))
        if (removedPositions.isEmpty()) return
        val changedSectionPositions = findChangedSectionPositions(media, removedPositions)
        selectionKeyByPath[missingPath]?.let { selectedKeys.remove(it) }
        media.clear()
        media.addAll(updatedMedia)
        rebuildPositionCaches()
        removedPositions.sortedDescending().forEach { notifyItemRemoved(it) }
        notifyChangedSections(changedSectionPositions, removedPositions)
        listener?.updateMediaGridDecoration(media)
        currentMediaHash = media.hashCode()
        if (actMode != null) {
            if (selectedKeys.isEmpty()) {
                finishActMode()
            } else {
                updateTitle()
            }
        }
    }
}
