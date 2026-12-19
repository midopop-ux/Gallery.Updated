package com.goodwy.gallery.dialogs

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.SubMenu
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.appcompat.widget.ActionMenuView
import androidx.core.view.MenuItemCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.goodwy.commons.extensions.adjustAlpha
import com.goodwy.commons.extensions.applyColorFilter
import com.goodwy.commons.extensions.getAlertDialogBuilder
import com.goodwy.commons.extensions.getProperBackgroundColor
import com.goodwy.commons.extensions.getProperPrimaryColor
import com.goodwy.commons.extensions.getProperTextColor
import com.goodwy.commons.extensions.getSharedPrefs
import com.goodwy.commons.extensions.setupDialogStuff
import com.goodwy.commons.extensions.toast
import com.goodwy.gallery.R
import com.goodwy.gallery.extensions.config
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

data class CustomMenuItem(
    val id: Int,
    val title: String,
    val icon: Drawable? = null
)

object MenuCustomizer {

    const val PREF_ORDER_PREFIX = "menu_customizer_order_"
    const val PREF_HIDDEN_PREFIX = "menu_customizer_hidden_"

    private val defaultOrderByTag = HashMap<String, List<String>>()
    private val xmlShowAsActionCache = HashMap<String, Map<String, Int>>()
    private val hookedActionMenuViews = WeakHashMap<ViewGroup, Boolean>()
    private var activePopupRef: WeakReference<PopupWindow>? = null

    private fun getMenuResId(menuTag: String): Int? = when (menuTag) {
        "main" -> R.menu.menu_main
        "media" -> R.menu.menu_media
        "viewpager" -> R.menu.menu_viewpager
        "video_player" -> R.menu.menu_video_player
        "photo_video" -> R.menu.photo_video_menu
        "cab_media" -> R.menu.cab_media
        "cab_directories" -> R.menu.cab_directories
        else -> null
    }

    private fun getXmlShowAsActionMap(activity: Activity, menuTag: String): Map<String, Int> {
        xmlShowAsActionCache[menuTag]?.let { return it }
        val resId = getMenuResId(menuTag) ?: return emptyMap()
        val map = HashMap<String, Int>()
        val parser = try {
            activity.resources.getXml(resId)
        } catch (_: Exception) {
            null
        } ?: return emptyMap()

        try {
            var event = parser.eventType
            while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "item") {
                    var idRes = 0
                    var appFlags: Int? = null
                    var androidFlags: Int? = null
                    for (i in 0 until parser.attributeCount) {
                        when (parser.getAttributeName(i)) {
                            "id" -> idRes = parser.getAttributeResourceValue(i, 0)
                            "showAsAction" -> {
                                val rawVal = parser.getAttributeIntValue(i, -1)
                                val parsed = if (rawVal >= 0) {
                                    rawVal
                                } else {
                                    parseShowAsActionText(parser.getAttributeValue(i))
                                }
                                val ns = parser.getAttributeNamespace(i) ?: ""
                                if (ns.contains("res-auto")) {
                                    appFlags = parsed
                                } else {
                                    androidFlags = parsed
                                }
                            }
                        }
                    }
                    if (idRes != 0) {
                        val key = getItemKey(activity, idRes)
                        val flags = appFlags ?: androidFlags ?: MenuItem.SHOW_AS_ACTION_NEVER
                        map[key] = flags
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
        } finally {
            parser.close()
        }
        if (map.isNotEmpty()) {
            xmlShowAsActionCache[menuTag] = map
        }
        return map
    }

    private fun parseShowAsActionText(raw: String?): Int {
        if (raw.isNullOrBlank()) return MenuItem.SHOW_AS_ACTION_NEVER
        var flags = 0
        raw.split('|').forEach { token ->
            when (token.trim()) {
                "always" -> flags = flags or MenuItem.SHOW_AS_ACTION_ALWAYS
                "ifRoom" -> flags = flags or MenuItem.SHOW_AS_ACTION_IF_ROOM
                "withText" -> flags = flags or MenuItem.SHOW_AS_ACTION_WITH_TEXT
                "collapseActionView" -> flags = flags or MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW
            }
        }
        return flags
    }

    private fun isAlwaysActionBarItem(activity: Activity, menuTag: String, itemId: Int): Boolean {
        val flags = getXmlShowAsActionMap(activity, menuTag)[getItemKey(activity, itemId)] ?: return false
        return (flags and MenuItem.SHOW_AS_ACTION_ALWAYS) != 0
    }

    private fun getPrefKey(menuTag: String) = "$PREF_ORDER_PREFIX$menuTag"
    private fun getHiddenKey(menuTag: String) = "$PREF_HIDDEN_PREFIX$menuTag"

    private fun getItemKey(activity: Activity, itemId: Int): String {
        return try {
            activity.resources.getResourceEntryName(itemId)
        } catch (_: Exception) {
            itemId.toString()
        }
    }

    fun isItemHidden(activity: Activity, menuTag: String, itemId: Int): Boolean {
        val prefs: SharedPreferences = activity.getSharedPrefs()
        val hiddenSet: Set<String> = prefs.getStringSet(getHiddenKey(menuTag), emptySet()) ?: emptySet()
        val entryName = getItemKey(activity, itemId)
        return hiddenSet.contains(entryName) || hiddenSet.contains(itemId.toString())
    }

    private data class SavedSubItem(
        val groupId: Int,
        val itemId: Int,
        val title: CharSequence?,
        val icon: Drawable?,
        val iconTintList: ColorStateList?,
        val iconTintMode: PorterDuff.Mode?,
        val contentDescription: CharSequence?,
        val isVisible: Boolean,
        val isEnabled: Boolean,
        val isCheckable: Boolean,
        val isChecked: Boolean,
        val intent: Intent?
    )

    private data class SavedMenuItem(
        val groupId: Int,
        val itemId: Int,
        val title: CharSequence?,
        val titleCondensed: CharSequence?,
        val icon: Drawable?,
        val iconTintList: ColorStateList?,
        val iconTintMode: PorterDuff.Mode?,
        val contentDescription: CharSequence?,
        val isVisible: Boolean,
        val isEnabled: Boolean,
        val isCheckable: Boolean,
        val isChecked: Boolean,
        val intent: Intent?,
        val actionView: View?,
        val showAsActionFlags: Int,
        val subItems: List<SavedSubItem>
    )

    @SuppressLint("RestrictedApi")
    private fun getShowAsActionFlags(activity: Activity, menuTag: String, item: MenuItem): Int {
        // Prefer compiled XML flags so framework ActionMode menus never lose SHOW_AS_ACTION_ALWAYS
        getXmlShowAsActionMap(activity, menuTag)[getItemKey(activity, item.itemId)]?.let { return it }

        if (item is MenuItemImpl) {
            var flags = when {
                item.requiresActionButton() -> MenuItem.SHOW_AS_ACTION_ALWAYS
                item.requestsActionButton() -> MenuItem.SHOW_AS_ACTION_IF_ROOM
                else -> MenuItem.SHOW_AS_ACTION_NEVER
            }
            if (item.showsTextAsAction()) {
                flags = flags or MenuItem.SHOW_AS_ACTION_WITH_TEXT
            }
            return flags
        }
        return try {
            val cls = item.javaClass
            val requires = cls.getMethod("requiresActionButton").invoke(item) as? Boolean ?: false
            val requests = cls.getMethod("requestsActionButton").invoke(item) as? Boolean ?: false
            val showsText = cls.getMethod("showsTextAsAction").invoke(item) as? Boolean ?: false
            var flags = when {
                requires -> MenuItem.SHOW_AS_ACTION_ALWAYS
                requests -> MenuItem.SHOW_AS_ACTION_IF_ROOM
                else -> MenuItem.SHOW_AS_ACTION_NEVER
            }
            if (showsText) {
                flags = flags or MenuItem.SHOW_AS_ACTION_WITH_TEXT
            }
            flags
        } catch (_: Exception) {
            MenuItem.SHOW_AS_ACTION_NEVER
        }
    }

    @SuppressLint("RestrictedApi")
    fun applyMenuCustomization(activity: Activity, menuTag: String, menu: Menu) {
        if (!defaultOrderByTag.containsKey(menuTag) && menu.size() > 0) {
            val initialKeys = (0 until menu.size()).mapNotNull { idx ->
                getItemKey(activity, menu.getItem(idx).itemId)
            }
            if (initialKeys.isNotEmpty()) {
                defaultOrderByTag[menuTag] = initialKeys
            }
        }

        val prefs: SharedPreferences = activity.getSharedPrefs()
        val orderStr: String = prefs.getString(getPrefKey(menuTag), "") ?: ""
        val targetKeys: List<String> = if (orderStr.isNotEmpty()) {
            orderStr.split(",").filter { it.isNotEmpty() }
        } else {
            defaultOrderByTag[menuTag].orEmpty()
        }

        if (targetKeys.isNotEmpty()) {
            val currentKeys = (0 until menu.size()).map { idx ->
                getItemKey(activity, menu.getItem(idx).itemId)
            }

            // Compute desired key sequence matching currently inflated menu items
            val keyIndexMap = targetKeys.withIndex().associate { it.value to it.index }

            fun resolveRank(itemId: Int, origPos: Int): Int {
                val key = getItemKey(activity, itemId)
                return keyIndexMap[key] ?: keyIndexMap[itemId.toString()] ?: (10000 + origPos)
            }

            val snapshot = ArrayList<SavedMenuItem>(menu.size())
            var needsRebuild = false
            var lastRank = -1

            for (i in 0 until menu.size()) {
                val item = menu.getItem(i)
                val rank = resolveRank(item.itemId, i)
                if (rank < lastRank) {
                    needsRebuild = true
                }
                lastRank = rank

                val subList = ArrayList<SavedSubItem>()
                if (item.hasSubMenu()) {
                    val sub = item.subMenu
                    if (sub != null) {
                        for (j in 0 until sub.size()) {
                            val s = sub.getItem(j)
                            subList.add(
                                SavedSubItem(
                                    groupId = s.groupId,
                                    itemId = s.itemId,
                                    title = s.title,
                                    icon = s.icon,
                                    iconTintList = MenuItemCompat.getIconTintList(s),
                                    iconTintMode = MenuItemCompat.getIconTintMode(s),
                                    contentDescription = MenuItemCompat.getContentDescription(s),
                                    isVisible = s.isVisible,
                                    isEnabled = s.isEnabled,
                                    isCheckable = s.isCheckable,
                                    isChecked = s.isChecked,
                                    intent = s.intent
                                )
                            )
                        }
                    }
                }

                snapshot.add(
                    SavedMenuItem(
                        groupId = item.groupId,
                        itemId = item.itemId,
                        title = item.title,
                        titleCondensed = item.titleCondensed,
                        icon = item.icon,
                        iconTintList = MenuItemCompat.getIconTintList(item),
                        iconTintMode = MenuItemCompat.getIconTintMode(item),
                        contentDescription = MenuItemCompat.getContentDescription(item),
                        isVisible = item.isVisible,
                        isEnabled = item.isEnabled,
                        isCheckable = item.isCheckable,
                        isChecked = item.isChecked,
                        intent = item.intent,
                        actionView = item.actionView,
                        showAsActionFlags = getShowAsActionFlags(activity, menuTag, item),
                        subItems = subList
                    )
                )
            }

            if (needsRebuild && currentKeys.isNotEmpty()) {
                val sorted = snapshot.withIndex().sortedBy { resolveRank(it.value.itemId, it.index) }
                menu.clear()
                for ((newOrder, entry) in sorted.withIndex()) {
                    val item = entry.value
                    val added: MenuItem = if (item.subItems.isNotEmpty()) {
                        val sub = menu.addSubMenu(item.groupId, item.itemId, newOrder, item.title)
                        for ((subOrder, s) in item.subItems.withIndex()) {
                            val addedSub = sub.add(s.groupId, s.itemId, subOrder, s.title)
                            addedSub.icon = s.icon
                            MenuItemCompat.setIconTintList(addedSub, s.iconTintList)
                            MenuItemCompat.setIconTintMode(addedSub, s.iconTintMode)
                            MenuItemCompat.setContentDescription(addedSub, s.contentDescription)
                            addedSub.isVisible = s.isVisible
                            addedSub.isEnabled = s.isEnabled
                            addedSub.isCheckable = s.isCheckable
                            addedSub.isChecked = s.isChecked
                            if (s.intent != null) addedSub.intent = s.intent
                        }
                        sub.item
                    } else {
                        menu.add(item.groupId, item.itemId, newOrder, item.title)
                    }
                    added.titleCondensed = item.titleCondensed
                    added.icon = item.icon
                    MenuItemCompat.setIconTintList(added, item.iconTintList)
                    MenuItemCompat.setIconTintMode(added, item.iconTintMode)
                    MenuItemCompat.setContentDescription(added, item.contentDescription)
                    added.isEnabled = item.isEnabled
                    added.isCheckable = item.isCheckable
                    added.isChecked = item.isChecked
                    if (item.intent != null) added.intent = item.intent
                    if (item.actionView != null) added.setActionView(item.actionView)
                    added.setShowAsAction(item.showAsActionFlags)
                    added.isVisible = item.isVisible
                }
            }
        }

        for (i in 0 until menu.size()) {
            val item = menu.getItem(i)
            if (!isAlwaysActionBarItem(activity, menuTag, item.itemId) && isItemHidden(activity, menuTag, item.itemId)) {
                item.isVisible = false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showDialog(
        activity: Activity,
        menuTag: String,
        originalItems: List<CustomMenuItem>,
        onDismiss: () -> Unit
    ) {
        val prefs: SharedPreferences = activity.getSharedPrefs()
        val orderStr: String = prefs.getString(getPrefKey(menuTag), "") ?: ""
        val rawHiddenSet: Set<String> = prefs.getStringSet(getHiddenKey(menuTag), emptySet()) ?: emptySet()

        // Normalize hidden set to stable resource entry keys
        val hiddenSet: MutableSet<String> = HashSet()
        for (item in originalItems) {
            val key = getItemKey(activity, item.id)
            if (rawHiddenSet.contains(key) || rawHiddenSet.contains(item.id.toString())) {
                hiddenSet.add(key)
            }
        }

        val byKey = originalItems.associateBy { getItemKey(activity, it.id) }
        val byNumericId = originalItems.associateBy { it.id.toString() }
        val currentItems: MutableList<CustomMenuItem> = mutableListOf()
        val addedKeys = HashSet<String>()

        if (orderStr.isNotEmpty()) {
            val savedTokens = orderStr.split(",").filter { it.isNotEmpty() }
            for (token in savedTokens) {
                val resolved = byKey[token] ?: byNumericId[token]
                if (resolved != null) {
                    val resolvedKey = getItemKey(activity, resolved.id)
                    if (addedKeys.add(resolvedKey)) {
                        currentItems.add(resolved)
                    }
                }
            }
            for (item in originalItems) {
                val key = getItemKey(activity, item.id)
                if (addedKeys.add(key)) {
                    currentItems.add(item)
                }
            }
        } else {
            currentItems.addAll(originalItems)
        }

        val textColor = activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()
        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_customize_menu, null)
        dialogView.findViewById<TextView>(R.id.dialogMenuSubtitle).setTextColor(textColor.adjustAlpha(0.75f))
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.dialogMenuList)

        recyclerView.layoutManager = LinearLayoutManager(activity)
        val adapter = MenuCustomizerAdapter(activity, currentItems, hiddenSet, textColor, primaryColor)
        recyclerView.adapter = adapter

        val itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val fromPos = viewHolder.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                if (fromPos != RecyclerView.NO_POSITION && toPos != RecyclerView.NO_POSITION) {
                    Collections.swap(currentItems, fromPos, toPos)
                    adapter.notifyItemMoved(fromPos, toPos)
                    return true
                }
                return false
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun isLongPressDragEnabled() = true
        })

        itemTouchHelper.attachToRecyclerView(recyclerView)
        adapter.touchHelper = itemTouchHelper

        val builder = activity.getAlertDialogBuilder()
            .setPositiveButton(com.goodwy.commons.R.string.ok) { _, _ ->
                val orderToSave = currentItems.joinToString(",") { getItemKey(activity, it.id) }
                prefs.edit()
                    .putString(getPrefKey(menuTag), orderToSave)
                    .putStringSet(getHiddenKey(menuTag), hiddenSet)
                    .apply()
                onDismiss()
            }
            .setNeutralButton(R.string.reset) { _, _ ->
                prefs.edit()
                    .remove(getPrefKey(menuTag))
                    .remove(getHiddenKey(menuTag))
                    .apply()
                activity.toast(R.string.menu_order_reset)
                onDismiss()
            }
            .setNegativeButton(com.goodwy.commons.R.string.cancel, null)

        activity.setupDialogStuff(dialogView, builder, R.string.customize_options_menu)
    }

    private class MenuCustomizerAdapter(
        private val activity: Activity,
        private val items: List<CustomMenuItem>,
        private val hiddenSet: MutableSet<String>,
        private val textColor: Int,
        private val primaryColor: Int
    ) : RecyclerView.Adapter<MenuCustomizerAdapter.ViewHolder>() {

        var touchHelper: ItemTouchHelper? = null

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.optionIcon)
            val text: TextView = view.findViewById(R.id.optionText)
            val hideButton: ImageButton = view.findViewById(R.id.optionHideButton)
            val dragHandle: ImageView = view.findViewById(R.id.optionDragHandle)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_customize_menu_option, parent, false)
            return ViewHolder(view)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.text.text = item.title
            holder.text.setTextColor(textColor)

            val drawableCopy = item.icon?.constantState?.newDrawable()?.mutate() ?: item.icon
            if (drawableCopy != null) {
                holder.icon.visibility = View.VISIBLE
                holder.icon.setImageDrawable(drawableCopy)
                holder.icon.applyColorFilter(primaryColor)
            } else {
                holder.icon.visibility = View.INVISIBLE
                holder.icon.setImageDrawable(null)
            }

            holder.hideButton.applyColorFilter(textColor)
            holder.dragHandle.applyColorFilter(textColor.adjustAlpha(0.6f))

            val itemKey = getItemKey(activity, item.id)
            val isHidden = hiddenSet.contains(itemKey)
            updateVisibilityState(holder, isHidden)

            holder.hideButton.setOnClickListener {
                val currentPos = holder.bindingAdapterPosition
                if (currentPos != RecyclerView.NO_POSITION) {
                    val currentItem = items[currentPos]
                    val key = getItemKey(activity, currentItem.id)
                    val nowHidden = if (hiddenSet.contains(key)) {
                        hiddenSet.remove(key)
                        false
                    } else {
                        hiddenSet.add(key)
                        true
                    }
                    updateVisibilityState(holder, nowHidden)
                }
            }

            holder.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    touchHelper?.startDrag(holder)
                }
                false
            }
        }

        private fun updateVisibilityState(holder: ViewHolder, isHidden: Boolean) {
            val alpha = if (isHidden) 0.4f else 1.0f
            holder.text.alpha = alpha
            holder.icon.alpha = alpha
            holder.hideButton.setImageResource(if (isHidden) R.drawable.ic_eye_off else R.drawable.ic_eye_on)
        }

        override fun getItemCount() = items.size
    }

    @SuppressLint("RestrictedApi")
    private fun isCurrentlyActionButton(item: MenuItem): Boolean {
        if (item is MenuItemImpl) {
            return item.isActionButton
        }
        return try {
            item.javaClass.getMethod("isActionButton").invoke(item) as? Boolean ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun findActionMenuView(root: View?): ActionMenuView? {
        if (root == null) return null
        if (root is ActionMenuView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findActionMenuView(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun findOverflowButton(root: View?): View? {
        if (root == null) return null
        val overflowDesc = try {
            root.context.getString(androidx.appcompat.R.string.abc_action_menu_overflow_description)
        } catch (_: Exception) {
            ""
        }
        if (root.javaClass.simpleName.contains("OverflowMenuButton", ignoreCase = true)) {
            return root
        }
        if (overflowDesc.isNotEmpty() && root.contentDescription?.toString() == overflowDesc) {
            return root
        }
        if (root is ViewGroup) {
            for (i in root.childCount - 1 downTo 0) {
                val found = findOverflowButton(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun findActionBarContextView(root: View?): ViewGroup? {
        if (root == null) return null
        if (root is ViewGroup && root.javaClass.simpleName.contains("ActionBarContextView", ignoreCase = true)) {
            return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findActionBarContextView(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    fun attachCabOverflowPopup(
        activity: Activity,
        menuTag: String,
        getMenu: () -> Menu?,
        onItemClick: (MenuItem) -> Boolean,
        onChanged: () -> Unit
    ) {
        val decor = activity.window?.decorView ?: return
        decor.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            val cabView = findActionBarContextView(decor) ?: return@post
            attachOverflowPopup(activity, cabView, menuTag, getMenu, onItemClick, onChanged)
        }
    }

    fun attachOverflowPopup(
        activity: Activity,
        toolbar: ViewGroup?,
        menuTag: String,
        getMenu: () -> Menu?,
        onItemClick: (MenuItem) -> Boolean,
        onChanged: () -> Unit
    ) {
        if (toolbar == null) return
        val bindOverflowClick = {
            if (!activity.isFinishing && !activity.isDestroyed) {
                findOverflowButton(toolbar)?.setOnClickListener { anchor ->
                    val menu = getMenu() ?: return@setOnClickListener
                    showOverflowPopup(activity, anchor, menuTag, menu, onItemClick, onChanged)
                }
            }
        }

        toolbar.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            bindOverflowClick()
            val actionMenuView = findActionMenuView(toolbar)
            if (actionMenuView != null && !hookedActionMenuViews.containsKey(actionMenuView)) {
                hookedActionMenuViews[actionMenuView] = true
                actionMenuView.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                    override fun onChildViewAdded(parent: View?, child: View?) {
                        actionMenuView.post { bindOverflowClick() }
                    }

                    override fun onChildViewRemoved(parent: View?, child: View?) {}
                })
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility", "NotifyDataSetChanged")
    fun showOverflowPopup(
        activity: Activity,
        anchorView: View,
        menuTag: String,
        menu: Menu,
        onItemClick: (MenuItem) -> Boolean,
        onChanged: () -> Unit
    ) {
        activePopupRef?.get()?.dismiss()
        if (activity.isFinishing || activity.isDestroyed) return

        val prefs: SharedPreferences = activity.getSharedPrefs()
        val density = activity.resources.displayMetrics.density
        val screenW = activity.resources.displayMetrics.widthPixels
        val screenH = activity.resources.displayMetrics.heightPixels

        val isVideoPlayer = menuTag == "video_player"
        val bgColor = if (isVideoPlayer) {
            Color.parseColor("#1E1E1E")
        } else {
            activity.getProperBackgroundColor().let { bg ->
                if (bg == Color.BLACK) Color.parseColor("#1E1E1E") else bg
            }
        }
        val textColor = if (isVideoPlayer) Color.WHITE else activity.getProperTextColor()
        val primaryColor = activity.getProperPrimaryColor()
        val showIcons = !activity.config.hideIconsInMenu

        val rootView = LayoutInflater.from(activity).inflate(R.layout.popup_overflow_menu, null)
        rootView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f * density
            setColor(bgColor)
            setStroke((1f * density).toInt().coerceAtLeast(1), textColor.adjustAlpha(0.14f))
        }

        val recyclerView = rootView.findViewById<RecyclerView>(R.id.overflowMenuList)
        val btnReset = rootView.findViewById<ImageButton>(R.id.btnOverflowReset)
        val btnEditToggle = rootView.findViewById<ImageButton>(R.id.btnOverflowEditToggle)
        val headerActions = rootView.findViewById<LinearLayout>(R.id.overflowHeaderActions)

        recyclerView.layoutManager = LinearLayoutManager(activity)

        val anchorLoc = IntArray(2)
        anchorView.getLocationOnScreen(anchorLoc)
        val spaceBelow = (screenH - (anchorLoc[1] + anchorView.height) - (24f * density).toInt())
        val maxListHeight = spaceBelow.coerceIn((180f * density).toInt(), (screenH * 0.68f).toInt())
        val popupWidth = (268f * density).toInt().coerceAtMost(screenW - (24f * density).toInt())

        val popupWindow = PopupWindow(
            rootView,
            popupWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            isFocusable = true
            elevation = 12f * density
            setOnDismissListener {
                if (activePopupRef?.get() === this) {
                    activePopupRef = null
                }
            }
        }
        activePopupRef = WeakReference(popupWindow)

        var isEditMode = false
        val displayedItems = ArrayList<MenuItem>()
        val draftHiddenKeys = HashSet<String>()

        fun readSavedHiddenKeys(): HashSet<String> {
            val raw = prefs.getStringSet(getHiddenKey(menuTag), emptySet()) ?: emptySet()
            return HashSet(raw)
        }

        fun loadNormalizedHiddenForMenu(sourceMenu: Menu): HashSet<String> {
            val raw = readSavedHiddenKeys()
            val normalized = HashSet<String>()
            for (i in 0 until sourceMenu.size()) {
                val it = sourceMenu.getItem(i)
                val key = getItemKey(activity, it.itemId)
                if (raw.contains(key) || raw.contains(it.itemId.toString())) {
                    normalized.add(key)
                }
            }
            return normalized
        }

        fun buildOrderedItems(sourceMenu: Menu, editMode: Boolean, hiddenKeys: Set<String>): ArrayList<MenuItem> {
            val result = ArrayList<MenuItem>()
            for (i in 0 until sourceMenu.size()) {
                val item = sourceMenu.getItem(i)
                if (item.title.isNullOrEmpty()) continue
                if (isCurrentlyActionButton(item) || isAlwaysActionBarItem(activity, menuTag, item.itemId)) continue
                val key = getItemKey(activity, item.itemId)
                val isHiddenByUser = hiddenKeys.contains(key) || hiddenKeys.contains(item.itemId.toString())
                if (editMode) {
                    if (item.isVisible || isHiddenByUser) {
                        result.add(item)
                    }
                } else {
                    if (item.isVisible && !isHiddenByUser) {
                        result.add(item)
                    }
                }
            }

            val orderStr = prefs.getString(getPrefKey(menuTag), "") ?: ""
            if (orderStr.isNotEmpty()) {
                val tokens = orderStr.split(",").filter { it.isNotEmpty() }
                val rankMap = tokens.withIndex().associate { it.value to it.index }
                return result.withIndex()
                    .sortedBy { (idx, it) ->
                        val key = getItemKey(activity, it.itemId)
                        rankMap[key] ?: rankMap[it.itemId.toString()] ?: (10000 + idx)
                    }
                    .mapTo(ArrayList()) { it.value }
            }
            return result
        }

        fun saveDraftOrderAndHidden() {
            val editedKeys = displayedItems.map { getItemKey(activity, it.itemId) }
            val editedKeySet = editedKeys.toHashSet()

            val existingOrderStr = prefs.getString(getPrefKey(menuTag), "") ?: ""
            val existingOrder = if (existingOrderStr.isNotEmpty()) {
                existingOrderStr.split(",").filter { it.isNotEmpty() }
            } else {
                defaultOrderByTag[menuTag].orEmpty()
            }

            // Merge edited overflow order back without scrambling toolbar-pinned items
            val mergedOrder = ArrayList<String>()
            var editCursor = 0
            for (token in existingOrder) {
                if (token in editedKeySet) {
                    if (editCursor < editedKeys.size) {
                        mergedOrder.add(editedKeys[editCursor++])
                    }
                } else if (token !in mergedOrder) {
                    mergedOrder.add(token)
                }
            }
            while (editCursor < editedKeys.size) {
                val nextKey = editedKeys[editCursor++]
                if (nextKey !in mergedOrder) {
                    mergedOrder.add(nextKey)
                }
            }

            val updatedHidden = HashSet<String>(readSavedHiddenKeys())
            editedKeySet.forEach { key ->
                updatedHidden.remove(key)
                if (draftHiddenKeys.contains(key)) {
                    updatedHidden.add(key)
                }
            }
            // Never persist SHOW_AS_ACTION_ALWAYS bar items as hidden
            for (i in 0 until menu.size()) {
                val item = menu.getItem(i)
                if (isAlwaysActionBarItem(activity, menuTag, item.itemId)) {
                    updatedHidden.remove(getItemKey(activity, item.itemId))
                    updatedHidden.remove(item.itemId.toString())
                }
            }

            // Clean up any legacy numeric keys for edited items
            displayedItems.forEach { item ->
                val numKey = item.itemId.toString()
                if (numKey != getItemKey(activity, item.itemId)) {
                    updatedHidden.remove(numKey)
                }
            }

            prefs.edit()
                .putString(getPrefKey(menuTag), mergedOrder.joinToString(","))
                .putStringSet(getHiddenKey(menuTag), updatedHidden)
                .apply()

            displayedItems.forEach { item ->
                val key = getItemKey(activity, item.itemId)
                item.isVisible = !draftHiddenKeys.contains(key)
            }
        }

        lateinit var adapter: OverflowMenuAdapter
        val itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun isLongPressDragEnabled() = isEditMode

            override fun onMove(
                rv: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (!isEditMode) return false
                val fromPos = viewHolder.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                if (fromPos != RecyclerView.NO_POSITION && toPos != RecyclerView.NO_POSITION) {
                    Collections.swap(displayedItems, fromPos, toPos)
                    adapter.notifyItemMoved(fromPos, toPos)
                    return true
                }
                return false
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        })
        itemTouchHelper.attachToRecyclerView(recyclerView)

        fun applyModeUI() {
            val savedHidden = loadNormalizedHiddenForMenu(menu)
            displayedItems.clear()
            if (isEditMode) {
                draftHiddenKeys.clear()
                draftHiddenKeys.addAll(savedHidden)
                displayedItems.addAll(buildOrderedItems(menu, editMode = true, hiddenKeys = draftHiddenKeys))
                btnEditToggle.setImageResource(com.goodwy.commons.R.drawable.ic_check_vector)
                btnEditToggle.applyColorFilter(primaryColor)
                btnEditToggle.contentDescription = activity.getString(com.goodwy.commons.R.string.ok)
                btnReset.visibility = View.VISIBLE
                btnReset.applyColorFilter(textColor.adjustAlpha(0.75f))
                recyclerView.setPadding(0, (44f * density).toInt(), 0, (4f * density).toInt())
                rootView.minimumHeight = (96f * density).toInt()
            } else {
                displayedItems.addAll(buildOrderedItems(menu, editMode = false, hiddenKeys = savedHidden))
                btnEditToggle.setImageResource(com.goodwy.commons.R.drawable.ic_edit_vector)
                btnEditToggle.applyColorFilter(textColor.adjustAlpha(0.85f))
                btnEditToggle.contentDescription = activity.getString(R.string.customize_options_menu)
                btnReset.visibility = View.GONE
                recyclerView.setPadding(0, (4f * density).toInt(), 0, (4f * density).toInt())
                rootView.minimumHeight = (48f * density).toInt()
            }

            headerActions.bringToFront()
            adapter.isEditMode = isEditMode
            adapter.notifyDataSetChanged()
            if (!isEditMode) {
                recyclerView.scrollToPosition(0)
            }

            fun updatePopupHeight() {
                val lp = recyclerView.layoutParams
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                recyclerView.layoutParams = lp

                rootView.measure(
                    View.MeasureSpec.makeMeasureSpec(popupWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxListHeight, View.MeasureSpec.AT_MOST)
                )
                val targetH = rootView.measuredHeight.coerceIn(rootView.minimumHeight, maxListHeight)
                val finalLp = recyclerView.layoutParams
                finalLp.height = if (rootView.measuredHeight >= maxListHeight) maxListHeight else ViewGroup.LayoutParams.WRAP_CONTENT
                recyclerView.layoutParams = finalLp
                if (popupWindow.isShowing) {
                    popupWindow.update(anchorView, 0, (2f * density).toInt(), popupWidth, targetH)
                } else {
                    popupWindow.height = targetH
                }
            }

            updatePopupHeight()
            recyclerView.post {
                if (popupWindow.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                    updatePopupHeight()
                }
            }
        }

        adapter = OverflowMenuAdapter(
            activity = activity,
            items = displayedItems,
            hiddenKeys = draftHiddenKeys,
            textColor = textColor,
            primaryColor = primaryColor,
            showIcons = showIcons,
            touchHelper = itemTouchHelper,
            onItemClick = { clicked ->
                if (!isEditMode) {
                    popupWindow.dismiss()
                    val sub = clicked.subMenu
                    if (clicked.hasSubMenu() && sub != null && sub.size() > 0) {
                        showSubMenuPopup(activity, anchorView, sub, bgColor, textColor, primaryColor, onItemClick)
                    } else {
                        onItemClick(clicked)
                    }
                }
            },
            onToggleHide = { item ->
                val key = getItemKey(activity, item.itemId)
                if (draftHiddenKeys.contains(key)) {
                    draftHiddenKeys.remove(key)
                } else {
                    draftHiddenKeys.add(key)
                }
            }
        )
        recyclerView.adapter = adapter

        btnEditToggle.setOnClickListener {
            if (isEditMode) {
                saveDraftOrderAndHidden()
                onChanged()
                isEditMode = false
                applyModeUI()
            } else {
                isEditMode = true
                applyModeUI()
            }
        }

        btnReset.setOnClickListener {
            for (i in 0 until menu.size()) {
                val item = menu.getItem(i)
                if (isItemHidden(activity, menuTag, item.itemId)) {
                    item.isVisible = true
                }
            }
            prefs.edit()
                .remove(getPrefKey(menuTag))
                .remove(getHiddenKey(menuTag))
                .apply()
            activity.toast(R.string.menu_order_reset)
            onChanged()
            applyModeUI()
        }

        applyModeUI()
        popupWindow.showAsDropDown(anchorView, 0, (2f * density).toInt(), Gravity.END)
    }

    private fun showSubMenuPopup(
        activity: Activity,
        anchorView: View,
        subMenu: SubMenu,
        bgColor: Int,
        textColor: Int,
        primaryColor: Int,
        onItemClick: (MenuItem) -> Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val density = activity.resources.displayMetrics.density
        val visibleItems = ArrayList<MenuItem>()
        for (i in 0 until subMenu.size()) {
            val s = subMenu.getItem(i)
            if (s.isVisible && !s.title.isNullOrEmpty()) {
                visibleItems.add(s)
            }
        }
        if (visibleItems.isEmpty()) return

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padV = (4f * density).toInt()
            setPadding(0, padV, 0, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(bgColor)
                setStroke((1f * density).toInt().coerceAtLeast(1), textColor.adjustAlpha(0.14f))
            }
        }

        val popupWidth = (228f * density).toInt().coerceAtMost(activity.resources.displayMetrics.widthPixels - (24f * density).toInt())
        val popup = PopupWindow(container, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            isFocusable = true
            elevation = 12f * density
        }
        activePopupRef = WeakReference(popup)

        val inflater = LayoutInflater.from(activity)
        visibleItems.forEach { subItem ->
            val row = inflater.inflate(R.layout.item_overflow_menu_row, container, false)
            val title = row.findViewById<TextView>(R.id.overflowItemTitle)
            title.text = subItem.title
            title.setTextColor(textColor)
            row.setOnClickListener {
                popup.dismiss()
                onItemClick(subItem)
            }
            container.addView(row)
        }

        popup.showAsDropDown(anchorView, 0, (2f * density).toInt(), Gravity.END)
    }

    private class OverflowMenuAdapter(
        private val activity: Activity,
        private val items: List<MenuItem>,
        private val hiddenKeys: Set<String>,
        private val textColor: Int,
        private val primaryColor: Int,
        private val showIcons: Boolean,
        private val touchHelper: ItemTouchHelper,
        private val onItemClick: (MenuItem) -> Unit,
        private val onToggleHide: (MenuItem) -> Unit
    ) : RecyclerView.Adapter<OverflowMenuAdapter.ViewHolder>() {

        var isEditMode: Boolean = false

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val root: View = view.findViewById(R.id.overflowRowRoot)
            val icon: ImageView = view.findViewById(R.id.overflowItemIcon)
            val title: TextView = view.findViewById(R.id.overflowItemTitle)
            val submenuArrow: ImageView = view.findViewById(R.id.overflowSubmenuArrow)
            val hideBtn: ImageButton = view.findViewById(R.id.overflowItemHide)
            val dragHandle: ImageView = view.findViewById(R.id.overflowItemDrag)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_overflow_menu_row, parent, false)
            return ViewHolder(view)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val density = activity.resources.displayMetrics.density
            val key = getItemKey(activity, item.itemId)
            val isHidden = isEditMode && hiddenKeys.contains(key)

            holder.title.text = item.title
            holder.title.setTextColor(textColor)
            val rowAlpha = if (isHidden) 0.4f else 1.0f
            holder.title.alpha = rowAlpha

            val drawableCopy = item.icon?.constantState?.newDrawable()?.mutate() ?: item.icon
            if (showIcons && drawableCopy != null) {
                holder.icon.visibility = View.VISIBLE
                holder.icon.setImageDrawable(drawableCopy)
                holder.icon.applyColorFilter(if (isEditMode) primaryColor else textColor.adjustAlpha(0.85f))
                holder.icon.alpha = rowAlpha
            } else {
                holder.icon.visibility = View.GONE
                holder.icon.setImageDrawable(null)
            }

            if (isEditMode) {
                holder.root.setPadding(
                    (16f * density).toInt(),
                    (6f * density).toInt(),
                    (8f * density).toInt(),
                    (6f * density).toInt()
                )
                holder.submenuArrow.visibility = View.GONE
                holder.hideBtn.visibility = View.VISIBLE
                holder.dragHandle.visibility = View.VISIBLE
                holder.hideBtn.setImageResource(if (isHidden) R.drawable.ic_eye_off else R.drawable.ic_eye_on)
                holder.hideBtn.applyColorFilter(textColor.adjustAlpha(0.85f))
                holder.dragHandle.applyColorFilter(textColor.adjustAlpha(0.6f))
                holder.root.setOnClickListener(null)
                holder.root.isClickable = false

                holder.hideBtn.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        onToggleHide(items[pos])
                        notifyItemChanged(pos)
                    }
                }

                holder.dragHandle.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        touchHelper.startDrag(holder)
                    }
                    false
                }
            } else {
                // Leave room for the top-end pencil icon on row 0 in normal mode
                val endPad = if (position == 0) (48f * density).toInt() else (14f * density).toInt()
                holder.root.setPadding(
                    (16f * density).toInt(),
                    (8f * density).toInt(),
                    endPad,
                    (8f * density).toInt()
                )
                holder.hideBtn.visibility = View.GONE
                holder.dragHandle.visibility = View.GONE
                holder.dragHandle.setOnTouchListener(null)
                holder.hideBtn.setOnClickListener(null)
                holder.submenuArrow.visibility = if (item.hasSubMenu()) View.VISIBLE else View.GONE
                holder.submenuArrow.applyColorFilter(textColor.adjustAlpha(0.6f))
                holder.root.isClickable = true
                holder.root.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        onItemClick(items[pos])
                    }
                }
            }
        }

        override fun getItemCount() = items.size
    }
}
