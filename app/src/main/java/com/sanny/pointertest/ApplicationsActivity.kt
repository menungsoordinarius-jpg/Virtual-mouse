package com.sanny.pointertest

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.sanny.pointertest.databinding.ActivityApplicationsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class ApplicationsActivity : AppCompatActivity() {

    private data class InstalledAppEntry(
        val packageName: String,
        val label: String,
        val isGame: Boolean,
        val icon: Drawable?
    )

    private sealed class PickerRow {
        data class Header(val title: String) : PickerRow()
        data class AppItem(val entry: InstalledAppEntry) : PickerRow()
    }

    private lateinit var binding: ActivityApplicationsBinding
    private var installedAppsList: List<InstalledAppEntry> = emptyList()
    private var installedAppsByPackage: Map<String, InstalledAppEntry> = emptyMap()
    private var isAppsLoaded = false
    private var pendingEditGroupId: String? = null
    private var activePickerRefresh: (() -> Unit)? = null

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (OverlayManager.canDrawOverlays(this)) {
            pendingEditGroupId?.let { groupId ->
                pendingEditGroupId = null
                launchGroupLayoutEdit(groupId)
            }
        } else {
            pendingEditGroupId = null
            Toast.makeText(this, "Izin overlay belum aktif", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val groupId = pendingEditGroupId
        pendingEditGroupId = null
        if (isGranted && groupId != null) {
            ControllerService.enterEditModeForGroup(
                this,
                groupId,
                ControllerConfigStore.DEFAULT_ORIENTATION_KEY
            )
            val groupName = AppGroupStore.peekGroupName(this, groupId) ?: groupId
            Toast.makeText(this, "Mode edit dibuka: $groupName", Toast.LENGTH_SHORT).show()
        } else if (!isGranted) {
            Toast.makeText(
                this,
                "Izin notifikasi diperlukan untuk menjalankan foreground service",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        GeneralAppSettings.ensureLoaded(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityApplicationsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ControllerConfigStore.ensureLoaded(this)
        AppGroupStore.ensureLoaded(this)

        applySystemBarsAppearanceAndInsets()
        setupToolbar()
        setupControls()
        observeState()
        loadInstalledAppsAsync()
    }

    override fun onResume() {
        super.onResume()
        updateAutoAndAccessibilityStatusUi()
        renderGroupCards(AppGroupStore.groups.value)
    }

    private fun applySystemBarsAppearanceAndInsets() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        val appBarBaseTop = binding.appsAppBarLayout.paddingTop
        val scrollBaseLeft = binding.appsScrollView.paddingLeft
        val scrollBaseRight = binding.appsScrollView.paddingRight
        val scrollBaseBottom = binding.appsScrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.appsRootCoordinator) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appsAppBarLayout.setPadding(bars.left, appBarBaseTop + bars.top, bars.right, 0)
            binding.appsScrollView.setPadding(
                scrollBaseLeft + bars.left,
                binding.appsScrollView.paddingTop,
                scrollBaseRight + bars.right,
                scrollBaseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupToolbar() {
        binding.appsToolbar.setNavigationOnClickListener {
            finish()
        }
    }

    private fun setupControls() {
        binding.btnCreateGroup.setOnClickListener {
            showCreateGroupDialog()
        }
        binding.btnApplicationsOpenAccessibility.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "Gagal membuka pengaturan aksesibilitas: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            AppGroupStore.groups.collect { groups ->
                updateAutoAndAccessibilityStatusUi()
                renderGroupCards(groups)
                activePickerRefresh?.invoke()
            }
        }
        lifecycleScope.launch {
            KeyboardAccessibilityService.isConnected.collect {
                updateAutoAndAccessibilityStatusUi()
            }
        }
        lifecycleScope.launch {
            ControllerStateController.isAutoStandbyActive.collect {
                updateAutoAndAccessibilityStatusUi()
            }
        }
        lifecycleScope.launch {
            ControllerStateController.isAutoPaused.collect {
                updateAutoAndAccessibilityStatusUi()
            }
        }
        lifecycleScope.launch {
            ControllerConfigStore.buttons.collect {
                renderGroupCards(AppGroupStore.groups.value)
            }
        }
        lifecycleScope.launch {
            ControllerConfigStore.joysticks.collect {
                renderGroupCards(AppGroupStore.groups.value)
            }
        }
    }

    private fun updateAutoAndAccessibilityStatusUi() {
        val groups = AppGroupStore.groups.value
        val activeGroupCount = groups.count { it.enabled && it.packageNames.isNotEmpty() }
        val isAccessibilityActive = KeyboardAccessibilityService.isConnected.value
        val isPaused = ControllerStateController.isAutoPaused.value

        binding.layoutApplicationsAccessibilityWarning.visibility =
            if (!isAccessibilityActive) View.VISIBLE else View.GONE

        binding.tvApplicationsAutoStatus.text = when {
            activeGroupCount == 0 -> getString(R.string.applications_auto_idle_status)
            isPaused -> getString(R.string.applications_auto_paused_status)
            else -> getString(R.string.applications_auto_standby_status, activeGroupCount)
        }
    }

    private fun loadInstalledAppsAsync() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                queryAllInstalledApps()
            }
            installedAppsList = loaded
            installedAppsByPackage = loaded.associateBy { it.packageName }
            isAppsLoaded = true
            renderGroupCards(AppGroupStore.groups.value)
            activePickerRefresh?.invoke()
        }
    }

    private fun queryAllInstalledApps(): List<InstalledAppEntry> {
        val pm = packageManager
        val selfPkg = packageName
        val candidatePackages = LinkedHashSet<String>()

        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val launcherMatches = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            }
        } catch (_: Throwable) {
            emptyList()
        }
        for (ri in launcherMatches) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg != selfPkg) {
                candidatePackages.add(pkg)
            }
        }

        val installedApps = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(
                    PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            }
        } catch (_: Throwable) {
            emptyList()
        }

        val appInfoMap = HashMap<String, ApplicationInfo>(installedApps.size)
        for (info in installedApps) {
            appInfoMap[info.packageName] = info
            if (info.packageName == selfPkg) continue
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!isSystem || pm.getLaunchIntentForPackage(info.packageName) != null) {
                candidatePackages.add(info.packageName)
            }
        }

        val entries = ArrayList<InstalledAppEntry>(candidatePackages.size)
        for (pkg in candidatePackages) {
            val appInfo = appInfoMap[pkg] ?: try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0)
                }
            } catch (_: Throwable) {
                null
            } ?: continue

            val label = try {
                pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { pkg }
            } catch (_: Throwable) {
                pkg
            }
            val icon = try {
                pm.getApplicationIcon(appInfo)
            } catch (_: Throwable) {
                null
            }
            @Suppress("DEPRECATION")
            val legacyGameFlag = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            val isGame = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                appInfo.category == ApplicationInfo.CATEGORY_GAME) || legacyGameFlag

            entries.add(
                InstalledAppEntry(
                    packageName = pkg,
                    label = label,
                    isGame = isGame,
                    icon = icon
                )
            )
        }

        return entries.sortedBy { it.label.lowercase(Locale.getDefault()) }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
    }

    private fun resolveThemeAttrColor(attrResId: Int, fallbackColorRes: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attrResId, tv, true)) {
            if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
        } else {
            ContextCompat.getColor(this, fallbackColorRes)
        }
    }

    private fun resolveSelectableBackground(): Drawable? {
        val tv = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            ContextCompat.getDrawable(this, tv.resourceId)
        } else {
            null
        }
    }

    private fun renderGroupCards(groups: List<AppGroup>) {
        val container = binding.layoutGroupCardsContainer
        container.removeAllViews()

        val cardBg = resolveThemeAttrColor(R.attr.oneUiCardColor, R.color.oneui_card)
        val dividerColor = resolveThemeAttrColor(R.attr.oneUiDividerColor, R.color.oneui_divider)
        val primaryText = resolveThemeAttrColor(R.attr.oneUiTextPrimary, R.color.oneui_text_primary)
        val secondaryText = resolveThemeAttrColor(R.attr.oneUiTextSecondary, R.color.oneui_text_secondary)
        val tonalBg = resolveThemeAttrColor(R.attr.oneUiModeUnselectedColor, R.color.oneui_mode_unselected_bg)
        val primaryColor = ContextCompat.getColor(this, R.color.oneui_primary)
        val onPrimaryColor = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val primaryContainerBg = ContextCompat.getColor(this, R.color.oneui_primary_container)
        val onPrimaryContainerText = ContextCompat.getColor(this, R.color.oneui_on_primary_container)
        val dangerColor = resolveThemeAttrColor(R.attr.oneUiDangerColor, R.color.oneui_danger)

        for (group in groups) {
            val card = MaterialCardView(this).apply {
                radius = dpToPx(24).toFloat()
                cardElevation = 0f
                strokeWidth = dpToPx(1)
                strokeColor = dividerColor
                setCardBackgroundColor(cardBg)
                tag = "app_group_card_${group.id}"
            }

            val cardContent = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpToPx(16), dpToPx(14), dpToPx(16), dpToPx(16))
            }

            // Header baris: Judul + badge Bawaan + ikon Edit (pensil) + menu opsi (ubah nama / hapus)
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }

            val titleLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvTitle = TextView(this).apply {
                text = group.name
                setTextColor(primaryText)
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            titleLine.addView(
                tvTitle,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            if (group.isBuiltIn) {
                val badge = TextView(this).apply {
                    text = getString(R.string.applications_group_builtin_badge)
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(onPrimaryContainerText)
                    setPadding(dpToPx(8), dpToPx(2), dpToPx(8), dpToPx(2))
                    background = GradientDrawable().apply {
                        cornerRadius = dpToPx(10).toFloat()
                        setColor(primaryContainerBg)
                    }
                }
                titleLine.addView(
                    badge,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = dpToPx(8)
                    }
                )
            }
            titleCol.addView(titleLine)

            val (btnCount, joyCount) = ControllerConfigStore.getLayoutSummary(
                this,
                group.id,
                ControllerConfigStore.DEFAULT_ORIENTATION_KEY
            )
            val tvLayoutSummary = TextView(this).apply {
                text = getString(
                    R.string.applications_group_layout_summary,
                    btnCount,
                    joyCount,
                    ControllerConfigStore.DEFAULT_ORIENTATION_KEY
                )
                setTextColor(secondaryText)
                textSize = 12f
                setPadding(0, dpToPx(2), 0, 0)
            }
            titleCol.addView(tvLayoutSummary)

            headerRow.addView(
                titleCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dpToPx(8)
                }
            )

            val btnEditLayout = ImageButton(this).apply {
                setImageResource(R.drawable.ic_edit_pencil)
                setColorFilter(primaryColor)
                contentDescription = getString(R.string.applications_group_edit_layout_desc)
                tag = "edit_group_layout_${group.id}"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(tonalBg)
                }
                val p = dpToPx(12)
                setPadding(p, p, p, p)
                setOnClickListener {
                    launchGroupLayoutEdit(group.id)
                }
            }
            headerRow.addView(
                btnEditLayout,
                LinearLayout.LayoutParams(dpToPx(48), dpToPx(48)).apply {
                    marginEnd = dpToPx(4)
                }
            )

            val btnMore = ImageButton(this).apply {
                setImageResource(R.drawable.ic_more_vert)
                setColorFilter(secondaryText)
                contentDescription = getString(R.string.applications_group_menu_desc)
                tag = "group_menu_${group.id}"
                background = resolveSelectableBackground()
                val p = dpToPx(12)
                setPadding(p, p, p, p)
                setOnClickListener { anchor ->
                    showGroupOptionsPopup(anchor, group)
                }
            }
            headerRow.addView(
                btnMore,
                LinearLayout.LayoutParams(dpToPx(48), dpToPx(48))
            )

            cardContent.addView(headerRow)

            // Saklar "Aktifkan kelompok"
            val switchEnable = MaterialSwitch(this).apply {
                text = getString(R.string.applications_group_enable_switch)
                setTextColor(primaryText)
                textSize = 14f
                minHeight = dpToPx(48)
                isChecked = group.enabled
                tag = "group_enable_switch_${group.id}"
                setOnCheckedChangeListener { _, checked ->
                    AppGroupStore.setGroupEnabled(this@ApplicationsActivity, group.id, checked)
                }
            }
            cardContent.addView(
                switchEnable,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpToPx(4)
                }
            )

            // Pembatas
            cardContent.addView(
                View(this).apply {
                    setBackgroundColor(dividerColor)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dpToPx(1)
                ).apply {
                    topMargin = dpToPx(4)
                    bottomMargin = dpToPx(10)
                }
            )

            // Header daftar aplikasi
            val tvAppsHeader = TextView(this).apply {
                text = getString(R.string.applications_group_apps_header, group.packageNames.size)
                setTextColor(secondaryText)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dpToPx(6))
            }
            cardContent.addView(tvAppsHeader)

            if (group.packageNames.isEmpty()) {
                val tvEmpty = TextView(this).apply {
                    text = getString(R.string.applications_group_apps_empty)
                    setTextColor(secondaryText)
                    textSize = 13f
                    setPadding(0, dpToPx(4), 0, dpToPx(10))
                }
                cardContent.addView(tvEmpty)
            } else {
                for (pkg in group.packageNames) {
                    val appEntry = resolveAppEntryForDisplay(pkg)
                    val appRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dpToPx(4), 0, dpToPx(4))
                    }

                    val ivIcon = ImageView(this).apply {
                        if (appEntry.icon != null) {
                            setImageDrawable(appEntry.icon)
                        } else {
                            setImageResource(android.R.drawable.sym_def_app_icon)
                        }
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = appEntry.label
                    }
                    appRow.addView(
                        ivIcon,
                        LinearLayout.LayoutParams(dpToPx(36), dpToPx(36)).apply {
                            marginEnd = dpToPx(10)
                        }
                    )

                    val nameCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                    val tvAppName = TextView(this).apply {
                        text = appEntry.label
                        setTextColor(primaryText)
                        textSize = 14f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    nameCol.addView(tvAppName)

                    val subText = if (appEntry.icon == null && isAppsLoaded) {
                        "${pkg} (${getString(R.string.applications_app_not_installed)})"
                    } else {
                        pkg
                    }
                    val tvPkg = TextView(this).apply {
                        text = subText
                        setTextColor(secondaryText)
                        textSize = 11f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    nameCol.addView(tvPkg)

                    appRow.addView(
                        nameCol,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dpToPx(6)
                        }
                    )

                    val btnMove = Button(this).apply {
                        text = getString(R.string.applications_app_move)
                        textSize = 12f
                        isAllCaps = false
                        setTextColor(primaryText)
                        minWidth = 0
                        minimumWidth = 0
                        minHeight = dpToPx(48)
                        minimumHeight = dpToPx(48)
                        setPadding(dpToPx(10), 0, dpToPx(10), 0)
                        background = GradientDrawable().apply {
                            cornerRadius = dpToPx(14).toFloat()
                            setColor(tonalBg)
                        }
                        tag = "move_app_${group.id}_$pkg"
                        setOnClickListener {
                            showMoveAppDialog(appEntry, group, groups)
                        }
                    }
                    appRow.addView(
                        btnMove,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            dpToPx(48)
                        ).apply {
                            marginEnd = dpToPx(4)
                        }
                    )

                    val btnRemove = ImageButton(this).apply {
                        setImageResource(R.drawable.ic_close)
                        setColorFilter(dangerColor)
                        contentDescription = "${getString(R.string.applications_app_remove)} ${appEntry.label}"
                        background = resolveSelectableBackground()
                        val p = dpToPx(12)
                        setPadding(p, p, p, p)
                        tag = "remove_app_${group.id}_$pkg"
                        setOnClickListener {
                            AppGroupStore.removeAppFromGroup(this@ApplicationsActivity, pkg, group.id)
                        }
                    }
                    appRow.addView(
                        btnRemove,
                        LinearLayout.LayoutParams(dpToPx(48), dpToPx(48))
                    )

                    cardContent.addView(appRow)
                }
            }

            // Tombol "+ Tambah aplikasi"
            val btnAddApp = Button(this).apply {
                text = getString(R.string.applications_group_add_app)
                textSize = 13f
                isAllCaps = false
                setTypeface(null, Typeface.BOLD)
                setTextColor(onPrimaryColor)
                minHeight = dpToPx(48)
                minimumHeight = dpToPx(48)
                background = GradientDrawable().apply {
                    cornerRadius = dpToPx(20).toFloat()
                    setColor(primaryColor)
                }
                tag = "add_app_to_group_${group.id}"
                setOnClickListener {
                    showAppPickerDialog(group)
                }
            }
            cardContent.addView(
                btnAddApp,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpToPx(10)
                }
            )

            card.addView(cardContent)
            container.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dpToPx(14)
                }
            )
        }
    }

    private fun resolveAppEntryForDisplay(packageName: String): InstalledAppEntry {
        installedAppsByPackage[packageName]?.let { return it }
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0)
            }
            val label = packageManager.getApplicationLabel(info).toString().trim().ifEmpty { packageName }
            val icon = packageManager.getApplicationIcon(info)
            @Suppress("DEPRECATION")
            val legacyGameFlag = (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            val isGame = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                info.category == ApplicationInfo.CATEGORY_GAME) || legacyGameFlag
            InstalledAppEntry(packageName, label, isGame, icon)
        } catch (_: Throwable) {
            InstalledAppEntry(packageName, packageName, isGame = false, icon = null)
        }
    }

    private fun showGroupOptionsPopup(anchor: View, group: AppGroup) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, getString(R.string.applications_group_rename))
        if (!group.isBuiltIn) {
            popup.menu.add(0, 2, 1, getString(R.string.applications_group_delete))
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    showRenameGroupDialog(group)
                    true
                }
                2 -> {
                    showDeleteGroupConfirmDialog(group)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showCreateGroupDialog() {
        val container = FrameLayout(this).apply {
            setPadding(dpToPx(20), dpToPx(8), dpToPx(20), 0)
        }
        val input = EditText(this).apply {
            hint = getString(R.string.applications_dialog_group_name_hint)
            isSingleLine = true
            maxLines = 1
        }
        container.addView(input)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.applications_dialog_create_title)
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton("Buat") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Nama kelompok tidak boleh kosong", Toast.LENGTH_SHORT).show()
                } else {
                    val created = AppGroupStore.createGroup(this, name)
                    if (created != null) {
                        Toast.makeText(this, "Kelompok '${created.name}' dibuat", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showRenameGroupDialog(group: AppGroup) {
        val container = FrameLayout(this).apply {
            setPadding(dpToPx(20), dpToPx(8), dpToPx(20), 0)
        }
        val input = EditText(this).apply {
            hint = getString(R.string.applications_dialog_group_name_hint)
            setText(group.name)
            setSelection(group.name.length)
            isSingleLine = true
            maxLines = 1
        }
        container.addView(input)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.applications_dialog_rename_title)
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton("Simpan") { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isEmpty()) {
                    Toast.makeText(this, "Nama kelompok tidak boleh kosong", Toast.LENGTH_SHORT).show()
                } else {
                    AppGroupStore.renameGroup(this, group.id, newName)
                }
            }
            .show()
    }

    private fun showDeleteGroupConfirmDialog(group: AppGroup) {
        if (group.isBuiltIn) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.applications_dialog_delete_title)
            .setMessage(getString(R.string.applications_dialog_delete_message, group.name))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.applications_app_remove) { _, _ ->
                AppGroupStore.deleteGroup(this, group.id)
            }
            .show()
    }

    private fun showMoveAppDialog(
        appEntry: InstalledAppEntry,
        currentGroup: AppGroup,
        allGroups: List<AppGroup>
    ) {
        val otherGroups = allGroups.filter { it.id != currentGroup.id }
        if (otherGroups.isEmpty()) {
            Toast.makeText(this, "Tidak ada kelompok lain", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = otherGroups.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.applications_dialog_move_title, appEntry.label))
            .setItems(labels) { _, which ->
                val target = otherGroups[which]
                AppGroupStore.assignAppToGroup(this, appEntry.packageName, target.id)
                Toast.makeText(
                    this,
                    "${appEntry.label} dipindahkan ke ${target.name}",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun launchGroupLayoutEdit(groupId: String) {
        val isAccessibilityReady =
            KeyboardAccessibilityService.isConnected.value && KeyboardAccessibilityService.instance != null

        if (!isAccessibilityReady && !OverlayManager.canDrawOverlays(this)) {
            pendingEditGroupId = groupId
            Toast.makeText(
                this,
                "Mohon berikan izin 'Tampil di atas aplikasi lain' terlebih dahulu",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingEditGroupId = groupId
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        ControllerService.enterEditModeForGroup(
            this,
            groupId,
            ControllerConfigStore.DEFAULT_ORIENTATION_KEY
        )
        val groupName = AppGroupStore.peekGroupName(this, groupId) ?: groupId
        Toast.makeText(this, "Mode edit dibuka: $groupName", Toast.LENGTH_SHORT).show()
    }

    private fun showAppPickerDialog(targetGroup: AppGroup) {
        val cardBg = resolveThemeAttrColor(R.attr.oneUiCardColor, R.color.oneui_card)
        val dividerColor = resolveThemeAttrColor(R.attr.oneUiDividerColor, R.color.oneui_divider)
        val primaryText = resolveThemeAttrColor(R.attr.oneUiTextPrimary, R.color.oneui_text_primary)
        val secondaryText = resolveThemeAttrColor(R.attr.oneUiTextSecondary, R.color.oneui_text_secondary)
        val tonalBg = resolveThemeAttrColor(R.attr.oneUiModeUnselectedColor, R.color.oneui_mode_unselected_bg)
        val primaryColor = ContextCompat.getColor(this, R.color.oneui_primary)
        val onPrimaryColor = ContextCompat.getColor(this, R.color.oneui_on_primary)
        val greenBg = ContextCompat.getColor(this, R.color.oneui_chip_green_bg)
        val greenText = ContextCompat.getColor(this, R.color.oneui_chip_green_text)
        val warnBg = ContextCompat.getColor(this, R.color.oneui_chip_warn_bg)
        val warnText = ContextCompat.getColor(this, R.color.oneui_chip_warn_text)

        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val rootCard = MaterialCardView(this).apply {
            radius = dpToPx(24).toFloat()
            cardElevation = dpToPx(6).toFloat()
            setCardBackgroundColor(cardBg)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(16), dpToPx(16), dpToPx(16), dpToPx(14))
        }

        // Header dialog
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvTitle = TextView(this).apply {
            val currentName = AppGroupStore.peekGroupName(this@ApplicationsActivity, targetGroup.id)
                ?: targetGroup.name
            text = getString(R.string.applications_picker_title, currentName)
            setTextColor(primaryText)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        headerRow.addView(
            tvTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(8)
            }
        )

        val btnDone = Button(this).apply {
            text = getString(R.string.applications_picker_done)
            textSize = 13f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(onPrimaryColor)
            minHeight = dpToPx(48)
            minimumHeight = dpToPx(48)
            setPadding(dpToPx(14), 0, dpToPx(14), 0)
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(16).toFloat()
                setColor(primaryColor)
            }
            tag = "app_picker_done_button"
            setOnClickListener {
                dialog.dismiss()
            }
        }
        headerRow.addView(btnDone)
        container.addView(headerRow)

        // Kolom cari
        val etSearch = EditText(this).apply {
            hint = getString(R.string.applications_picker_search_hint)
            setTextColor(primaryText)
            setHintTextColor(secondaryText)
            textSize = 14f
            isSingleLine = true
            maxLines = 1
            minHeight = dpToPx(48)
            setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(14).toFloat()
                setColor(tonalBg)
                setStroke(dpToPx(1), dividerColor)
            }
            tag = "app_picker_search_input"
        }
        container.addView(
            etSearch,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(10)
                bottomMargin = dpToPx(8)
            }
        )

        val loadingLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dpToPx(24), 0, dpToPx(24))
        }
        loadingLayout.addView(ProgressBar(this))
        loadingLayout.addView(
            TextView(this).apply {
                text = getString(R.string.applications_picker_loading)
                setTextColor(secondaryText)
                textSize = 13f
                setPadding(dpToPx(12), 0, 0, 0)
            }
        )
        container.addView(loadingLayout)

        val tvEmpty = TextView(this).apply {
            text = getString(R.string.applications_picker_empty)
            setTextColor(secondaryText)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dpToPx(24), 0, dpToPx(24))
            visibility = View.GONE
        }
        container.addView(tvEmpty)

        val rows = ArrayList<PickerRow>()
        val recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ApplicationsActivity)
            setHasFixedSize(false)
        }

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            private val TYPE_HEADER = 0
            private val TYPE_ITEM = 1

            inner class HeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
            inner class AppVH(
                val rowView: LinearLayout,
                val iconView: ImageView,
                val nameView: TextView,
                val pkgView: TextView,
                val badgeView: TextView
            ) : RecyclerView.ViewHolder(rowView)

            override fun getItemViewType(position: Int): Int {
                return when (rows[position]) {
                    is PickerRow.Header -> TYPE_HEADER
                    is PickerRow.AppItem -> TYPE_ITEM
                }
            }

            override fun getItemCount(): Int = rows.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                return if (viewType == TYPE_HEADER) {
                    val tv = TextView(this@ApplicationsActivity).apply {
                        setTextColor(primaryColor)
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setPadding(dpToPx(4), dpToPx(10), dpToPx(4), dpToPx(4))
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    HeaderVH(tv)
                } else {
                    val rowView = LinearLayout(this@ApplicationsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dpToPx(56)
                        setPadding(dpToPx(8), dpToPx(8), dpToPx(8), dpToPx(8))
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        val selectableBg = TypedValue()
                        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableBg, true)) {
                            setBackgroundResource(selectableBg.resourceId)
                        }
                    }

                    val iconView = ImageView(this@ApplicationsActivity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    rowView.addView(
                        iconView,
                        LinearLayout.LayoutParams(dpToPx(40), dpToPx(40)).apply {
                            marginEnd = dpToPx(12)
                        }
                    )

                    val textCol = LinearLayout(this@ApplicationsActivity).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                    val nameView = TextView(this@ApplicationsActivity).apply {
                        setTextColor(primaryText)
                        textSize = 14f
                        setTypeface(null, Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    val pkgView = TextView(this@ApplicationsActivity).apply {
                        setTextColor(secondaryText)
                        textSize = 11f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    textCol.addView(nameView)
                    textCol.addView(pkgView)

                    rowView.addView(
                        textCol,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dpToPx(8)
                        }
                    )

                    val badgeView = TextView(this@ApplicationsActivity).apply {
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    rowView.addView(
                        badgeView,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    )

                    AppVH(rowView, iconView, nameView, pkgView, badgeView)
                }
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                when (val row = rows[position]) {
                    is PickerRow.Header -> {
                        (holder as HeaderVH).tv.text = row.title
                    }
                    is PickerRow.AppItem -> {
                        val h = holder as AppVH
                        val entry = row.entry
                        if (entry.icon != null) {
                            h.iconView.setImageDrawable(entry.icon)
                        } else {
                            h.iconView.setImageResource(android.R.drawable.sym_def_app_icon)
                        }
                        h.iconView.contentDescription = entry.label
                        h.nameView.text = entry.label
                        h.pkgView.text = entry.packageName

                        val assignedGroup = AppGroupStore.groups.value.firstOrNull {
                            entry.packageName in it.packageNames
                        }
                        when {
                            assignedGroup?.id == targetGroup.id -> {
                                h.badgeView.visibility = View.VISIBLE
                                h.badgeView.text = getString(R.string.applications_picker_in_this_group)
                                h.badgeView.setTextColor(greenText)
                                h.badgeView.background = GradientDrawable().apply {
                                    cornerRadius = dpToPx(10).toFloat()
                                    setColor(greenBg)
                                }
                            }
                            assignedGroup != null -> {
                                h.badgeView.visibility = View.VISIBLE
                                h.badgeView.text = getString(
                                    R.string.applications_picker_in_other_group,
                                    assignedGroup.name
                                )
                                h.badgeView.setTextColor(warnText)
                                h.badgeView.background = GradientDrawable().apply {
                                    cornerRadius = dpToPx(10).toFloat()
                                    setColor(warnBg)
                                }
                            }
                            else -> {
                                h.badgeView.visibility = View.GONE
                            }
                        }

                        h.rowView.setOnClickListener {
                            val currentOwner = AppGroupStore.groups.value.firstOrNull {
                                entry.packageName in it.packageNames
                            }
                            if (currentOwner?.id == targetGroup.id) {
                                AppGroupStore.removeAppFromGroup(
                                    this@ApplicationsActivity,
                                    entry.packageName,
                                    targetGroup.id
                                )
                            } else {
                                val movedFromName = currentOwner?.name
                                AppGroupStore.assignAppToGroup(
                                    this@ApplicationsActivity,
                                    entry.packageName,
                                    targetGroup.id
                                )
                                if (movedFromName != null) {
                                    val targetName = AppGroupStore.peekGroupName(
                                        this@ApplicationsActivity,
                                        targetGroup.id
                                    ) ?: targetGroup.name
                                    Toast.makeText(
                                        this@ApplicationsActivity,
                                        "${entry.label} dipindahkan dari $movedFromName ke $targetName",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                            notifyDataSetChanged()
                        }
                    }
                }
            }
        }
        recyclerView.adapter = adapter

        fun rebuildPickerRows() {
            if (!isAppsLoaded) {
                loadingLayout.visibility = View.VISIBLE
                recyclerView.visibility = View.GONE
                tvEmpty.visibility = View.GONE
                return
            }
            loadingLayout.visibility = View.GONE

            val query = etSearch.text?.toString()?.trim()?.lowercase(Locale.getDefault()).orEmpty()
            val filtered = if (query.isEmpty()) {
                installedAppsList
            } else {
                installedAppsList.filter {
                    it.label.lowercase(Locale.getDefault()).contains(query) ||
                        it.packageName.lowercase(Locale.getDefault()).contains(query)
                }
            }

            rows.clear()
            val gameApps = filtered.filter { it.isGame }
            val nonGameApps = filtered.filterNot { it.isGame }
            if (gameApps.isNotEmpty()) {
                rows.add(PickerRow.Header(getString(R.string.applications_picker_section_games)))
                for (g in gameApps) {
                    rows.add(PickerRow.AppItem(g))
                }
            }
            if (nonGameApps.isNotEmpty()) {
                rows.add(PickerRow.Header(getString(R.string.applications_picker_section_all)))
                for (app in nonGameApps) {
                    rows.add(PickerRow.AppItem(app))
                }
            }

            if (rows.isEmpty()) {
                recyclerView.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
            } else {
                recyclerView.visibility = View.VISIBLE
                tvEmpty.visibility = View.GONE
            }
            adapter.notifyDataSetChanged()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                rebuildPickerRows()
            }
        })

        container.addView(
            recyclerView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        rootCard.addView(container)
        dialog.setContentView(rootCard)

        val dm = resources.displayMetrics
        val dialogW = (dm.widthPixels * 0.94f).roundToInt().coerceAtLeast(dpToPx(280))
        val dialogH = (dm.heightPixels * 0.84f).roundToInt().coerceAtLeast(dpToPx(320))
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(dialogW, dialogH)

        activePickerRefresh = ::rebuildPickerRows
        dialog.setOnDismissListener {
            if (activePickerRefresh == ::rebuildPickerRows) {
                activePickerRefresh = null
            }
        }
        rebuildPickerRows()
        dialog.show()
    }
}
