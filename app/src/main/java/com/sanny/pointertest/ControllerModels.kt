package com.sanny.pointertest

import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ControllerActionType {
    KEYBOARD,
    MOUSE_LEFT,
    MOUSE_RIGHT,
    EDIT,
    HIDE;

    companion object {
        fun fromName(raw: String?): ControllerActionType {
            return entries.firstOrNull { it.name == raw } ?: KEYBOARD
        }
    }
}

enum class ControllerJoystickMode {
    FIXED,
    FLOATING;

    companion object {
        fun fromName(raw: String?): ControllerJoystickMode {
            return entries.firstOrNull { it.name == raw } ?: FIXED
        }
    }
}

enum class JoystickDirection {
    NONE,
    UP,
    UP_RIGHT,
    RIGHT,
    DOWN_RIGHT,
    DOWN,
    DOWN_LEFT,
    LEFT,
    UP_LEFT;

    fun toKeyCodes(): Set<Int> {
        return when (this) {
            NONE -> emptySet()
            UP -> setOf(KeyEvent.KEYCODE_W)
            UP_RIGHT -> setOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_D)
            RIGHT -> setOf(KeyEvent.KEYCODE_D)
            DOWN_RIGHT -> setOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D)
            DOWN -> setOf(KeyEvent.KEYCODE_S)
            DOWN_LEFT -> setOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_A)
            LEFT -> setOf(KeyEvent.KEYCODE_A)
            UP_LEFT -> setOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A)
        }
    }

    fun shortLabel(): String {
        return when (this) {
            NONE -> "WASD"
            UP -> "W"
            UP_RIGHT -> "W+D"
            RIGHT -> "D"
            DOWN_RIGHT -> "S+D"
            DOWN -> "S"
            DOWN_LEFT -> "S+A"
            LEFT -> "A"
            UP_LEFT -> "W+A"
        }
    }

    companion object {
        fun fromSector(sector: Int): JoystickDirection {
            return when (sector) {
                0 -> UP
                1 -> UP_RIGHT
                2 -> RIGHT
                3 -> DOWN_RIGHT
                4 -> DOWN
                5 -> DOWN_LEFT
                6 -> LEFT
                7 -> UP_LEFT
                else -> NONE
            }
        }
    }
}

data class ControllerKeyDef(
    val label: String,
    val androidKeyCode: Int,
    val hidUsageId: Int,
    val hidModifierBit: Int = 0
)

data class ControllerButtonConfig(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val xRatio: Float,
    val yRatio: Float,
    val sizeDp: Int = DEFAULT_SIZE_DP,
    val alphaPercent: Int = DEFAULT_ALPHA_PERCENT,
    val actionType: ControllerActionType = ControllerActionType.KEYBOARD,
    val keyCode: Int = KeyEvent.KEYCODE_SPACE,
    val useCtrl: Boolean = false,
    val useShift: Boolean = false,
    val useAlt: Boolean = false,
    val allowButtonMode: Boolean = true,
    val allowLeverMode: Boolean = false,
    val leverDoubleTapMs: Int = DEFAULT_LEVER_DOUBLE_TAP_MS
) {
    companion object {
        const val MIN_SIZE_DP = 40
        const val SLIDER_MAX_SIZE_DP = 120
        const val MAX_SIZE_DP = 400
        const val DEFAULT_SIZE_DP = 64

        const val MIN_ALPHA_PERCENT = 15
        const val MAX_ALPHA_PERCENT = 100
        const val DEFAULT_ALPHA_PERCENT = 75

        const val MIN_LEVER_DOUBLE_TAP_MS = 150
        const val MAX_LEVER_DOUBLE_TAP_MS = 500
        const val DEFAULT_LEVER_DOUBLE_TAP_MS = 300
    }

    fun supportsLeverBehavior(): Boolean {
        return actionType == ControllerActionType.KEYBOARD ||
            actionType == ControllerActionType.MOUSE_LEFT ||
            actionType == ControllerActionType.MOUSE_RIGHT
    }

    fun isButtonModeEnabled(): Boolean {
        return !supportsLeverBehavior() || allowButtonMode || !allowLeverMode
    }

    fun isLeverModeEnabled(): Boolean {
        return supportsLeverBehavior() && allowLeverMode
    }

    fun toJson(): JSONObject {
        val safeButton = allowButtonMode || !allowLeverMode
        val safeDoubleTap = leverDoubleTapMs.coerceIn(
            MIN_LEVER_DOUBLE_TAP_MS,
            MAX_LEVER_DOUBLE_TAP_MS
        )
        return JSONObject().apply {
            put("id", id)
            put("label", label)
            put("xRatio", xRatio.toDouble())
            put("yRatio", yRatio.toDouble())
            put("sizeDp", sizeDp)
            put("alphaPercent", alphaPercent)
            put("actionType", actionType.name)
            put("keyCode", keyCode)
            put("useCtrl", useCtrl)
            put("useShift", useShift)
            put("useAlt", useAlt)
            put("allowButtonMode", safeButton)
            put("allowLeverMode", allowLeverMode)
            put("leverDoubleTapMs", safeDoubleTap)
        }
    }
}

data class ControllerJoystickConfig(
    val id: String = UUID.randomUUID().toString(),
    val mode: ControllerJoystickMode = ControllerJoystickMode.FIXED,
    val xRatio: Float = 0.14f,
    val yRatio: Float = 0.70f,
    val sizeDp: Int = DEFAULT_SIZE_DP,
    val alphaPercent: Int = DEFAULT_ALPHA_PERCENT,
    val deadzonePercent: Int = DEFAULT_DEADZONE_PERCENT,
    val edgeLockEnabled: Boolean = false,
    val areaXRatio: Float = 0.04f,
    val areaYRatio: Float = 0.42f,
    val areaWidthDp: Int = DEFAULT_AREA_WIDTH_DP,
    val areaHeightDp: Int = DEFAULT_AREA_HEIGHT_DP
) {
    companion object {
        const val MIN_SIZE_DP = 60
        const val MAX_SIZE_DP = 280
        const val DEFAULT_SIZE_DP = 130

        const val MIN_ALPHA_PERCENT = 15
        const val MAX_ALPHA_PERCENT = 100
        const val DEFAULT_ALPHA_PERCENT = 75

        const val MIN_DEADZONE_PERCENT = 0
        const val MAX_DEADZONE_PERCENT = 70
        const val DEFAULT_DEADZONE_PERCENT = 20

        const val MIN_AREA_SIZE_DP = 80
        const val MAX_AREA_SIZE_DP = 520
        const val DEFAULT_AREA_WIDTH_DP = 220
        const val DEFAULT_AREA_HEIGHT_DP = 220
    }

    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("mode", mode.name)
            put("xRatio", xRatio.toDouble())
            put("yRatio", yRatio.toDouble())
            put("sizeDp", sizeDp)
            put("alphaPercent", alphaPercent)
            put("deadzonePercent", deadzonePercent)
            put("edgeLockEnabled", edgeLockEnabled)
            put("areaXRatio", areaXRatio.toDouble())
            put("areaYRatio", areaYRatio.toDouble())
            put("areaWidthDp", areaWidthDp)
            put("areaHeightDp", areaHeightDp)
        }
    }
}

object ControllerKeyCatalog {
    const val HID_MOD_LEFT_CTRL = 0x01
    const val HID_MOD_LEFT_SHIFT = 0x02
    const val HID_MOD_LEFT_ALT = 0x04

    val modifierOnlyKey = ControllerKeyDef("Tanpa tombol utama (Modifier saja)", 0, 0, 0)

    val specialKeys: List<ControllerKeyDef> = listOf(
        ControllerKeyDef("Space", KeyEvent.KEYCODE_SPACE, 0x2C),
        ControllerKeyDef("Shift", KeyEvent.KEYCODE_SHIFT_LEFT, 0, HID_MOD_LEFT_SHIFT),
        ControllerKeyDef("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT, 0, HID_MOD_LEFT_CTRL),
        ControllerKeyDef("Alt", KeyEvent.KEYCODE_ALT_LEFT, 0, HID_MOD_LEFT_ALT),
        ControllerKeyDef("Esc", KeyEvent.KEYCODE_ESCAPE, 0x29),
        ControllerKeyDef("Tab", KeyEvent.KEYCODE_TAB, 0x2B),
        ControllerKeyDef("Enter", KeyEvent.KEYCODE_ENTER, 0x28),
        ControllerKeyDef("Backspace", KeyEvent.KEYCODE_DEL, 0x2A)
    )

    val letterKeys: List<ControllerKeyDef> = (0 until 26).map { i ->
        val ch = ('A' + i).toString()
        ControllerKeyDef(ch, KeyEvent.KEYCODE_A + i, 0x04 + i)
    }

    val digitKeys: List<ControllerKeyDef> = (0..9).map { d ->
        val usage = if (d == 0) 0x27 else 0x1E + (d - 1)
        ControllerKeyDef(d.toString(), KeyEvent.KEYCODE_0 + d, usage)
    }

    val functionKeys: List<ControllerKeyDef> = (1..12).map { i ->
        ControllerKeyDef("F$i", KeyEvent.KEYCODE_F1 + (i - 1), 0x3A + (i - 1))
    }

    val arrowKeys: List<ControllerKeyDef> = listOf(
        ControllerKeyDef("←", KeyEvent.KEYCODE_DPAD_LEFT, 0x50),
        ControllerKeyDef("↑", KeyEvent.KEYCODE_DPAD_UP, 0x52),
        ControllerKeyDef("↓", KeyEvent.KEYCODE_DPAD_DOWN, 0x51),
        ControllerKeyDef("→", KeyEvent.KEYCODE_DPAD_RIGHT, 0x4F)
    )

    val allKeys: List<ControllerKeyDef> = buildList {
        add(modifierOnlyKey)
        addAll(specialKeys)
        addAll(letterKeys)
        addAll(digitKeys)
        addAll(functionKeys)
        addAll(arrowKeys)
    }

    private val keyByCode: Map<Int, ControllerKeyDef> = allKeys.associateBy { it.androidKeyCode }

    fun findByKeyCode(keyCode: Int): ControllerKeyDef? = keyByCode[keyCode]

    fun findByQuickChar(ch: Char): ControllerKeyDef? {
        val upper = ch.uppercaseChar()
        return when (upper) {
            in 'A'..'Z' -> findByKeyCode(KeyEvent.KEYCODE_A + (upper - 'A'))
            in '0'..'9' -> findByKeyCode(KeyEvent.KEYCODE_0 + (upper - '0'))
            else -> null
        }
    }

    fun indexOfKeyCode(keyCode: Int): Int {
        val idx = allKeys.indexOfFirst { it.androidKeyCode == keyCode }
        return if (idx >= 0) idx else 0
    }

    fun buildDefaultLabel(
        actionType: ControllerActionType,
        keyCode: Int,
        useCtrl: Boolean,
        useShift: Boolean,
        useAlt: Boolean
    ): String {
        return when (actionType) {
            ControllerActionType.MOUSE_LEFT -> "LMB"
            ControllerActionType.MOUSE_RIGHT -> "RMB"
            ControllerActionType.EDIT -> "Edit"
            ControllerActionType.HIDE -> "Hide"
            ControllerActionType.KEYBOARD -> {
                val parts = mutableListOf<String>()
                if (useCtrl && keyCode != KeyEvent.KEYCODE_CTRL_LEFT) parts.add("Ctrl")
                if (useShift && keyCode != KeyEvent.KEYCODE_SHIFT_LEFT) parts.add("Shift")
                if (useAlt && keyCode != KeyEvent.KEYCODE_ALT_LEFT) parts.add("Alt")
                if (keyCode != 0) {
                    val keyLabel = findByKeyCode(keyCode)?.label ?: KeyEvent.keyCodeToString(keyCode)
                    parts.add(if (keyLabel == "Space") "SPACE" else keyLabel)
                }
                if (parts.isEmpty()) "KEY" else parts.joinToString("+")
            }
        }
    }

    fun encodeListToJson(buttons: List<ControllerButtonConfig>): String {
        val arr = JSONArray()
        for (btn in buttons) {
            arr.put(btn.toJson())
        }
        return arr.toString()
    }

    fun decodeListFromJson(rawJson: String): List<ControllerButtonConfig> {
        val arr = JSONArray(rawJson)
        val result = ArrayList<ControllerButtonConfig>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
            val actionType = ControllerActionType.fromName(obj.optString("actionType"))
            val keyCode = obj.optInt("keyCode", KeyEvent.KEYCODE_SPACE)
            val useCtrl = obj.optBoolean("useCtrl", false)
            val useShift = obj.optBoolean("useShift", false)
            val useAlt = obj.optBoolean("useAlt", false)
            val label = obj.optString("label").ifBlank {
                buildDefaultLabel(actionType, keyCode, useCtrl, useShift, useAlt)
            }
            val xRatio = obj.optDouble("xRatio", 0.5).toFloat().coerceIn(0f, 1f)
            val yRatio = obj.optDouble("yRatio", 0.5).toFloat().coerceIn(0f, 1f)
            val sizeDp = obj.optInt("sizeDp", ControllerButtonConfig.DEFAULT_SIZE_DP)
                .coerceIn(ControllerButtonConfig.MIN_SIZE_DP, ControllerButtonConfig.MAX_SIZE_DP)
            val alphaPercent = obj.optInt("alphaPercent", ControllerButtonConfig.DEFAULT_ALPHA_PERCENT)
                .coerceIn(ControllerButtonConfig.MIN_ALPHA_PERCENT, ControllerButtonConfig.MAX_ALPHA_PERCENT)
            val rawAllowButton = obj.optBoolean("allowButtonMode", true)
            val allowLever = obj.optBoolean("allowLeverMode", false)
            val allowButton = rawAllowButton || !allowLever
            val leverDoubleTapMs = obj.optInt(
                "leverDoubleTapMs",
                ControllerButtonConfig.DEFAULT_LEVER_DOUBLE_TAP_MS
            ).coerceIn(
                ControllerButtonConfig.MIN_LEVER_DOUBLE_TAP_MS,
                ControllerButtonConfig.MAX_LEVER_DOUBLE_TAP_MS
            )

            result.add(
                ControllerButtonConfig(
                    id = id,
                    label = label,
                    xRatio = xRatio,
                    yRatio = yRatio,
                    sizeDp = sizeDp,
                    alphaPercent = alphaPercent,
                    actionType = actionType,
                    keyCode = keyCode,
                    useCtrl = useCtrl,
                    useShift = useShift,
                    useAlt = useAlt,
                    allowButtonMode = allowButton,
                    allowLeverMode = allowLever,
                    leverDoubleTapMs = leverDoubleTapMs
                )
            )
        }
        return result
    }

    fun encodeJoystickListToJson(joysticks: List<ControllerJoystickConfig>): String {
        val arr = JSONArray()
        for (joy in joysticks) {
            arr.put(joy.toJson())
        }
        return arr.toString()
    }

    fun decodeJoystickListFromJson(rawJson: String): List<ControllerJoystickConfig> {
        val arr = JSONArray(rawJson)
        val result = ArrayList<ControllerJoystickConfig>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
            val mode = ControllerJoystickMode.fromName(obj.optString("mode"))
            val xRatio = obj.optDouble("xRatio", 0.14).toFloat().coerceIn(0f, 1f)
            val yRatio = obj.optDouble("yRatio", 0.70).toFloat().coerceIn(0f, 1f)
            val sizeDp = obj.optInt("sizeDp", ControllerJoystickConfig.DEFAULT_SIZE_DP)
                .coerceIn(ControllerJoystickConfig.MIN_SIZE_DP, ControllerJoystickConfig.MAX_SIZE_DP)
            val alphaPercent = obj.optInt("alphaPercent", ControllerJoystickConfig.DEFAULT_ALPHA_PERCENT)
                .coerceIn(ControllerJoystickConfig.MIN_ALPHA_PERCENT, ControllerJoystickConfig.MAX_ALPHA_PERCENT)
            val deadzonePercent = obj.optInt("deadzonePercent", ControllerJoystickConfig.DEFAULT_DEADZONE_PERCENT)
                .coerceIn(ControllerJoystickConfig.MIN_DEADZONE_PERCENT, ControllerJoystickConfig.MAX_DEADZONE_PERCENT)
            val edgeLockEnabled = obj.optBoolean("edgeLockEnabled", false)
            val areaXRatio = obj.optDouble("areaXRatio", 0.04).toFloat().coerceIn(0f, 1f)
            val areaYRatio = obj.optDouble("areaYRatio", 0.42).toFloat().coerceIn(0f, 1f)
            val areaWidthDp = obj.optInt("areaWidthDp", ControllerJoystickConfig.DEFAULT_AREA_WIDTH_DP)
                .coerceIn(ControllerJoystickConfig.MIN_AREA_SIZE_DP, ControllerJoystickConfig.MAX_AREA_SIZE_DP)
            val areaHeightDp = obj.optInt("areaHeightDp", ControllerJoystickConfig.DEFAULT_AREA_HEIGHT_DP)
                .coerceIn(ControllerJoystickConfig.MIN_AREA_SIZE_DP, ControllerJoystickConfig.MAX_AREA_SIZE_DP)

            result.add(
                ControllerJoystickConfig(
                    id = id,
                    mode = mode,
                    xRatio = xRatio,
                    yRatio = yRatio,
                    sizeDp = sizeDp,
                    alphaPercent = alphaPercent,
                    deadzonePercent = deadzonePercent,
                    edgeLockEnabled = edgeLockEnabled,
                    areaXRatio = areaXRatio,
                    areaYRatio = areaYRatio,
                    areaWidthDp = areaWidthDp,
                    areaHeightDp = areaHeightDp
                )
            )
        }
        return result
    }
}

data class AppGroup(
    val id: String,
    val name: String,
    val isBuiltIn: Boolean = false,
    val enabled: Boolean = true,
    val packageNames: List<String> = emptyList()
) {
    fun toJson(): JSONObject {
        val pkgArr = JSONArray()
        for (pkg in packageNames) {
            pkgArr.put(pkg)
        }
        return JSONObject().apply {
            put("id", id)
            put("name", name)
            put("isBuiltIn", isBuiltIn)
            put("enabled", enabled)
            put("packageNames", pkgArr)
        }
    }

    companion object {
        const val GROUP_ID_GAME = "group_game"
        const val GROUP_ID_OTHER = "group_other"
        const val DEFAULT_LAYOUT_GROUP_ID = "default_layout"
        const val DEFAULT_ORIENTATION_KEY = "global"
    }
}

object AppGroupJsonCodec {
    fun encodeListToJson(groups: List<AppGroup>): String {
        val arr = JSONArray()
        for (group in groups) {
            arr.put(group.toJson())
        }
        return arr.toString()
    }

    fun decodeListFromJson(rawJson: String): List<AppGroup> {
        val arr = JSONArray(rawJson)
        val result = ArrayList<AppGroup>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { continue }
            val name = obj.optString("name").trim().ifBlank { continue }
            val isBuiltIn = obj.optBoolean(
                "isBuiltIn",
                id == AppGroup.GROUP_ID_GAME || id == AppGroup.GROUP_ID_OTHER
            )
            val enabled = obj.optBoolean("enabled", true)
            val pkgArr = obj.optJSONArray("packageNames")
            val pkgs = ArrayList<String>()
            if (pkgArr != null) {
                for (j in 0 until pkgArr.length()) {
                    val pkg = pkgArr.optString(j).trim()
                    if (pkg.isNotEmpty() && pkg !in pkgs) {
                        pkgs.add(pkg)
                    }
                }
            }
            result.add(
                AppGroup(
                    id = id,
                    name = name,
                    isBuiltIn = isBuiltIn,
                    enabled = enabled,
                    packageNames = pkgs
                )
            )
        }
        return result
    }
}

