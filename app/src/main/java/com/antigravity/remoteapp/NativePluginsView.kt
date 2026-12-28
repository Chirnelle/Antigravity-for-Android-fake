package com.antigravity.remoteapp

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native Plugins management view — aligned with ConversationsView's clean light aesthetic.
 *
 * - Slim 2-row top bar: borderless device pill (left) + minimal Installed/Marketplace text tabs (right),
 *   followed by unified search bar (with magnifying glass) + quiet gray circular `+` button.
 * - Full-bleed white list rows with #F0F0F0 hairline dividers, medium-weight titles, separated version tags,
 *   single-line descriptions, auto-fading scrollbar, and compact soft-blue switches.
 * - Rich Overview detail page: plugin icon/header, suggested prompts, README.md renderer,
 *   collapsible Skills / Rules / UI plugins / MCP (with expandable tool pill chips), and Context usage meter.
 */
class NativePluginsView(context: Context) : FrameLayout(context) {

    enum class PrimaryTab { INSTALLED, MARKETPLACE }
    enum class Category { PLUGINS, SKILLS, RULES }
    private enum class SubPage { LIST, DETAIL, EDITOR, CREATE }

    data class UiPluginEntry(
        val id: String,
        val title: String,
        val description: String,
        val pluginId: String,
        val running: Boolean,
        val proxyPath: String,
        val logoAssetPath: String,
        val logoUrl: String
    )

    var onMarketplaceModeChanged: ((isMarketplace: Boolean, headerHeightPx: Int) -> Unit)? = null
    var onDeviceSelected: ((instanceId: String) -> Unit)? = null
    var onRequestBridgeReconnect: (() -> Unit)? = null
    var onUiPluginsUpdated: ((List<UiPluginEntry>) -> Unit)? = null
    var onOpenUiPlugin: ((UiPluginEntry) -> Unit)? = null
    var onMarketDetailAddClicked: (() -> Unit)? = null
    var onMarketDetailClosed: (() -> Unit)? = null

    var palette: ShellPalette = ShellPalette.of(false)
        set(value) {
            field = value
            applyPalette()
        }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var topContentInsetPx = 0
    private var bottomContentInsetPx = 0

    private var primaryTab: PrimaryTab = PrimaryTab.INSTALLED
    private var category: Category = Category.PLUGINS
    private var subPage: SubPage = SubPage.LIST
    private var searchQuery: String = ""

    private var remoteInstances: List<ConversationsView.RemoteInstance> = emptyList()
    private var selectedInstanceId: String = ""
    private var selectedDeviceLabel: String = "This PC"
    private var activeDevicePopup: PopupWindow? = null

    private var inventoryJson: JSONObject? = null
    private var loading: Boolean = false
    private var lastError: String = ""

    // Detail / Editor state
    private var currentPluginObj: JSONObject? = null
    private var marketDetailActive: Boolean = false
    private var marketDetailObj: JSONObject? = null
    private var marketAddBtn: TextView? = null
    private var marketAddInProgress: Boolean = false
    private var preAddPluginIds: Set<String> = emptySet()
    private var editorTitle: String = ""
    private var editorRelPath: String = ""
    private var editorKind: String = ""
    private var editorItemId: String = ""
    private var editorReadOnly: Boolean = false
    private var editorDeletable: Boolean = false
    private var editorReturnToDetail: Boolean = false

    // Root containers
    private val rootCol: LinearLayout
    private val headerBox: LinearLayout
    private val devicePill: LinearLayout
    private val devicePillLabel: TextView
    private val devicePillChevron: ImageView
    private val marketBtn: TextView
    private val refreshBtn: TextView
    private val pinnedSearchRow: LinearLayout
    private val pinnedSearchInput: EditText

    private val bodyHost: FrameLayout
    private val listScroll: ScrollView
    private val listContainer: LinearLayout
    private val detailScroll: ScrollView
    private val detailContainer: LinearLayout
    private val editorCol: LinearLayout
    private val createScroll: ScrollView
    private val createContainer: LinearLayout

    init {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        setBackgroundColor(Color.WHITE)

        rootCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(rootCol)

        // ---- Slim Pinned Native Header (Row 1 only; no hard bottom divider) ----
        headerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(8), dp(16), dp(4))
            elevation = 0f
        }
        rootCol.addView(headerBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerBox.addView(row1, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Left: Borderless device pill matching ConversationsView's "All devices v"
        devicePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(0), dp(8), dp(0))
            background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(18))
            onTapOnly { showDeviceDropdown() }
        }
        devicePillLabel = TextView(context).apply {
            text = selectedDeviceLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(138)
        }
        devicePill.addView(devicePillLabel)

        devicePillChevron = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_down_obtuse)
            setColorFilter(palette.textSecondary)
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(4) }
        }
        devicePill.addView(devicePillChevron)
        row1.addView(devicePill, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)))

        // Spacer
        row1.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))

        // Right: Single "Market" pill button (switches to "← Plugins" when in Market mode)
        marketBtn = TextView(context).apply {
            text = "Market"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(18))
            onTapOnly {
                if (primaryTab == PrimaryTab.INSTALLED) {
                    setPrimaryTab(PrimaryTab.MARKETPLACE)
                } else {
                    setPrimaryTab(PrimaryTab.INSTALLED)
                }
            }
        }
        row1.addView(marketBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply {
            marginEnd = dp(6)
        })

        refreshBtn = TextView(context).apply {
            text = "↻"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            onTapOnly { refreshInventory(showSpinner = true) }
        }
        row1.addView(refreshBtn, LinearLayout.LayoutParams(dp(32), dp(32)))

        // Row 2 (Pinned inside headerBox): Unified search bar + quiet gray circular '+' button
        pinnedSearchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val searchPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(22))
        }
        searchPill.addView(SearchGlassIconView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) }
        })
        pinnedSearchInput = EditText(context).apply {
            hint = "Search plugins, skills, rules"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(palette.text)
            setHintTextColor(Color.parseColor("#80868B"))
            isSingleLine = true
            background = null
            setPadding(0, dp(9), 0, dp(9))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString().orEmpty()
                    if (q != searchQuery) {
                        searchQuery = q
                        renderInventoryItemsOnly()
                    }
                }
            })
        }
        searchPill.addView(pinnedSearchInput, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        pinnedSearchRow.addView(searchPill, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) })

        val addBtn = TextView(context).apply {
            text = "+"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            setTextColor(Color.parseColor("#3C4043"))
            gravity = Gravity.CENTER
            background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(21))
            contentDescription = "Create new"
            onTapOnly { openCreatePage() }
        }
        pinnedSearchRow.addView(addBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        headerBox.addView(pinnedSearchRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        headerBox.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (primaryTab == PrimaryTab.MARKETPLACE && visibility == View.VISIBLE) {
                onMarketplaceModeChanged?.invoke(true, headerBox.height)
            }
        }

        // ---- Body Host ----
        bodyHost = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.WHITE)
        }
        rootCol.addView(bodyHost)

        // 1. Installed list ScrollView (auto-fading scrollbar + bottom clearance above 5 nav buttons)
        listScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(164))
        }
        listScroll.addView(listContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bodyHost.addView(listScroll)

        // 2. Plugin Overview Detail ScrollView
        detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            clipToPadding = false
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        detailContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(104))
        }
        detailScroll.addView(detailContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bodyHost.addView(detailScroll)

        // 3. File Editor
        editorCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(4), dp(16), dp(16))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        bodyHost.addView(editorCol)

        // 4. Create New
        createScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        createContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(104))
        }
        createScroll.addView(createContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bodyHost.addView(createScroll)

        updatePrimaryTabStyles()
        renderInstalledList()
    }

    // ---- Public API ----

    fun setTopContentInset(px: Int) {
        topContentInsetPx = px.coerceAtLeast(0)
        headerBox.setPadding(dp(16), topContentInsetPx + dp(8), dp(16), dp(4))
    }

    fun setBottomContentInset(px: Int) {
        bottomContentInsetPx = px.coerceAtLeast(0)
        val padBottom = bottomContentInsetPx + dp(164)
        listContainer.setPadding(0, dp(4), 0, padBottom)
        detailContainer.setPadding(dp(16), dp(4), dp(16), padBottom)
        createContainer.setPadding(dp(16), dp(4), dp(16), padBottom)
    }

    fun setRemoteInstances(instances: List<ConversationsView.RemoteInstance>) {
        remoteInstances = instances
        val firstOnline = instances.firstOrNull { it.online } ?: instances.firstOrNull()
        if (selectedInstanceId.isEmpty() && firstOnline != null) {
            selectedInstanceId = firstOnline.id
            selectedDeviceLabel = firstOnline.name.ifBlank { "This PC" }
            devicePillLabel.text = selectedDeviceLabel
        }
    }

    fun isMarketplaceActive(): Boolean = primaryTab == PrimaryTab.MARKETPLACE

    fun getHeaderHeightPx(): Int = headerBox.height.coerceAtLeast(topContentInsetPx + dp(52))

    fun onShown() {
        if (primaryTab == PrimaryTab.INSTALLED) {
            if (inventoryJson == null && !loading) {
                refreshInventory(showSpinner = true)
            }
            onMarketplaceModeChanged?.invoke(false, getHeaderHeightPx())
        } else {
            onMarketplaceModeChanged?.invoke(true, getHeaderHeightPx())
        }
    }

    fun refreshInventory(showSpinner: Boolean = false, force: Boolean = false) {
        if (showSpinner) {
            loading = true
            lastError = ""
            if (subPage == SubPage.LIST) renderInstalledList()
        }
        BridgeClient.requestPluginsInventory(context, force = force) { raw ->
            uiHandler.post {
                loading = false
                if (raw.isNullOrBlank()) {
                    lastError = "PC Bridge is not connected. Reconnect to manage local plugins, skills, and rules."
                } else {
                    try {
                        val obj = JSONObject(raw)
                        if (obj.optBoolean("ok", false)) {
                            inventoryJson = obj
                            lastError = ""
                            notifyUiPlugins(obj)
                        } else {
                            lastError = obj.optString("error", "Failed to load plugins inventory")
                        }
                    } catch (e: Exception) {
                        lastError = "Invalid response from PC Bridge"
                    }
                }
                if (subPage == SubPage.LIST) {
                    renderInstalledList()
                } else if (subPage == SubPage.DETAIL) {
                    val curId = currentPluginObj?.optString("id").orEmpty()
                    val updated = findPluginById(curId)
                    if (updated != null) {
                        currentPluginObj = updated
                        renderPluginOverview(updated)
                    } else {
                        showSubPage(SubPage.LIST)
                    }
                }
            }
        }
    }

    private fun notifyUiPlugins(inv: JSONObject) {
        val arr = inv.optJSONArray("uiPlugins") ?: JSONArray()
        val list = ArrayList<UiPluginEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val u = arr.optJSONObject(i) ?: continue
            list.add(
                UiPluginEntry(
                    id = u.optString("id", ""),
                    title = u.optString("title", u.optString("id")),
                    description = u.optString("description", ""),
                    pluginId = u.optString("pluginId", ""),
                    running = u.optBoolean("running", false),
                    proxyPath = u.optString("proxyPath", ""),
                    logoAssetPath = u.optString("logoAssetPath", ""),
                    logoUrl = u.optString("logoUrl", "")
                )
            )
        }
        onUiPluginsUpdated?.invoke(list)
    }

    fun back(): Boolean {
        activeDevicePopup?.dismiss()
        if (primaryTab == PrimaryTab.MARKETPLACE) {
            if (marketDetailActive) {
                closeMarketPluginDetail()
                return true
            }
            setPrimaryTab(PrimaryTab.INSTALLED)
            return true
        }
        return when (subPage) {
            SubPage.EDITOR -> {
                if (editorReturnToDetail && currentPluginObj != null) {
                    showSubPage(SubPage.DETAIL)
                } else {
                    showSubPage(SubPage.LIST)
                }
                true
            }
            SubPage.DETAIL, SubPage.CREATE -> {
                showSubPage(SubPage.LIST)
                true
            }
            SubPage.LIST -> false
        }
    }

    // ---- Native Marketplace Plugin Detail Overlay ----

    private var currentMarketDetailKey: String = ""

    fun showMarketPluginDetail(detail: JSONObject) {
        if (detail.optBoolean("cancelled", false)) {
            closeMarketPluginDetail(notifyWeb = false)
            return
        }
        if (primaryTab != PrimaryTab.MARKETPLACE) return
        val wasActive = marketDetailActive
        val slug = detail.optString("slug", "").trim()
        val name = detail.optString("name", "").trim()
        val merged = mergeMarketWithLocalPlugin(detail, slug, name)
        val key = slug.ifBlank { name.lowercase() }
        val isNewPlugin = !wasActive || (key.isNotBlank() && key != currentMarketDetailKey)
        currentMarketDetailKey = key
        marketDetailActive = true
        marketDetailObj = merged
        setBackgroundColor(Color.WHITE)
        bodyHost.visibility = View.VISIBLE
        listScroll.visibility = View.GONE
        detailScroll.visibility = View.VISIBLE
        editorCol.visibility = View.GONE
        createScroll.visibility = View.GONE
        pinnedSearchRow.visibility = View.GONE
        renderPluginOverview(merged, isMarketPreview = true)
        if (isNewPlugin) {
            detailScroll.scrollTo(0, 0)
        }
    }

    private fun mergeMarketWithLocalPlugin(detail: JSONObject, slug: String, name: String): JSONObject {
        val out = JSONObject(detail.toString())
        val local = findLocalPlugin(slug, name) ?: return out
        out.put("isAdded", true)
        if (out.optString("id", "").isBlank()) out.put("id", local.optString("id", ""))
        if (out.optString("logoAssetPath", "").isBlank()) out.put("logoAssetPath", local.optString("logoAssetPath", ""))
        if (out.optString("logoUrl", "").isBlank()) out.put("logoUrl", local.optString("logoUrl", ""))
        if (out.optString("description", "").isBlank()) out.put("description", local.optString("description", ""))
        if (out.optString("version", "").isBlank()) out.put("version", local.optString("version", ""))
        if (out.optString("readmeRelPath", "").isBlank()) out.put("readmeRelPath", local.optString("readmeRelPath", ""))
        val arrayFields = listOf("suggestedPrompts", "skills", "rules", "uiPlugins", "mcpServers", "readmeVariants")
        for (f in arrayFields) {
            val existing = out.optJSONArray(f)
            val locArr = local.optJSONArray(f)
            if ((existing == null || existing.length() == 0) && locArr != null && locArr.length() > 0) {
                out.put(f, locArr)
            }
        }
        if (out.optJSONObject("contextUsage") == null && local.optJSONObject("contextUsage") != null) {
            out.put("contextUsage", local.optJSONObject("contextUsage"))
        }
        return out
    }

    fun closeMarketPluginDetail(notifyWeb: Boolean = true) {
        if (!marketDetailActive) return
        marketDetailActive = false
        currentMarketDetailKey = ""
        marketDetailObj = null
        marketAddBtn = null
        marketAddInProgress = false
        if (primaryTab == PrimaryTab.MARKETPLACE) {
            setBackgroundColor(Color.TRANSPARENT)
            bodyHost.visibility = View.GONE
        }
        if (notifyWeb) {
            onMarketDetailClosed?.invoke()
        }
    }

    fun onMarketAddResult(res: JSONObject) {
        val added = res.optBoolean("added", false)
        val name = res.optString("name", marketDetailObj?.optString("name", "") ?: "")
        val slug = res.optString("slug", marketDetailObj?.optString("slug", "") ?: "")
        marketAddInProgress = false
        if (added) {
            marketDetailObj?.put("isAdded", true)
            marketDetailObj?.put("isAdding", false)
            updateMarketAddButtonState(isAdded = true, isAdding = false)
            syncAndEnableNewlyAddedPlugin(slug, name, attempt = 0)
        } else {
            val err = res.optString("error", "")
            if (err.isNotBlank()) {
                Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                updateMarketAddButtonState(isAdded = false, isAdding = false)
            } else {
                // Still poll PC inventory in case installation succeeded in background
                syncAndEnableNewlyAddedPlugin(slug, name, attempt = 0)
            }
        }
    }

    private fun updateMarketAddButtonState(isAdded: Boolean, isAdding: Boolean) {
        val btn = marketAddBtn ?: return
        when {
            isAdded -> {
                btn.text = "✓ Added"
                btn.setTextColor(Color.parseColor("#137333"))
                btn.background = pillBg(Color.parseColor("#E6F4EA"), Color.TRANSPARENT, dp(16))
                btn.isEnabled = false
            }
            isAdding -> {
                btn.text = "Adding…"
                btn.setTextColor(Color.WHITE)
                btn.background = pillBg(Color.parseColor("#8AB4F8"), Color.TRANSPARENT, dp(16))
                btn.isEnabled = false
            }
            else -> {
                btn.text = "Add"
                btn.setTextColor(Color.WHITE)
                btn.background = pillBg(Color.parseColor("#1A73E8"), Color.TRANSPARENT, dp(16))
                btn.isEnabled = true
            }
        }
    }

    private fun currentPluginIdsSet(): Set<String> {
        val arr = inventoryJson?.optJSONArray("plugins") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
            if (id.isNotEmpty()) out.add(id)
        }
        return out
    }

    private fun syncAndEnableNewlyAddedPlugin(slug: String, displayName: String, attempt: Int) {
        val delayMs = when (attempt) {
            0 -> 700L
            1 -> 2200L
            2 -> 3500L
            else -> return
        }
        uiHandler.postDelayed({
            BridgeClient.requestPluginsInventory(context, force = true) { raw ->
                uiHandler.post {
                    val obj = runCatching { JSONObject(raw ?: "") }.getOrNull()
                    if (obj != null && obj.optBoolean("ok", false)) {
                        inventoryJson = obj
                        lastError = ""
                        notifyUiPlugins(obj)
                        val arr = obj.optJSONArray("plugins") ?: JSONArray()
                        var matchedId = ""
                        var matchedEnabled = true
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val id = item.optString("id", "").trim()
                            val pName = item.optString("name", "").trim()
                            val isNew = id.isNotEmpty() && !preAddPluginIds.contains(id)
                            val isSlugMatch = slug.isNotBlank() && (id.equals(slug, true) || pName.equals(displayName, true))
                            if (isNew || isSlugMatch) {
                                matchedId = id
                                matchedEnabled = item.optBoolean("enabled", true)
                                break
                            }
                        }
                        if (matchedId.isNotBlank()) {
                            updateMarketAddButtonState(isAdded = true, isAdding = false)
                            if (!matchedEnabled) {
                                BridgeClient.togglePlugin(context, matchedId, true) {
                                    uiHandler.post {
                                        refreshInventory(showSpinner = false, force = true)
                                    }
                                }
                            } else if (subPage == SubPage.LIST && primaryTab == PrimaryTab.INSTALLED) {
                                renderInstalledList()
                            }
                            Toast.makeText(context, "Added & enabled ${displayName.ifBlank { matchedId }}", Toast.LENGTH_SHORT).show()
                            return@post
                        }
                    }
                    if (attempt < 2) {
                        syncAndEnableNewlyAddedPlugin(slug, displayName, attempt + 1)
                    } else {
                        if (!marketDetailObj?.optBoolean("isAdded", false)!!) {
                            updateMarketAddButtonState(isAdded = false, isAdding = false)
                        }
                        refreshInventory(showSpinner = false, force = true)
                    }
                }
            }
        }, delayMs)
    }

    private fun findLocalPlugin(slug: String, name: String): JSONObject? {
        val arr = inventoryJson?.optJSONArray("plugins") ?: return null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString("id", "")
            val pName = item.optString("name", "")
            if ((slug.isNotBlank() && id.equals(slug, true)) || (name.isNotBlank() && pName.equals(name, true))) {
                return item
            }
        }
        return null
    }

    private fun isLocallyInstalled(slug: String, name: String): Boolean {
        return findLocalPlugin(slug, name) != null
    }

    private fun wrapHtmlForDetailWebView(innerHtml: String): String {
        return """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              body{margin:0;padding:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;font-size:14px;line-height:1.6;color:#1F1F1F;background:#FFFFFF;word-break:break-word;}
              h1{font-size:18px;font-weight:600;margin:14px 0 8px;}
              h2{font-size:16px;font-weight:600;margin:14px 0 6px;}
              h3{font-size:14.5px;font-weight:600;margin:12px 0 6px;}
              p{margin:6px 0;}
              a{color:#1A73E8;text-decoration:none;}
              img{max-width:100%;height:auto;border-radius:8px;margin:6px 0;}
              code{background:#F1F3F4;padding:1px 5px;border-radius:4px;font-size:12.5px;font-family:monospace;}
              pre{background:#F8F9FA;border:1px solid #E8EAED;border-radius:8px;padding:10px;overflow-x:auto;font-size:12px;}
              pre code{background:transparent;padding:0;}
              ul,ol{padding-left:20px;margin:6px 0;}
              li{margin:3px 0;}
              table{border-collapse:collapse;width:100%;margin:8px 0;font-size:12.5px;}
              th,td{border:1px solid #E8EAED;padding:6px 8px;text-align:left;vertical-align:top;}
              th{background:#F8F9FA;font-weight:600;}
              blockquote{margin:8px 0;padding:4px 12px;border-left:3px solid #DADCE0;color:#5F6368;}
              svg{max-width:28px;max-height:28px;vertical-align:middle;}
            </style></head><body>$innerHtml</body></html>
        """.trimIndent()
    }

    // ---- Tab & Device Switcher ----

    private fun setPrimaryTab(tab: PrimaryTab) {
        if (primaryTab == tab) return
        if (marketDetailActive && tab == PrimaryTab.INSTALLED) {
            closeMarketPluginDetail(notifyWeb = true)
        }
        primaryTab = tab
        updatePrimaryTabStyles()
        if (tab == PrimaryTab.MARKETPLACE) {
            setBackgroundColor(Color.TRANSPARENT)
            bodyHost.visibility = View.GONE
            onMarketplaceModeChanged?.invoke(true, getHeaderHeightPx())
        } else {
            setBackgroundColor(Color.WHITE)
            bodyHost.visibility = View.VISIBLE
            showSubPage(SubPage.LIST)
            onMarketplaceModeChanged?.invoke(false, getHeaderHeightPx())
            refreshInventory(showSpinner = (inventoryJson == null && !loading), force = true)
        }
    }

    private fun updatePrimaryTabStyles() {
        val isInst = primaryTab == PrimaryTab.INSTALLED
        marketBtn.text = if (isInst) "Market" else "← Plugins"
        refreshBtn.visibility = if (isInst) View.VISIBLE else View.GONE
        pinnedSearchRow.visibility = if (isInst && subPage == SubPage.LIST) View.VISIBLE else View.GONE
    }

    private fun showDeviceDropdown() {
        activeDevicePopup?.dismiss()
        val popupCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = pillBg(Color.WHITE, Color.parseColor("#E8EAED"), dp(14))
            elevation = dp(8).toFloat()
        }

        val items = mutableListOf<Triple<String, String, Boolean>>()
        items.add(Triple("remote", "Remote (Cloud)", true))
        if (remoteInstances.isEmpty()) {
            items.add(Triple("", "This PC (Local Bridge)", true))
        } else {
            for (inst in remoteInstances) {
                items.add(Triple(inst.id, inst.name.ifBlank { inst.id }, inst.online))
            }
        }

        val popup = PopupWindow(
            popupCol,
            dp(236),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
            setOnDismissListener {
                devicePillChevron.animate().rotation(0f).setDuration(140).start()
                activeDevicePopup = null
            }
        }

        for ((id, label, online) in items) {
            val isSelected = (id == selectedInstanceId) || (id == "remote" && selectedInstanceId == "remote")
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                if (isSelected) {
                    background = pillBg(Color.parseColor("#E8F0FE"), Color.TRANSPARENT, dp(10))
                }
                onTapOnly {
                    selectedInstanceId = id
                    selectedDeviceLabel = label
                    devicePillLabel.text = label
                    popup.dismiss()
                    onDeviceSelected?.invoke(id)
                    if (id == "remote") {
                        Toast.makeText(context, "Switched to Remote (Cloud)", Toast.LENGTH_SHORT).show()
                    } else {
                        refreshInventory(showSpinner = true)
                    }
                }
            }
            val iconView = DeviceDropdownIconView(context, isCloud = (id == "remote"), online = online)
            row.addView(iconView, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })

            row.addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(if (isSelected) Color.parseColor("#1A73E8") else palette.text)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

            if (isSelected) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(Color.parseColor("#1A73E8"))
                })
            }
            popupCol.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        devicePillChevron.animate().rotation(180f).setDuration(140).start()
        activeDevicePopup = popup
        popup.showAsDropDown(devicePill, 0, dp(6))
    }

    // ---- Sub-page Navigation ----

    private fun showSubPage(page: SubPage) {
        subPage = page
        listScroll.visibility = if (page == SubPage.LIST) View.VISIBLE else View.GONE
        detailScroll.visibility = if (page == SubPage.DETAIL) View.VISIBLE else View.GONE
        editorCol.visibility = if (page == SubPage.EDITOR) View.VISIBLE else View.GONE
        createScroll.visibility = if (page == SubPage.CREATE) View.VISIBLE else View.GONE
        pinnedSearchRow.visibility = if (primaryTab == PrimaryTab.INSTALLED && page == SubPage.LIST) View.VISIBLE else View.GONE
        if (page == SubPage.LIST) renderInstalledList()
    }

    // ---- Installed List Rendering (ConversationsView-aligned, search pinned above) ----

    private fun renderInstalledList() {
        listContainer.removeAllViews()

        // Lightweight category pills (no hard divider)
        val catRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        listContainer.addView(catRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val pCount = inventoryJson?.optJSONArray("plugins")?.length() ?: 0
        val sCount = inventoryJson?.optJSONArray("skills")?.length() ?: 0
        val rCount = inventoryJson?.optJSONArray("rules")?.length() ?: 0

        catRow.addView(makeCategoryChip("Plugins ($pCount)", category == Category.PLUGINS) {
            category = Category.PLUGINS
            renderInstalledList()
        })
        catRow.addView(makeCategoryChip("Skills ($sCount)", category == Category.SKILLS) {
            category = Category.SKILLS
            renderInstalledList()
        })
        catRow.addView(makeCategoryChip("Rules ($rCount)", category == Category.RULES) {
            category = Category.RULES
            renderInstalledList()
        })

        // Full-bleed items holder (includes vertical UI Plugin entry rows at top when on Plugins tab)
        val itemsHolder = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "items_holder"
        }
        listContainer.addView(itemsHolder, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        renderInventoryItemsInto(itemsHolder)
    }

    private fun renderInventoryItemsOnly() {
        val holder = listContainer.findViewWithTag<LinearLayout>("items_holder") ?: return
        renderInventoryItemsInto(holder)
    }

    private fun renderInventoryItemsInto(holder: LinearLayout) {
        holder.removeAllViews()

        if (selectedInstanceId == "remote") {
            holder.addView(makeNoticeCard(
                "Remote (Cloud) selected",
                "Local plugins, skills, and rules live on your PC. Switch to your PC in the top menu to edit them, or open Marketplace.",
                "Switch to PC"
            ) {
                val firstPc = remoteInstances.firstOrNull()
                selectedInstanceId = firstPc?.id ?: ""
                selectedDeviceLabel = firstPc?.name?.ifBlank { "This PC" } ?: "This PC"
                devicePillLabel.text = selectedDeviceLabel
                refreshInventory(showSpinner = true)
            })
            return
        }

        if (loading) {
            holder.addView(makeEmptyText("Loading local customizations..."))
            return
        }

        if (lastError.isNotBlank()) {
            holder.addView(makeNoticeCard("PC Bridge Unavailable", lastError, "Reconnect") {
                onRequestBridgeReconnect?.invoke()
                refreshInventory(showSpinner = true)
            })
            return
        }

        val inv = inventoryJson
        if (inv == null) {
            holder.addView(makeEmptyText("No data yet. Tap ↻ to refresh."))
            return
        }

        val q = searchQuery.trim().lowercase()
        when (category) {
            Category.PLUGINS -> {
                // Vertical UI Plugin panel entries right below pinned search bar (scrolls with list, PC linear icons)
                val uiArr = inv.optJSONArray("uiPlugins") ?: JSONArray()
                val uiMatches = ArrayList<UiPluginEntry>()
                for (i in 0 until uiArr.length()) {
                    val u = uiArr.optJSONObject(i) ?: continue
                    val title = u.optString("title", u.optString("id"))
                    if (q.isNotEmpty() && !title.lowercase().contains(q)) continue
                    if (!u.optBoolean("running", false)) continue
                    uiMatches.add(
                        UiPluginEntry(
                            id = u.optString("id", ""),
                            title = title,
                            description = u.optString("description", ""),
                            pluginId = u.optString("pluginId", ""),
                            running = true,
                            proxyPath = u.optString("proxyPath", ""),
                            logoAssetPath = u.optString("logoAssetPath", ""),
                            logoUrl = u.optString("logoUrl", "")
                        )
                    )
                }
                if (uiMatches.isNotEmpty()) {
                    holder.addView(TextView(context).apply {
                        text = "UI Panels"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(Color.parseColor("#80868B"))
                        setPadding(dp(16), dp(4), dp(16), dp(4))
                    })
                    uiMatches.forEachIndexed { idx, entry ->
                        if (idx > 0) holder.addView(makeHairlineDivider())
                        holder.addView(makeUiPluginEntryRow(entry))
                    }
                    holder.addView(makeHairlineDivider(marginTopDp = 2, marginBottomDp = 6))
                    holder.addView(TextView(context).apply {
                        text = "Installed"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(Color.parseColor("#80868B"))
                        setPadding(dp(16), dp(4), dp(16), dp(4))
                    })
                }
                val uiShown = uiMatches.size

                val arr = inv.optJSONArray("plugins") ?: JSONArray()
                var shown = 0
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val name = p.optString("name", p.optString("id"))
                    val desc = p.optString("description", "")
                    if (q.isNotEmpty() && !name.lowercase().contains(q) && !desc.lowercase().contains(q)) continue
                    if (shown > 0) holder.addView(makeHairlineDivider())
                    holder.addView(makePluginListRow(p))
                    shown++
                }
                if (shown == 0 && uiShown == 0) holder.addView(makeEmptyText("No matching plugins found."))
            }
            Category.SKILLS -> {
                val arr = inv.optJSONArray("skills") ?: JSONArray()
                var shown = 0
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val name = s.optString("name", "")
                    val desc = s.optString("description", "")
                    val rel = s.optString("relPath", "")
                    if (q.isNotEmpty() && !name.lowercase().contains(q) && !desc.lowercase().contains(q) && !rel.lowercase().contains(q)) continue
                    if (shown > 0) holder.addView(makeHairlineDivider())
                    holder.addView(makeSkillOrRuleListRow(s, isSkill = true))
                    shown++
                }
                if (shown == 0) holder.addView(makeEmptyText("No matching skills found. Tap + to create one."))
            }
            Category.RULES -> {
                val arr = inv.optJSONArray("rules") ?: JSONArray()
                var shown = 0
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    val name = r.optString("name", "")
                    val rel = r.optString("relPath", "")
                    if (q.isNotEmpty() && !name.lowercase().contains(q) && !rel.lowercase().contains(q)) continue
                    if (shown > 0) holder.addView(makeHairlineDivider())
                    holder.addView(makeSkillOrRuleListRow(r, isSkill = false))
                    shown++
                }
                if (shown == 0) holder.addView(makeEmptyText("No matching rules found. Tap + to create one."))
            }
        }
    }

    /** Vertical full-bleed UI Plugin entry row with PC-style linear vector icon. */
    private fun makeUiPluginEntryRow(entry: UiPluginEntry): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            onTapOnly { onOpenUiPlugin?.invoke(entry) }
        }
        row.addView(UiPluginLinearIconView(context, entry.title).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) }
        })
        row.addView(TextView(context).apply {
            text = entry.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.parseColor("#9AA0A6"))
        })
        return row
    }

    /** Full-bleed white list row — medium weight title, separated version tag, single-line desc, compact soft Switch. */
    private fun makePluginListRow(p: JSONObject): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            onTapOnly {
                currentPluginObj = p
                renderPluginOverview(p)
                showSubPage(SubPage.DETAIL)
            }
        }

        val left = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        row.addView(left, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(12)
        })

        // Line 1: Plugin name (Regular/Medium, truncates cleanly) + separated muted version pill
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        left.addView(titleRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val name = p.optString("name", p.optString("id"))
        val ver = p.optString("version", "").trim()
        titleRow.addView(TextView(context).apply {
            text = name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0f).apply {
            if (ver.isNotBlank()) marginEnd = dp(6)
        })
        // Prevent long names from pushing the version tag off-screen: use weight on name if needed
        if (ver.isNotBlank()) {
            (titleRow.getChildAt(0).layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
            }
            // Wait: if name is short we want version tag right next to it, not far right.
            // Use WRAP_CONTENT with maxWidth so short names stay compact AND long names never truncate version!
            (titleRow.getChildAt(0).layoutParams as LinearLayout.LayoutParams).apply {
                width = LayoutParams.WRAP_CONTENT
                weight = 0f
            }
            (titleRow.getChildAt(0) as TextView).maxWidth = dp(200)
            titleRow.addView(TextView(context).apply {
                text = if (ver.startsWith("v", true)) ver else "v$ver"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor("#5F6368"))
                setPadding(dp(6), dp(1), dp(6), dp(1))
                background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(6))
                maxLines = 1
            })
        }

        // Line 2: Single-line ellipsized description
        val desc = p.optString("description", "").trim()
        if (desc.isNotBlank()) {
            left.addView(TextView(context).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(Color.parseColor("#5F6368"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
        }

        // Line 3: Muted metadata (skills · rules · UI · MCP)
        val skillsN = p.optJSONArray("skills")?.length() ?: 0
        val rulesN = p.optJSONArray("rules")?.length() ?: 0
        val uiN = p.optJSONArray("uiPlugins")?.length() ?: 0
        val hasMcp = p.optBoolean("hasMcp", false)
        val metaParts = mutableListOf<String>()
        if (skillsN > 0) metaParts.add("$skillsN skills")
        if (rulesN > 0) metaParts.add("$rulesN rules")
        if (uiN > 0) metaParts.add("$uiN UI")
        if (hasMcp) metaParts.add("MCP")
        if (metaParts.isNotEmpty()) {
            left.addView(TextView(context).apply {
                text = metaParts.joinToString(" · ")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(Color.parseColor("#80868B"))
                maxLines = 1
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
        }

        // Right: Compact, soft-toned Switch
        val pluginId = p.optString("id", "")
        val sw = SoftSwitchView(context).apply {
            isChecked = p.optBoolean("enabled", true)
            onCheckedChanged = { nextState ->
                BridgeClient.togglePlugin(context, pluginId, nextState) { raw ->
                    uiHandler.post {
                        val ok = runCatching { JSONObject(raw ?: "").optBoolean("ok", false) }.getOrDefault(false)
                        if (ok) {
                            p.put("enabled", nextState)
                        } else {
                            setCheckedSilently(!nextState)
                            Toast.makeText(context, "Failed to toggle plugin", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        row.addView(sw, LinearLayout.LayoutParams(dp(40), dp(24)))

        return row
    }

    private fun makeSkillOrRuleListRow(item: JSONObject, isSkill: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            onTapOnly {
                val rel = item.optString("relPath", "")
                val name = item.optString("name", rel)
                val id = item.optString("id", name)
                val readOnly = item.optBoolean("readOnly", false)
                val deletable = !readOnly && !item.optBoolean("protected", false) && item.optString("scope", "") == "global"
                openFileEditor(
                    title = name,
                    relPath = rel,
                    kind = if (isSkill) "skill" else "rule",
                    itemId = id,
                    readOnly = readOnly,
                    deletable = deletable,
                    returnToDetail = false
                )
            }
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(topRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        topRow.addView(TextView(context).apply {
            text = item.optString("name", "Untitled")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })

        val scope = item.optString("scope", "global")
        topRow.addView(TextView(context).apply {
            text = if (scope == "global") "Global" else scope
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#5F6368"))
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(8))
        })

        val desc = item.optString("description", "").trim()
        if (desc.isNotBlank()) {
            row.addView(TextView(context).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(Color.parseColor("#5F6368"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
        }

        row.addView(TextView(context).apply {
            text = item.optString("relPath", "")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#80868B"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })

        return row
    }

    // ---- Phase 3: Rich Plugin Overview Detail Page (Figures 1–4) ----

    private fun renderPluginOverview(p: JSONObject, isMarketPreview: Boolean = false) {
        detailContainer.removeAllViews()
        val pluginId = p.optString("id", "")
        val displayName = p.optString("name", pluginId)
        val version = p.optString("version", "")
        val isBuiltin = p.optBoolean("builtin", false)
        val manifestPath = p.optString("manifestRelPath", p.optString("pluginJsonRelPath", ""))

        // Top nav row: Back + conditional Edit JSON / Delete
        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        detailContainer.addView(navRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        // Back: close market preview → closeMarketPluginDetail; local → showSubPage(LIST)
        navRow.addView(TextView(context).apply {
            text = "← Back"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#1A73E8"))
            setPadding(dp(2), dp(6), dp(12), dp(6))
            onTapOnly {
                if (isMarketPreview) closeMarketPluginDetail(notifyWeb = true)
                else showSubPage(SubPage.LIST)
            }
        })
        navRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))

        if (!isMarketPreview) {
            if (manifestPath.isNotBlank()) {
                navRow.addView(TextView(context).apply {
                    text = "Edit JSON"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(Color.parseColor("#5F6368"))
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(14))
                    onTapOnly {
                        openFileEditor("plugin.json", manifestPath, "plugin", pluginId, readOnly = false, deletable = false, returnToDetail = true)
                    }
                }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
            }
            if (!isBuiltin && pluginId.isNotBlank()) {
                navRow.addView(TextView(context).apply {
                    text = "Delete"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(Color.parseColor("#C5221F"))
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = pillBg(Color.parseColor("#FCE8E6"), Color.TRANSPARENT, dp(14))
                    onTapOnly { confirmDelete("plugin", pluginId, "", displayName) }
                })
            }
        }

        // Plugin Hero Header (Icon + Name + Enabled badge / Switch)
        val heroRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        detailContainer.addView(heroRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        heroRow.addView(makePluginIconView(displayName, p.optString("logoAssetPath", ""), p.optString("logoUrl", ""), dp(42)))

        val heroTitleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        heroTitleCol.addView(TextView(context).apply {
            text = displayName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        heroRow.addView(heroTitleCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12)
            marginEnd = dp(8)
        })

        if (isMarketPreview) {
            val slug = p.optString("slug", pluginId)
            val isAdded = p.optBoolean("isAdded", false) || isLocallyInstalled(slug, displayName)
            val isAdding = p.optBoolean("isAdding", false) || marketAddInProgress
            val addBtn = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(18), dp(8), dp(18), dp(8))
                onTapOnly {
                    if (marketAddInProgress) return@onTapOnly
                    preAddPluginIds = currentPluginIdsSet()
                    marketAddInProgress = true
                    updateMarketAddButtonState(isAdded = false, isAdding = true)
                    onMarketDetailAddClicked?.invoke()
                }
            }
            marketAddBtn = addBtn
            updateMarketAddButtonState(isAdded = isAdded, isAdding = isAdding)
            heroRow.addView(addBtn)
        } else {
            val statusPill = TextView(context).apply {
                text = if (p.optBoolean("enabled", true)) "✓ Added" else "Disabled"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(if (p.optBoolean("enabled", true)) Color.parseColor("#5F6368") else Color.parseColor("#9AA0A6"))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(14))
            }
            heroRow.addView(statusPill)
        }

        // Description
        val desc = p.optString("description", "").trim()
        if (desc.isNotBlank()) {
            detailContainer.addView(TextView(context).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(Color.parseColor("#5F6368"))
                setLineSpacing(dp(2).toFloat(), 1f)
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            })
        }

        // Suggested Prompts box (Figure 1)
        val prompts = p.optJSONArray("suggestedPrompts")
        if (prompts != null && prompts.length() > 0) {
            val promptCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = pillBg(Color.WHITE, Color.parseColor("#E8EAED"), dp(12))
            }
            for (i in 0 until prompts.length()) {
                val pr = prompts.optString(i, "").trim()
                if (pr.isEmpty()) continue
                val prRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                }
                prRow.addView(TextView(context).apply {
                    text = "✦"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(Color.parseColor("#5F6368"))
                }, LinearLayout.LayoutParams(dp(20), LayoutParams.WRAP_CONTENT))
                prRow.addView(TextView(context).apply {
                    text = pr
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTextColor(palette.text)
                }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                promptCard.addView(prRow)
            }
            detailContainer.addView(promptCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            })
        }

        // ---- Skills / Commands Section (above README) ----
        val skills = p.optJSONArray("skills") ?: JSONArray()
        if (skills.length() > 0) {
            detailContainer.addView(makeCollapsibleSection("Skills", skills.length()) { body ->
                for (i in 0 until skills.length()) {
                    val s = skills.optJSONObject(i) ?: continue
                    val sName = s.optString("name", "")
                    val sDesc = s.optString("description", "")
                    val rel = s.optString("relPath", "")
                    val itemRow = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(8), 0, dp(8))
                        if (rel.isNotBlank()) {
                            onTapOnly {
                                openFileEditor(sName, rel, "skill", sName, readOnly = false, deletable = false, returnToDetail = true)
                            }
                        }
                    }
                    val line = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    line.addView(TextView(context).apply {
                        text = "/$sName"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(palette.text)
                    }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    if (rel.isNotBlank()) {
                        line.addView(TextView(context).apply {
                            text = "Edit ›"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            setTextColor(Color.parseColor("#1A73E8"))
                        })
                    }
                    itemRow.addView(line)
                    if (sDesc.isNotBlank()) {
                        itemRow.addView(TextView(context).apply {
                            text = sDesc
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            setTextColor(Color.parseColor("#5F6368"))
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
                    }
                    body.addView(itemRow)
                }
            })
        }

        // ---- Rules Section (above README) ----
        val rules = p.optJSONArray("rules") ?: JSONArray()
        if (rules.length() > 0) {
            detailContainer.addView(makeCollapsibleSection("Rules", rules.length()) { body ->
                for (i in 0 until rules.length()) {
                    val r = rules.optJSONObject(i) ?: continue
                    val rName = r.optString("name", "")
                    val rDesc = r.optString("description", "")
                    val rel = r.optString("relPath", "")
                    if (rel.isNotBlank()) {
                        body.addView(makeCompactDetailRow(rName, rel, "Edit ›") {
                            openFileEditor(rName, rel, "rule", rName, readOnly = false, deletable = false, returnToDetail = true)
                        })
                    } else {
                        body.addView(makeCompactDetailRow(rName, rDesc, "") {})
                    }
                }
            })
        }

        // ---- UI Plugins Section (above README) ----
        val uiArr = p.optJSONArray("uiPlugins") ?: JSONArray()
        if (uiArr.length() > 0) {
            detailContainer.addView(makeCollapsibleSection("UI plugins", uiArr.length()) { body ->
                for (i in 0 until uiArr.length()) {
                    val u = uiArr.optJSONObject(i) ?: continue
                    val entry = UiPluginEntry(
                        id = u.optString("id", ""),
                        title = u.optString("title", ""),
                        description = u.optString("description", ""),
                        pluginId = pluginId,
                        running = u.optBoolean("running", false),
                        proxyPath = u.optString("proxyPath", ""),
                        logoAssetPath = u.optString("logoAssetPath", ""),
                        logoUrl = u.optString("logoUrl", "")
                    )
                    val label = if (entry.running) "Open ›" else "Offline"
                    body.addView(makeCompactDetailRow(entry.title, entry.description, label) {
                        if (entry.running && entry.proxyPath.isNotBlank()) {
                            onOpenUiPlugin?.invoke(entry)
                        } else {
                            Toast.makeText(context, "${entry.title} sidecar is not running on PC", Toast.LENGTH_SHORT).show()
                        }
                    })
                }
            })
        }

        // ---- MCP Servers Section (above README) ----
        val mcpArr = p.optJSONArray("mcpServers") ?: JSONArray()
        val mcpPath = p.optString("mcpRelPath", "")
        val hooksPath = p.optString("hooksRelPath", "")
        if (mcpArr.length() > 0 || mcpPath.isNotBlank()) {
            detailContainer.addView(makeCollapsibleSection("MCP", mcpArr.length().coerceAtLeast(1)) { body ->
                for (i in 0 until mcpArr.length()) {
                    val ms = mcpArr.optJSONObject(i) ?: continue
                    val sName = ms.optString("name", "mcp")
                    val connected = ms.optBoolean("connected", false)
                    val tools = ms.optJSONArray("tools") ?: JSONArray()
                    val tCount = ms.optInt("toolCount", tools.length())

                    val serverWrap = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                    val chipsWrap = WrapChipLayout(context).apply {
                        visibility = View.GONE
                        setPadding(0, dp(6), 0, dp(6))
                    }
                    for (t in 0 until tools.length()) {
                        val toolName = tools.optString(t, "")
                        if (toolName.isBlank()) continue
                        chipsWrap.addView(TextView(context).apply {
                            text = toolName
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            typeface = Typeface.MONOSPACE
                            setTextColor(palette.text)
                            setPadding(dp(10), dp(5), dp(10), dp(5))
                            background = pillBg(Color.WHITE, Color.parseColor("#E0E0E0"), dp(16))
                        })
                    }

                    val arrowView = TextView(context).apply {
                        text = "›"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextColor(Color.parseColor("#5F6368"))
                    }
                    val sRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(8), 0, dp(8))
                        onTapOnly {
                            if (tools.length() > 0) {
                                val nextVis = chipsWrap.visibility != View.VISIBLE
                                chipsWrap.visibility = if (nextVis) View.VISIBLE else View.GONE
                                arrowView.text = if (nextVis) "⌄" else "›"
                            }
                        }
                    }
                    sRow.addView(TextView(context).apply {
                        text = sName
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(palette.text)
                    })
                    sRow.addView(TextView(context).apply {
                        text = " ● "
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        setTextColor(if (connected) Color.parseColor("#1E8E3E") else Color.parseColor("#9AA0A6"))
                    })
                    sRow.addView(arrowView, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(4)
                        marginEnd = dp(4)
                    })
                    sRow.addView(TextView(context).apply {
                        text = "$tCount tools enabled"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.parseColor("#5F6368"))
                    })
                    serverWrap.addView(sRow)
                    serverWrap.addView(chipsWrap)
                    body.addView(serverWrap)
                }

                if (mcpPath.isNotBlank()) {
                    body.addView(makeCompactDetailRow("mcp_config.json", mcpPath, "View ›") {
                        openFileEditor("mcp_config.json", mcpPath, "config", "", readOnly = true, deletable = false, returnToDetail = true)
                    })
                }
                if (hooksPath.isNotBlank()) {
                    body.addView(makeCompactDetailRow("hooks.json", hooksPath, "View ›") {
                        openFileEditor("hooks.json", hooksPath, "config", "", readOnly = true, deletable = false, returnToDetail = true)
                    })
                }
            })
        } else if (hooksPath.isNotBlank()) {
            detailContainer.addView(makeCollapsibleSection("Hooks", 1) { body ->
                body.addView(makeCompactDetailRow("hooks.json", hooksPath, "View ›") {
                    openFileEditor("hooks.json", hooksPath, "config", "", readOnly = true, deletable = false, returnToDetail = true)
                })
            })
        }

        // ---- Context Usage Meter (above README) ----
        val cu = p.optJSONObject("contextUsage")
        if (cu != null) {
            detailContainer.addView(makeContextUsageBlock(cu))
        }

        // ---- README Overview Section (below Skills/Rules/UI/MCP/Context) ----
        val readmeRel = p.optString("readmeRelPath", "").trim()
        val readmeHtml = p.optString("readmeHtml", "").trim()
        val isLoadingMarket = isMarketPreview && p.optBoolean("loading", false)
        if (readmeRel.isNotBlank() || readmeHtml.isNotBlank() || isLoadingMarket) {
            detailContainer.addView(makeHairlineDivider(marginTopDp = 16, marginBottomDp = 12))
            detailContainer.addView(TextView(context).apply {
                text = "README"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.text)
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            val readmeBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            detailContainer.addView(readmeBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            })

            if (readmeRel.isNotBlank()) {
                val variants = p.optJSONArray("readmeVariants")
                if (variants != null && variants.length() > 1) {
                    val varRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    readmeBox.addView(varRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    })
                    for (i in 0 until variants.length()) {
                        val vObj = variants.optJSONObject(i) ?: continue
                        val vName = vObj.optString("name", "README.md")
                        val vRel = vObj.optString("relPath", "")
                        varRow.addView(makeCategoryChip(vName, i == 0) {
                            loadReadmeIntoBox(readmeBox, vRel, pluginId)
                        })
                    }
                }
                loadReadmeIntoBox(readmeBox, readmeRel, pluginId)
            } else if (readmeHtml.isNotBlank()) {
                val wrapped = wrapHtmlForDetailWebView(readmeHtml)
                val wv = WebView(context).apply {
                    setBackgroundColor(Color.WHITE)
                    isVerticalScrollBarEnabled = false
                    settings.javaScriptEnabled = false
                    settings.loadsImagesAutomatically = true
                    settings.blockNetworkImage = false
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    loadDataWithBaseURL("https://antigravity.google.com/", wrapped, "text/html", "utf-8", null)
                }
                readmeBox.addView(wv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            } else {
                readmeBox.addView(TextView(context).apply {
                    text = "Loading overview..."
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(Color.parseColor("#80868B"))
                    setPadding(0, dp(6), 0, dp(12))
                })
            }
        }

        // ---- Footer Version (Figure 2) ----
        detailContainer.addView(makeHairlineDivider(marginTopDp = 16, marginBottomDp = 12))
        if (version.isNotBlank()) {
            detailContainer.addView(TextView(context).apply {
                text = "Version"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#5F6368"))
            })
            detailContainer.addView(TextView(context).apply {
                text = version
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.text)
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(12)
            })
        }
    }

    private fun loadReadmeIntoBox(box: LinearLayout, relPath: String, pluginId: String) {
        val existingWv = box.findViewWithTag<View>("readme_content")
        if (existingWv != null) box.removeView(existingWv)

        val placeholder = TextView(context).apply {
            tag = "readme_content"
            text = "Loading overview..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#80868B"))
            setPadding(0, dp(8), 0, dp(8))
        }
        box.addView(placeholder)

        BridgeClient.requestPluginFile(context, relPath) { raw ->
            uiHandler.post {
                val md = runCatching { JSONObject(raw ?: "").optString("content", "") }.getOrDefault("")
                val cur = box.findViewWithTag<View>("readme_content")
                if (cur != null) box.removeView(cur)
                if (md.isBlank()) return@post

                val bridgeOrigin = BridgeClient.activeBridgeBaseUrl(context).ifBlank { null }
                val html = buildReadmeHtml(md, pluginId)
                val wv = WebView(context).apply {
                    tag = "readme_content"
                    setBackgroundColor(Color.WHITE)
                    isVerticalScrollBarEnabled = false
                    settings.javaScriptEnabled = false
                    settings.loadsImagesAutomatically = true
                    settings.blockNetworkImage = false
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    loadDataWithBaseURL(bridgeOrigin, html, "text/html", "utf-8", null)
                }
                box.addView(wv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
        }
    }

    private fun buildReadmeHtml(markdown: String, pluginId: String): String {
        // Strip unsafe script/iframe/event attributes while preserving benign Markdown layout HTML (<div>, <img>, <table>, <p>, <br>)
        var sanitized = markdown
            .replace(Regex("(?is)<script[^>]*>.*?</script>"), "")
            .replace(Regex("(?is)<iframe[^>]*>.*?</iframe>"), "")
            .replace(Regex("(?i)\\son[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)"), "")

        // Resolve relative image src="assets/..." or ![alt](assets/...) via BridgeClient (no double-encoding!)
        fun resolveImg(rawSrc: String): String {
            val s = rawSrc.trim()
            if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("data:")) return s
            val clean = s.removePrefix("./").removePrefix("/")
            return BridgeClient.buildAuthenticatedUrl(
                context,
                "/plugins/asset",
                mapOf("relPath" to "config/plugins/$pluginId/$clean")
            ) ?: s
        }

        sanitized = sanitized.replace(Regex("!\\[([^\\]]*)\\]\\(([^)]+)\\)")) { m ->
            val alt = m.groupValues[1].replace("\"", "&quot;")
            val src = resolveImg(m.groupValues[2].substringBefore(" "))
            "<img src=\"$src\" alt=\"$alt\" onerror=\"this.style.display='none'\"/>"
        }
        sanitized = sanitized.replace(Regex("(?i)<img([^>]*?)src=[\"']([^\"']+)[\"']([^>]*)>")) { m ->
            val resolved = resolveImg(m.groupValues[2])
            val tail = m.groupValues[3]
            val errAttr = if (tail.contains("onerror", ignoreCase = true)) "" else " onerror=\"this.style.display='none'\""
            "<img${m.groupValues[1]}src=\"$resolved\"$errAttr$tail>"
        }

        val lines = sanitized.lines()
        val sb = StringBuilder()
        var inCode = false
        var inTable = false
        var inList = false

        fun closeList() {
            if (inList) { sb.append("</ul>"); inList = false }
        }
        fun closeTable() {
            if (inTable) { sb.append("</tbody></table>"); inTable = false }
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trimEnd()
            val trimmed = line.trim()
            if (trimmed.startsWith("```")) {
                closeList(); closeTable()
                if (!inCode) {
                    sb.append("<pre><code>")
                    inCode = true
                } else {
                    sb.append("</code></pre>")
                    inCode = false
                }
                i++
                continue
            }
            if (inCode) {
                sb.append(line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("\n")
                i++
                continue
            }

            // Markdown table detection
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.count { it == '|' } >= 2) {
                closeList()
                val nextLine = if (i + 1 < lines.size) lines[i + 1].trim() else ""
                val isHeaderSep = nextLine.startsWith("|") && nextLine.contains("---")
                val cells = trimmed.trim('|').split("|").map { inlineMd(it.trim()) }
                if (!inTable && isHeaderSep) {
                    sb.append("<table><thead><tr>")
                    cells.forEach { sb.append("<th>").append(it).append("</th>") }
                    sb.append("</tr></thead><tbody>")
                    inTable = true
                    i += 2
                    continue
                } else if (inTable) {
                    sb.append("<tr>")
                    cells.forEach { sb.append("<td>").append(it).append("</td>") }
                    sb.append("</tr>")
                    i++
                    continue
                }
            } else {
                closeTable()
            }

            // Pass through block HTML tags cleanly
            if (trimmed.startsWith("<") && (trimmed.startsWith("<div") || trimmed.startsWith("</div") ||
                    trimmed.startsWith("<p") || trimmed.startsWith("</p") ||
                    trimmed.startsWith("<table") || trimmed.startsWith("</table") ||
                    trimmed.startsWith("<tr") || trimmed.startsWith("</tr") ||
                    trimmed.startsWith("<td") || trimmed.startsWith("</td") ||
                    trimmed.startsWith("<th") || trimmed.startsWith("</th") ||
                    trimmed.startsWith("<img") || trimmed.startsWith("<br") ||
                    trimmed.startsWith("<h") || trimmed.startsWith("</h") ||
                    trimmed.startsWith("<details") || trimmed.startsWith("</details") ||
                    trimmed.startsWith("<summary") || trimmed.startsWith("</summary"))) {
                closeList()
                sb.append(inlineMd(trimmed)).append("\n")
                i++
                continue
            }

            when {
                trimmed.startsWith("#### ") -> { closeList(); sb.append("<h4>").append(inlineMd(trimmed.drop(5))).append("</h4>") }
                trimmed.startsWith("### ") -> { closeList(); sb.append("<h3>").append(inlineMd(trimmed.drop(4))).append("</h3>") }
                trimmed.startsWith("## ") -> { closeList(); sb.append("<h2>").append(inlineMd(trimmed.drop(3))).append("</h2>") }
                trimmed.startsWith("# ") -> { closeList(); sb.append("<h1>").append(inlineMd(trimmed.drop(2))).append("</h1>") }
                trimmed.startsWith("> ") -> { closeList(); sb.append("<blockquote>").append(inlineMd(trimmed.drop(2))).append("</blockquote>") }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    if (!inList) { sb.append("<ul>"); inList = true }
                    sb.append("<li>").append(inlineMd(trimmed.drop(2))).append("</li>")
                }
                Regex("^\\d+\\.\\s+").containsMatchIn(trimmed) -> {
                    if (!inList) { sb.append("<ul>"); inList = true }
                    sb.append("<li>").append(inlineMd(trimmed.replaceFirst(Regex("^\\d+\\.\\s+"), ""))).append("</li>")
                }
                trimmed == "---" || trimmed == "***" -> { closeList(); sb.append("<hr/>") }
                trimmed.isEmpty() -> { closeList(); sb.append("<div style='height:4px'></div>") }
                else -> { closeList(); sb.append("<p>").append(inlineMd(trimmed)).append("</p>") }
            }
            i++
        }
        closeList(); closeTable()
        if (inCode) sb.append("</code></pre>")
        return """
            <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><style>
            body{font-family:-apple-system,Roboto,sans-serif;font-size:13.5px;line-height:1.58;color:#202124;margin:0;padding:0;background:#fff;word-wrap:break-word;}
            h1{font-size:18px;font-weight:600;margin:12px 0 6px;}
            h2{font-size:16px;font-weight:600;margin:12px 0 6px;padding-bottom:4px;border-bottom:1px solid #F0F0F0;}
            h3{font-size:14.5px;font-weight:600;margin:10px 0 4px;}
            h4{font-size:13.5px;font-weight:600;margin:8px 0 4px;}
            p{margin:5px 0;}
            ul{margin:4px 0;padding-left:18px;}
            li{margin:3px 0;}
            blockquote{margin:8px 0;padding:4px 10px;border-left:3px solid #E0E0E0;color:#5F6368;background:#FAFAFA;border-radius:0 6px 6px 0;}
            code{font-family:monospace;background:#F1F3F4;padding:1px 5px;border-radius:4px;font-size:12px;}
            pre{background:#F8F9FA;padding:10px;border-radius:8px;overflow-x:auto;border:1px solid #EFEFEF;}
            pre code{background:none;padding:0;}
            hr{border:none;border-top:1px solid #F0F0F0;margin:12px 0;}
            a{color:#1A73E8;text-decoration:none;}
            img{max-width:100%;height:auto;border-radius:8px;margin:4px 0;}
            table{width:100%;border-collapse:collapse;margin:8px 0;font-size:12.5px;display:block;overflow-x:auto;}
            th,td{border:1px solid #EAECEF;padding:6px 8px;text-align:left;vertical-align:top;}
            th{background:#F8F9FA;font-weight:600;}
            </style></head><body>${sb}</body></html>
        """.trimIndent()
    }

    private fun inlineMd(s: String): String {
        return s
            .replace(Regex("\\*\\*(.+?)\\*\\*"), "<strong>$1</strong>")
            .replace(Regex("~~(.+?)~~"), "<del>$1</del>")
            .replace(Regex("`([^`]+)`"), "<code>$1</code>")
            .replace(Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)"), "<a href=\"$2\">$1</a>")
    }

    private fun makeContextUsageBlock(cu: JSONObject): View {
        val totalTokens = cu.optInt("tokens", 0)
        val budget = cu.optInt("budget", 20000).coerceAtLeast(1)
        val pct = cu.optDouble("percent", (totalTokens * 100.0) / budget)
        val skillsTok = cu.optInt("skillsTokens", 0)
        val rulesTok = cu.optInt("rulesTokens", 0)
        val mcpTok = cu.optInt("mcpTokens", 0)
        val breakdown = cu.optJSONArray("breakdown") ?: JSONArray()

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        }

        // Title: Context usage (62 tokens)
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(context).apply {
            text = "Context usage "
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
        })
        titleRow.addView(TextView(context).apply {
            text = "(%,d tokens)".format(totalTokens)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#5F6368"))
        })
        box.addView(titleRow)

        // Customizations   62 / 20,000 tokens (0.3%)
        val subRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        subRow.addView(TextView(context).apply {
            text = "Customizations"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#5F6368"))
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(TextView(context).apply {
            text = "%,d / %,d tokens (%.1f%%)".format(totalTokens, budget, pct)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#5F6368"))
        })
        box.addView(subRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(6)
        })

        // Segmented progress bar
        val bar = ContextBarView(context, skillsTok, rulesTok, mcpTok, budget)
        box.addView(bar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(7)).apply {
            bottomMargin = dp(10)
        })

        // Legend + Show breakdown toggle
        val breakdownCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(2))
        }
        for (i in 0 until breakdown.length()) {
            val b = breakdown.optJSONObject(i) ?: continue
            val bRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(3), 0, dp(3))
            }
            bRow.addView(TextView(context).apply {
                text = "${b.optString("kind")} · ${b.optString("name")}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#5F6368"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            bRow.addView(TextView(context).apply {
                text = "%,d tokens".format(b.optInt("tokens", 0))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#80868B"))
            })
            breakdownCol.addView(bRow)
        }

        val legendRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dotParts = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (skillsTok > 0) dotParts.addView(makeLegendItem("#1A73E8", "Skills (%,d)".format(skillsTok)))
        if (rulesTok > 0) dotParts.addView(makeLegendItem("#8E24AA", "Rules (%,d)".format(rulesTok)))
        if (mcpTok > 0) dotParts.addView(makeLegendItem("#1E8E3E", "MCP (%,d)".format(mcpTok)))
        if (totalTokens == 0) dotParts.addView(makeLegendItem("#9AA0A6", "0 tokens"))
        legendRow.addView(dotParts, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        if (breakdown.length() > 0) {
            val toggleTv = TextView(context).apply {
                text = "Show ${breakdown.length()} breakdown"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(Color.parseColor("#1A73E8"))
                onTapOnly {
                    val show = breakdownCol.visibility != View.VISIBLE
                    breakdownCol.visibility = if (show) View.VISIBLE else View.GONE
                    text = if (show) "Hide breakdown" else "Show ${breakdown.length()} breakdown"
                }
            }
            legendRow.addView(toggleTv)
        }
        box.addView(legendRow)
        box.addView(breakdownCol)
        return box
    }

    private fun makeLegendItem(hexColor: String, label: String): View {
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        }
        wrap.addView(TextView(context).apply {
            text = "● "
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor(hexColor))
        })
        wrap.addView(TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#5F6368"))
        })
        return wrap
    }

    private fun makeCollapsibleSection(title: String, count: Int, populate: (LinearLayout) -> Unit): View {
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        populate(body)

        val chevron = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_down_obtuse)
            setColorFilter(Color.parseColor("#5F6368"))
            rotation = 180f
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(6) }
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(6))
            onTapOnly {
                val show = body.visibility != View.VISIBLE
                body.visibility = if (show) View.VISIBLE else View.GONE
                chevron.animate().rotation(if (show) 180f else 0f).setDuration(140).start()
            }
        }
        header.addView(TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
        })
        header.addView(TextView(context).apply {
            text = count.toString()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#5F6368"))
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(1), dp(7), dp(1))
            background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(10))
        }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        header.addView(chevron)

        wrap.addView(header)
        wrap.addView(body)
        return wrap
    }

    private fun makeCompactDetailRow(title: String, subtitle: String, actionText: String, onTap: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
            onTapOnly(onTap)
        }
        val left = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
        })
        if (subtitle.isNotBlank()) {
            left.addView(TextView(context).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#5F6368"))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        row.addView(left, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row.addView(TextView(context).apply {
            text = actionText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(if (actionText == "Offline") Color.parseColor("#9AA0A6") else Color.parseColor("#1A73E8"))
        })
        return row
    }

    private fun makePluginIconView(displayName: String, logoAssetPath: String, logoUrl: String, sizePx: Int): View {
        val initial = displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "P"
        val colors = intArrayOf(
            Color.parseColor("#5C7C66"),
            Color.parseColor("#4A6FA5"),
            Color.parseColor("#6E5C8A"),
            Color.parseColor("#8A6B52"),
            Color.parseColor("#487A82")
        )
        val bgColor = colors[kotlin.math.abs(displayName.hashCode()) % colors.size]
        val resolvedUrl = when {
            logoAssetPath.isNotBlank() -> BridgeClient.buildAuthenticatedUrl(context, "/plugins/asset", mapOf("relPath" to logoAssetPath))
            logoUrl.isNotBlank() -> logoUrl
            else -> null
        }
        if (resolvedUrl != null) {
            val frame = FrameLayout(context).apply {
                background = pillBg(Color.parseColor("#F1F3F4"), Color.TRANSPARENT, dp(10))
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            }
            val bridgeOrigin = BridgeClient.activeBridgeBaseUrl(context).ifBlank { null }
            val wv = WebView(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = false
                isFocusable = false
                settings.javaScriptEnabled = false
                settings.loadsImagesAutomatically = true
                settings.blockNetworkImage = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                val html = "<html><body style='margin:0;padding:4px;display:flex;align-items:center;justify-content:center;background:transparent'><img src='$resolvedUrl' style='width:100%;height:100%;object-fit:contain;border-radius:6px'/></body></html>"
                loadDataWithBaseURL(bridgeOrigin, html, "text/html", "utf-8", null)
            }
            frame.addView(wv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            return frame
        }
        return TextView(context).apply {
            text = initial
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = pillBg(bgColor, Color.TRANSPARENT, dp(10))
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }
    }

    // ---- File Editor Page ----

    private fun openFileEditor(
        title: String,
        relPath: String,
        kind: String,
        itemId: String,
        readOnly: Boolean,
        deletable: Boolean,
        returnToDetail: Boolean
    ) {
        editorTitle = title
        editorRelPath = relPath
        editorKind = kind
        editorItemId = itemId
        editorReadOnly = readOnly
        editorDeletable = deletable
        editorReturnToDetail = returnToDetail

        renderEditorUi(content = "Loading...", isLoading = true)
        showSubPage(SubPage.EDITOR)

        BridgeClient.requestPluginFile(context, relPath) { raw ->
            uiHandler.post {
                if (raw.isNullOrBlank()) {
                    renderEditorUi(content = "Failed to load file from PC Bridge.", isLoading = false, forceReadOnly = true)
                    return@post
                }
                try {
                    val obj = JSONObject(raw)
                    if (obj.optBoolean("ok", false)) {
                        val text = obj.optString("content", "")
                        val ro = readOnly || obj.optBoolean("readOnly", false)
                        renderEditorUi(content = text, isLoading = false, forceReadOnly = ro)
                    } else {
                        renderEditorUi(content = obj.optString("error", "Error reading file"), isLoading = false, forceReadOnly = true)
                    }
                } catch (e: Exception) {
                    renderEditorUi(content = "Invalid response from PC Bridge.", isLoading = false, forceReadOnly = true)
                }
            }
        }
    }

    private fun renderEditorUi(content: String, isLoading: Boolean, forceReadOnly: Boolean = editorReadOnly) {
        editorCol.removeAllViews()

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        editorCol.addView(bar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        bar.addView(TextView(context).apply {
            text = "← Back"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#1A73E8"))
            setPadding(dp(2), dp(6), dp(12), dp(6))
            onTapOnly { back() }
        })

        bar.addView(TextView(context).apply {
            text = editorTitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        if (editorDeletable && !isLoading) {
            bar.addView(TextView(context).apply {
                text = "Delete"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.parseColor("#C5221F"))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                onTapOnly { confirmDelete(editorKind, editorItemId, editorRelPath, editorTitle) }
            })
        }

        val editBox = EditText(context).apply {
            setText(content)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setTextColor(palette.text)
            gravity = Gravity.TOP or Gravity.START
            isEnabled = !isLoading && !forceReadOnly
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = pillBg(Color.parseColor("#F8F9FA"), Color.parseColor("#E8EAED"), dp(12))
        }

        if (!forceReadOnly && !isLoading) {
            bar.addView(TextView(context).apply {
                text = "Save"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.parseColor("#1A73E8"))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = pillBg(Color.parseColor("#E8F0FE"), Color.TRANSPARENT, dp(16))
                onTapOnly {
                    val newText = editBox.text?.toString().orEmpty()
                    BridgeClient.savePluginFile(context, editorRelPath, newText) { raw ->
                        uiHandler.post {
                            val obj = runCatching { JSONObject(raw ?: "") }.getOrNull()
                            if (obj?.optBoolean("ok", false) == true) {
                                Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
                                refreshInventory(showSpinner = false)
                            } else {
                                Toast.makeText(context, obj?.optString("error", "Save failed") ?: "Save failed", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
        }

        editorCol.addView(TextView(context).apply {
            text = if (forceReadOnly) "$editorRelPath  (Read-only)" else editorRelPath
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#80868B"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            isFillViewport = true
        }
        scroll.addView(editBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        editorCol.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
            bottomMargin = bottomContentInsetPx + dp(72)
        })
    }

    // ---- Create New Page ----

    private fun openCreatePage() {
        createContainer.removeAllViews()
        var selectedKind = when (category) {
            Category.PLUGINS -> "plugin"
            Category.SKILLS -> "skill"
            Category.RULES -> "rule"
        }

        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        createContainer.addView(navRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
        navRow.addView(TextView(context).apply {
            text = "← Cancel"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#1A73E8"))
            setPadding(dp(2), dp(6), dp(12), dp(6))
            onTapOnly { showSubPage(SubPage.LIST) }
        })
        navRow.addView(TextView(context).apply {
            text = "Create New"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.text)
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val kindRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        createContainer.addView(kindRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        val nameInput = EditText(context).apply {
            hint = "Name (e.g. my-custom-skill)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.text)
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillBg(Color.parseColor("#F8F9FA"), Color.parseColor("#E8EAED"), dp(12))
        }
        val descInput = EditText(context).apply {
            hint = "Short description (optional)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.text)
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillBg(Color.parseColor("#F8F9FA"), Color.parseColor("#E8EAED"), dp(12))
        }
        val contentInput = EditText(context).apply {
            hint = "Instructions / Markdown content..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setTextColor(palette.text)
            gravity = Gravity.TOP or Gravity.START
            minLines = 8
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = pillBg(Color.parseColor("#F8F9FA"), Color.parseColor("#E8EAED"), dp(12))
        }

        fun rebuildKindChips() {
            kindRow.removeAllViews()
            listOf("skill" to "Skill", "rule" to "Rule", "plugin" to "Plugin").forEach { (k, label) ->
                kindRow.addView(makeCategoryChip(label, selectedKind == k) {
                    selectedKind = k
                    rebuildKindChips()
                })
            }
        }
        rebuildKindChips()

        createContainer.addView(makeFieldLabel("Name"))
        createContainer.addView(nameInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        createContainer.addView(makeFieldLabel("Description"))
        createContainer.addView(descInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        createContainer.addView(makeFieldLabel("Content"))
        createContainer.addView(contentInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })

        val createBtn = TextView(context).apply {
            text = "Create"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#1A73E8"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = pillBg(Color.parseColor("#E8F0FE"), Color.TRANSPARENT, dp(14))
            onTapOnly {
                val nm = nameInput.text?.toString()?.trim().orEmpty()
                if (nm.isEmpty()) {
                    Toast.makeText(context, "Please enter a name", Toast.LENGTH_SHORT).show()
                    return@onTapOnly
                }
                BridgeClient.createPluginItem(
                    context,
                    kind = selectedKind,
                    name = nm,
                    description = descInput.text?.toString()?.trim().orEmpty(),
                    content = contentInput.text?.toString().orEmpty()
                ) { raw ->
                    uiHandler.post {
                        val obj = runCatching { JSONObject(raw ?: "") }.getOrNull()
                        if (obj?.optBoolean("ok", false) == true) {
                            Toast.makeText(context, "Created $nm", Toast.LENGTH_SHORT).show()
                            category = when (selectedKind) {
                                "plugin" -> Category.PLUGINS
                                "rule" -> Category.RULES
                                else -> Category.SKILLS
                            }
                            showSubPage(SubPage.LIST)
                            refreshInventory(showSpinner = true)
                        } else {
                            Toast.makeText(context, obj?.optString("error", "Create failed") ?: "Create failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        createContainer.addView(createBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        showSubPage(SubPage.CREATE)
    }

    // ---- Delete Confirmation ----

    private fun confirmDelete(kind: String, id: String, relPath: String, displayName: String) {
        AlertDialog.Builder(context)
            .setTitle("Delete $displayName?")
            .setMessage("This will permanently remove the local $kind from your PC.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                BridgeClient.deletePluginItem(context, kind, id, relPath) { raw ->
                    uiHandler.post {
                        val obj = runCatching { JSONObject(raw ?: "") }.getOrNull()
                        if (obj?.optBoolean("ok", false) == true) {
                            Toast.makeText(context, "Deleted $displayName", Toast.LENGTH_SHORT).show()
                            showSubPage(SubPage.LIST)
                            refreshInventory(showSpinner = true)
                        } else {
                            Toast.makeText(context, obj?.optString("error", "Delete failed") ?: "Delete failed", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    // ---- UI Helpers ----

    private fun findPluginById(id: String): JSONObject? {
        if (id.isBlank()) return null
        val arr = inventoryJson?.optJSONArray("plugins") ?: return null
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            if (p.optString("id") == id) return p
        }
        return null
    }

    private fun makeCategoryChip(label: String, selected: Boolean, onTap: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (selected) Color.parseColor("#1A73E8") else Color.parseColor("#5F6368"))
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = pillBg(
                if (selected) Color.parseColor("#E8F0FE") else Color.parseColor("#F1F3F4"),
                Color.TRANSPARENT,
                dp(15)
            )
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
            onTapOnly(onTap)
        }
    }

    private fun makeFieldLabel(title: String): TextView {
        return TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#5F6368"))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                bottomMargin = dp(4)
            }
        }
    }

    private fun makeHairlineDivider(marginTopDp: Int = 0, marginBottomDp: Int = 0): View {
        return View(context).apply {
            setBackgroundColor(Color.parseColor("#F0F0F0"))
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(marginTopDp)
                bottomMargin = dp(marginBottomDp)
            }
        }
    }

    private fun makeNoticeCard(title: String, body: String, actionLabel: String, onAction: () -> Unit): View {
        val wrap = FrameLayout(context).apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = pillBg(Color.parseColor("#FEF7E0"), Color.TRANSPARENT, dp(12))
        }
        card.addView(TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#B06000"))
        })
        card.addView(TextView(context).apply {
            text = body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#5F6368"))
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(8)
        })
        card.addView(TextView(context).apply {
            text = actionLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.parseColor("#B06000"))
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = pillBg(Color.WHITE, Color.TRANSPARENT, dp(14))
            onTapOnly(onAction)
        }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        wrap.addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return wrap
    }

    private fun makeEmptyText(msg: String): TextView {
        return TextView(context).apply {
            text = msg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#80868B"))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(36), dp(16), dp(36))
        }
    }

    private fun applyPalette() {
        if (primaryTab == PrimaryTab.INSTALLED) {
            setBackgroundColor(Color.WHITE)
        }
        headerBox.setBackgroundColor(Color.WHITE)
        updatePrimaryTabStyles()
    }

    private fun pillBg(fillColor: Int, strokeColor: Int, radiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    /** Tap-only listener: ignores long presses (> 350ms) and drags. */
    private fun View.onTapOnly(action: () -> Unit) {
        isLongClickable = false
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var moved = false
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downTime = ev.eventTime
                    moved = false
                    v.alpha = 0.72f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(ev.x - downX) > touchSlop || kotlin.math.abs(ev.y - downY) > touchSlop) {
                        moved = true
                        v.alpha = 1f
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    val dt = ev.eventTime - downTime
                    if (!moved && dt in 0..350) {
                        v.performClick()
                        action()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1f
                    true
                }
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    // ---- Custom Compact Views ----

    /** Monochrome linear cloud / desktop monitor icon for the top-left device switcher dropdown. */
    private class DeviceDropdownIconView(
        context: Context,
        private val isCloud: Boolean,
        private val online: Boolean
    ) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#5F6368")
            style = Paint.Style.STROKE
            strokeWidth = d * 1.45f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (online) Color.parseColor("#1E8E3E") else Color.parseColor("#9AA0A6")
        }
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (isCloud) {
                // Clean linear cloud outline
                val p = android.graphics.Path().apply {
                    moveTo(w * 0.28f, h * 0.72f)
                    lineTo(w * 0.74f, h * 0.72f)
                    cubicTo(w * 0.88f, h * 0.72f, w * 0.90f, h * 0.48f, w * 0.74f, h * 0.46f)
                    cubicTo(w * 0.72f, h * 0.24f, w * 0.42f, h * 0.20f, w * 0.36f, h * 0.40f)
                    cubicTo(w * 0.16f, h * 0.40f, w * 0.12f, h * 0.72f, w * 0.28f, h * 0.72f)
                    close()
                }
                canvas.drawPath(p, strokePaint)
            } else {
                // Clean linear monitor + stand
                val screen = RectF(w * 0.12f, h * 0.16f, w * 0.88f, h * 0.66f)
                canvas.drawRoundRect(screen, d * 2f, d * 2f, strokePaint)
                canvas.drawLine(w * 0.50f, h * 0.66f, w * 0.50f, h * 0.82f, strokePaint)
                canvas.drawLine(w * 0.32f, h * 0.82f, w * 0.68f, h * 0.82f, strokePaint)
                canvas.drawCircle(w * 0.84f, h * 0.22f, d * 2.2f, dotPaint)
            }
        }
    }

    /** PC-style monochrome linear icon for UI Plugin rows (Powertools sliders, Switcher users, Swarm nodes, etc.). */
    private class UiPluginLinearIconView(context: Context, title: String) : View(context) {
        private val kind = title.lowercase()
        private val d = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#3C4043")
            style = Paint.Style.STROKE
            strokeWidth = d * 1.55f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            when {
                kind.contains("powertool") -> {
                    // Horizontal sliders icon (matches PC Powertools sidebar icon)
                    val y1 = h * 0.25f; val y2 = h * 0.52f; val y3 = h * 0.78f
                    canvas.drawLine(w * 0.14f, y1, w * 0.86f, y1, paint)
                    canvas.drawLine(w * 0.14f, y2, w * 0.86f, y2, paint)
                    canvas.drawLine(w * 0.14f, y3, w * 0.86f, y3, paint)
                    val r = w * 0.09f
                    paint.style = Paint.Style.FILL; paint.color = Color.WHITE
                    canvas.drawCircle(w * 0.36f, y1, r, paint)
                    canvas.drawCircle(w * 0.66f, y2, r, paint)
                    canvas.drawCircle(w * 0.42f, y3, r, paint)
                    paint.style = Paint.Style.STROKE; paint.color = Color.parseColor("#3C4043")
                    canvas.drawCircle(w * 0.36f, y1, r, paint)
                    canvas.drawCircle(w * 0.66f, y2, r, paint)
                    canvas.drawCircle(w * 0.42f, y3, r, paint)
                }
                kind.contains("account") || kind.contains("switch") -> {
                    // Linear user-circle + switch arrows
                    canvas.drawCircle(w * 0.45f, h * 0.34f, w * 0.16f, paint)
                    val arc = RectF(w * 0.18f, h * 0.56f, w * 0.72f, h * 0.94f)
                    canvas.drawArc(arc, 190f, 160f, false, paint)
                    canvas.drawLine(w * 0.72f, h * 0.35f, w * 0.90f, h * 0.35f, paint)
                    canvas.drawLine(w * 0.82f, h * 0.25f, w * 0.90f, h * 0.35f, paint)
                    canvas.drawLine(w * 0.82f, h * 0.45f, w * 0.90f, h * 0.35f, paint)
                }
                kind.contains("swarm") -> {
                    // Linear connected nodes
                    val r = w * 0.10f
                    canvas.drawLine(w * 0.30f, h * 0.32f, w * 0.70f, h * 0.32f, paint)
                    canvas.drawLine(w * 0.30f, h * 0.32f, w * 0.50f, h * 0.72f, paint)
                    canvas.drawLine(w * 0.70f, h * 0.32f, w * 0.50f, h * 0.72f, paint)
                    canvas.drawCircle(w * 0.28f, h * 0.30f, r, paint)
                    canvas.drawCircle(w * 0.72f, h * 0.30f, r, paint)
                    canvas.drawCircle(w * 0.50f, h * 0.74f, r, paint)
                }
                else -> {
                    // Linear app-window/panel icon
                    val rect = RectF(w * 0.14f, h * 0.16f, w * 0.86f, h * 0.84f)
                    canvas.drawRoundRect(rect, d * 3f, d * 3f, paint)
                    canvas.drawLine(w * 0.14f, h * 0.38f, w * 0.86f, h * 0.38f, paint)
                    canvas.drawLine(w * 0.40f, h * 0.38f, w * 0.40f, h * 0.84f, paint)
                }
            }
        }
    }

    /** Magnifying glass icon matching ConversationsView search bar. */
    private class SearchGlassIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#80868B")
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 1.6f
            strokeCap = Paint.Cap.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = w * 0.32f
            val cx = w * 0.42f
            val cy = h * 0.42f
            canvas.drawCircle(cx, cy, r, paint)
            canvas.drawLine(cx + r * 0.72f, cy + r * 0.72f, w * 0.88f, h * 0.88f, paint)
        }
    }

    /** Soft, compact Material-3-inspired toggle switch (~20% smaller, muted calm blue). */
    private class SoftSwitchView(context: Context) : View(context) {
        var isChecked: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }
        var onCheckedChanged: ((Boolean) -> Unit)? = null

        private val d = context.resources.displayMetrics.density
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var downX = 0f
        private var downY = 0f
        private var downTime = 0L

        fun setCheckedSilently(checked: Boolean) {
            isChecked = checked
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y; downTime = ev.eventTime
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val slop = ViewConfiguration.get(context).scaledTouchSlop
                    val moved = kotlin.math.abs(ev.x - downX) > slop || kotlin.math.abs(ev.y - downY) > slop
                    if (!moved && (ev.eventTime - downTime) in 0..350) {
                        isChecked = !isChecked
                        performClick()
                        onCheckedChanged?.invoke(isChecked)
                    }
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun performClick(): Boolean = super.performClick()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = d * 1.5f
            rect.set(pad, pad, w - pad, h - pad)
            val r = rect.height() / 2f
            trackPaint.color = if (isChecked) Color.parseColor("#D2E3FC") else Color.parseColor("#E8EAED")
            canvas.drawRoundRect(rect, r, r, trackPaint)

            val thumbR = (rect.height() - d * 5f) / 2f
            val cx = if (isChecked) rect.right - r else rect.left + r
            val cy = rect.centerY()
            thumbPaint.color = if (isChecked) Color.parseColor("#4A80E8") else Color.WHITE
            canvas.drawCircle(cx, cy, thumbR, thumbPaint)
        }
    }

    /** Multi-segment horizontal context usage bar (Skills blue / Rules purple / MCP green). */
    private class ContextBarView(
        context: Context,
        private val skillsTok: Int,
        private val rulesTok: Int,
        private val mcpTok: Int,
        private val budget: Int
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            paint.color = Color.parseColor("#F1F3F4")
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, paint)

            var x = 0f
            fun drawSeg(tokens: Int, colorHex: String) {
                if (tokens <= 0) return
                val frac = (tokens.toFloat() / budget.toFloat()).coerceIn(0f, 1f)
                val segW = (w * frac).coerceAtLeast(h * 0.8f).coerceAtMost(w - x)
                if (segW <= 0f) return
                paint.color = Color.parseColor(colorHex)
                rect.set(x, 0f, x + segW, h)
                canvas.drawRoundRect(rect, r, r, paint)
                x += segW
            }
            drawSeg(skillsTok, "#1A73E8")
            drawSeg(rulesTok, "#8E24AA")
            drawSeg(mcpTok, "#1E8E3E")
        }
    }

    /** Simple flow-wrapping layout for MCP tool pill chips (Figure 4). */
    private class WrapChipLayout(context: Context) : ViewGroup(context) {
        private val hGap = (context.resources.displayMetrics.density * 8f).toInt()
        private val vGap = (context.resources.displayMetrics.density * 8f).toInt()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            var x = 0
            var y = 0
            var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                measureChild(c, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > 0 && x + cw > maxW) {
                    x = 0
                    y += rowH + vGap
                    rowH = 0
                }
                x += cw + hGap
                if (ch > rowH) rowH = ch
            }
            val totalH = paddingTop + paddingBottom + y + rowH
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), totalH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l - paddingLeft - paddingRight
            var x = paddingLeft
            var y = paddingTop
            var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                val cw = c.measuredWidth
                val ch = c.measuredHeight
                if (x > paddingLeft && (x - paddingLeft) + cw > maxW) {
                    x = paddingLeft
                    y += rowH + vGap
                    rowH = 0
                }
                c.layout(x, y, x + cw, y + ch)
                x += cw + hGap
                if (ch > rowH) rowH = ch
            }
        }
    }
}
