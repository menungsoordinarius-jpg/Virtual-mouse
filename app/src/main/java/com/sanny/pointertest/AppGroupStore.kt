package com.sanny.pointertest

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

object AppGroupStore {
    private const val PREFS_NAME = "app_groups_prefs"
    private const val KEY_GROUPS_JSON = "groups_json"

    private val _groups = MutableStateFlow<List<AppGroup>>(emptyList())
    val groups: StateFlow<List<AppGroup>> = _groups.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Synchronized
    fun ensureLoaded(context: Context): List<AppGroup> {
        if (isInitialized) return _groups.value
        val appCtx = context.applicationContext
        ControllerConfigStore.ensureLoaded(appCtx)

        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_GROUPS_JSON, null)
        val decoded = if (!raw.isNullOrBlank()) {
            try {
                AppGroupJsonCodec.decodeListFromJson(raw)
            } catch (t: Throwable) {
                Logger.log("Apps", "Gagal membaca daftar kelompok aplikasi: ${t.message}")
                emptyList()
            }
        } else {
            emptyList()
        }

        val normalized = normalizeGroups(decoded)
        _groups.value = normalized
        saveInternal(appCtx, normalized)
        for (group in normalized) {
            ControllerConfigStore.ensureGroupLayoutExists(
                appCtx,
                group.id,
                AppGroup.DEFAULT_ORIENTATION_KEY
            )
        }
        isInitialized = true
        ControllerConfigStore.refreshActiveLayoutDisplayName(appCtx)
        return normalized
    }

    @Synchronized
    fun createGroup(context: Context, rawName: String): AppGroup? {
        val cleanName = rawName.trim()
        if (cleanName.isEmpty()) return null
        val appCtx = context.applicationContext
        val current = ensureLoaded(appCtx).toMutableList()
        val newGroup = AppGroup(
            id = "group_${UUID.randomUUID()}",
            name = cleanName,
            isBuiltIn = false,
            enabled = true,
            packageNames = emptyList()
        )
        ControllerConfigStore.copyDefaultLayoutToGroup(
            appCtx,
            newGroup.id,
            AppGroup.DEFAULT_ORIENTATION_KEY
        )
        current.add(newGroup)
        commit(appCtx, current)
        Logger.log("Apps", "Kelompok baru dibuat: ${newGroup.name} (salinan tata letak bawaan)")
        return newGroup
    }

    @Synchronized
    fun renameGroup(context: Context, groupId: String, rawNewName: String): Boolean {
        val cleanName = rawNewName.trim()
        if (cleanName.isEmpty()) return false
        val appCtx = context.applicationContext
        val current = ensureLoaded(appCtx).toMutableList()
        val idx = current.indexOfFirst { it.id == groupId }
        if (idx < 0) return false
        val old = current[idx]
        if (old.name == cleanName) return true
        current[idx] = old.copy(name = cleanName)
        commit(appCtx, current)
        ControllerConfigStore.refreshActiveLayoutDisplayName(appCtx)
        Logger.log("Apps", "Kelompok '${old.name}' diubah nama menjadi '$cleanName'")
        return true
    }

    @Synchronized
    fun deleteGroup(context: Context, groupId: String): Boolean {
        val appCtx = context.applicationContext
        val current = ensureLoaded(appCtx)
        val target = current.firstOrNull { it.id == groupId } ?: return false
        if (target.isBuiltIn ||
            groupId == AppGroup.GROUP_ID_GAME ||
            groupId == AppGroup.GROUP_ID_OTHER
        ) {
            return false
        }
        val updated = current.filterNot { it.id == groupId }
        commit(appCtx, updated)
        if (ControllerConfigStore.activeLayoutGroupId.value == groupId) {
            ControllerConfigStore.switchActiveLayout(
                appCtx,
                AppGroup.DEFAULT_LAYOUT_GROUP_ID,
                AppGroup.DEFAULT_ORIENTATION_KEY
            )
        }
        ControllerConfigStore.deleteLayoutsForGroup(appCtx, groupId)
        Logger.log("Apps", "Kelompok dihapus: ${target.name}")
        return true
    }

    @Synchronized
    fun setGroupEnabled(context: Context, groupId: String, enabled: Boolean) {
        val appCtx = context.applicationContext
        val current = ensureLoaded(appCtx).toMutableList()
        val idx = current.indexOfFirst { it.id == groupId }
        if (idx < 0) return
        val old = current[idx]
        if (old.enabled == enabled) return
        current[idx] = old.copy(enabled = enabled)
        commit(appCtx, current)
        Logger.log("Apps", "Kelompok '${old.name}' ${if (enabled) "diaktifkan" else "dinonaktifkan"}")
    }

    @Synchronized
    fun assignAppToGroup(context: Context, packageName: String, targetGroupId: String): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        val appCtx = context.applicationContext
        val current = ensureLoaded(appCtx)
        if (current.none { it.id == targetGroupId }) return false

        val updated = current.map { group ->
            val filtered = group.packageNames.filterNot { it == cleanPkg }
            if (group.id == targetGroupId) {
                group.copy(packageNames = filtered + cleanPkg)
            } else {
                group.copy(packageNames = filtered)
            }
        }
        commit(appCtx, updated)
        return true
    }

    @Synchronized
    fun removeAppFromGroup(context: Context, packageName: String, groupId: String): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return false
        val appCtx = context.applicationContext
        val current = ensureLoaded(appCtx).toMutableList()
        val idx = current.indexOfFirst { it.id == groupId }
        if (idx < 0) return false
        val group = current[idx]
        if (cleanPkg !in group.packageNames) return false
        current[idx] = group.copy(packageNames = group.packageNames.filterNot { it == cleanPkg })
        commit(appCtx, current)
        return true
    }

    fun hasStandbyEligibleGroup(list: List<AppGroup> = _groups.value): Boolean {
        return list.any { it.enabled && it.packageNames.isNotEmpty() }
    }

    fun findEnabledGroupForPackage(packageName: String?): AppGroup? {
        val clean = packageName?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return _groups.value.firstOrNull { it.enabled && clean in it.packageNames }
    }

    fun findGroupForPackage(context: Context, packageName: String): AppGroup? {
        val list = ensureLoaded(context)
        return list.firstOrNull { packageName in it.packageNames }
    }

    fun peekGroupName(context: Context, groupId: String): String? {
        if (groupId == AppGroup.DEFAULT_LAYOUT_GROUP_ID) {
            return context.getString(R.string.layout_default_name)
        }
        val cached = _groups.value.firstOrNull { it.id == groupId }?.name
        if (cached != null) return cached
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GROUPS_JSON, null)
            ?: return when (groupId) {
                AppGroup.GROUP_ID_GAME -> "Game"
                AppGroup.GROUP_ID_OTHER -> "Aplikasi lainnya"
                else -> null
            }
        return try {
            AppGroupJsonCodec.decodeListFromJson(raw).firstOrNull { it.id == groupId }?.name
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeGroups(input: List<AppGroup>): List<AppGroup> {
        val seenPackages = HashSet<String>()
        val deduped = ArrayList<AppGroup>(input.size + 2)
        for (group in input) {
            val uniquePkgs = ArrayList<String>(group.packageNames.size)
            for (pkg in group.packageNames) {
                if (seenPackages.add(pkg)) {
                    uniquePkgs.add(pkg)
                }
            }
            val builtIn = group.isBuiltIn ||
                group.id == AppGroup.GROUP_ID_GAME ||
                group.id == AppGroup.GROUP_ID_OTHER
            deduped.add(group.copy(isBuiltIn = builtIn, packageNames = uniquePkgs))
        }

        val gameGroup = deduped.firstOrNull { it.id == AppGroup.GROUP_ID_GAME }
            ?: AppGroup(
                id = AppGroup.GROUP_ID_GAME,
                name = "Game",
                isBuiltIn = true,
                enabled = true,
                packageNames = emptyList()
            )
        val otherGroup = deduped.firstOrNull { it.id == AppGroup.GROUP_ID_OTHER }
            ?: AppGroup(
                id = AppGroup.GROUP_ID_OTHER,
                name = "Aplikasi lainnya",
                isBuiltIn = true,
                enabled = true,
                packageNames = emptyList()
            )

        val customGroups = deduped.filter {
            it.id != AppGroup.GROUP_ID_GAME && it.id != AppGroup.GROUP_ID_OTHER
        }

        // Kelompok bawaan selalu di urutan paling atas: "Game" lalu "Aplikasi lainnya"
        return buildList {
            add(gameGroup)
            add(otherGroup)
            addAll(customGroups)
        }
    }

    private fun commit(context: Context, updated: List<AppGroup>) {
        val normalized = normalizeGroups(updated)
        _groups.value = normalized
        saveInternal(context, normalized)
        ControllerService.syncAutoController(context)
    }

    private fun saveInternal(context: Context, groups: List<AppGroup>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_GROUPS_JSON, AppGroupJsonCodec.encodeListToJson(groups)).apply()
    }
}
