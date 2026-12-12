package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.card.MaterialCardView

/**
 * Membangun panel toolbar Mode Edit dan panel pengaturan tombol di atas overlay
 * sehingga pengguna bisa menambah, menghapus, mengubah fungsi, ukuran, dan transparansi
 * langsung di atas layar game.
 */
object ControllerEditorPanelView {

    @SuppressLint("ClickableViewAccessibility")
    fun createToolbarView(
        baseContext: Context,
        onAddClicked: () -> Unit,
        onConfigClicked: () -> Unit,
        onDeleteClicked: () -> Unit,
        onScaleClicked: () -> Unit,
        onDoneClicked: () -> Unit,
        onDragToolbar: (Float, Float) -> Unit
    ): Pair<View, (Boolean) -> Unit> {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(6).toFloat()
            setCardBackgroundColor(Color.parseColor("#EE1C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val hScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val dragHandle = TextView(ctx).apply {
            text = "⋮⋮"
            setTextColor(Color.parseColor("#AAFFFFFF"))
            textSize = 16f
            setPadding(dp(4), dp(8), dp(6), dp(8))
        }
        var lastX = 0f
        var lastY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    lastX = event.rawX
                    lastY = event.rawY
                    onDragToolbar(dx, dy)
                    true
                }
                else -> true
            }
        }
        row.addView(dragHandle)

        fun makeActionBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
            return Button(ctx).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(38)
                minimumHeight = dp(38)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                setOnClickListener { onClick() }
            }
        }

        val btnAdd = makeActionBtn("+ Tambah", "#3E91FF", onAddClicked)
        val btnConfig = makeActionBtn("Atur", "#2C2C2E", onConfigClicked)
        val btnDelete = makeActionBtn("Hapus", "#B91C1C", onDeleteClicked)
        val btnScale = makeActionBtn("Skala", "#0F766E", onScaleClicked)
        val btnDone = makeActionBtn("Selesai", "#15803D", onDoneClicked)

        val btnMargin = dp(3)
        for (b in listOf(btnAdd, btnConfig, btnDelete, btnScale, btnDone)) {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = btnMargin
                marginEnd = btnMargin
            }
            row.addView(b, lp)
        }

        hScroll.addView(row)
        card.addView(hScroll)

        val updateSelectionState: (Boolean) -> Unit = { hasSelection ->
            btnConfig.isEnabled = hasSelection
            btnConfig.alpha = if (hasSelection) 1f else 0.45f
            btnDelete.isEnabled = hasSelection
            btnDelete.alpha = if (hasSelection) 1f else 0.45f
        }
        updateSelectionState(false)

        return Pair(card, updateSelectionState)
    }

    fun createButtonConfigPanel(
        baseContext: Context,
        initialConfig: ControllerButtonConfig,
        onConfigChanged: (ControllerButtonConfig) -> Unit,
        onDelete: (String) -> Unit,
        onClose: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var working = initialConfig
        var isBinding = true
        val finalizePendingEdits = ArrayList<() -> Unit>()

        fun hideKeyboard(v: View) {
            try {
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
        }

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val scroll = ScrollView(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val tvHeader = TextView(ctx).apply {
            text = "Atur Tombol: ${working.label}"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
        }
        root.addView(tvHeader)

        fun updateAndNotify(updated: ControllerButtonConfig) {
            val autoLabel = ControllerKeyCatalog.buildDefaultLabel(
                updated.actionType,
                updated.keyCode,
                updated.useCtrl,
                updated.useShift,
                updated.useAlt
            )
            working = updated.copy(label = autoLabel)
            tvHeader.text = "Atur Tombol: ${working.label}"
            onConfigChanged(working)
        }

        // Tipe aksi: Keyboard / Klik Kiri / Klik Kanan
        val tvTypeLabel = TextView(ctx).apply {
            text = "Fungsi Tombol"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(tvTypeLabel)

        val typeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val typeButtons = mutableMapOf<ControllerActionType, Button>()
        val keyboardSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun refreshTypeHighlight() {
            for ((t, b) in typeButtons) {
                val active = (t == working.actionType)
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(if (active) "#3E91FF" else "#2C2C2E"))
                }
            }
            keyboardSection.visibility =
                if (working.actionType == ControllerActionType.KEYBOARD) View.VISIBLE else View.GONE
        }

        val types = listOf(
            ControllerActionType.KEYBOARD to "Keyboard",
            ControllerActionType.MOUSE_LEFT to "Klik Kiri",
            ControllerActionType.MOUSE_RIGHT to "Klik Kanan"
        )
        for ((type, title) in types) {
            val btn = Button(ctx).apply {
                text = title
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(38)
                minimumHeight = dp(38)
                setOnClickListener {
                    if (!isBinding && working.actionType != type) {
                        updateAndNotify(working.copy(actionType = type))
                        refreshTypeHighlight()
                    }
                }
            }
            typeButtons[type] = btn
            typeRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
            )
        }
        root.addView(typeRow)

        // Bagian Keyboard (Modifier + Tombol Utama)
        val modLabel = TextView(ctx).apply {
            text = "Kombinasi Modifier (opsional)"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
        }
        keyboardSection.addView(modLabel)

        val modRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cbCtrl = CheckBox(ctx).apply {
            text = "Ctrl"
            setTextColor(Color.WHITE)
            isChecked = working.useCtrl
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useCtrl = checked))
            }
        }
        val cbShift = CheckBox(ctx).apply {
            text = "Shift"
            setTextColor(Color.WHITE)
            isChecked = working.useShift
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useShift = checked))
            }
        }
        val cbAlt = CheckBox(ctx).apply {
            text = "Alt"
            setTextColor(Color.WHITE)
            isChecked = working.useAlt
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useAlt = checked))
            }
        }
        modRow.addView(cbCtrl)
        modRow.addView(cbShift)
        modRow.addView(cbAlt)
        keyboardSection.addView(modRow)

        val keyLabel = TextView(ctx).apply {
            text = "Tombol Keyboard"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(6), 0, dp(4))
        }
        keyboardSection.addView(keyLabel)

        val keyNames = ControllerKeyCatalog.allKeys.map { it.label }
        val spinner = Spinner(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            val adapter = object : ArrayAdapter<String>(
                ctx,
                android.R.layout.simple_spinner_item,
                keyNames
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent) as TextView
                    v.setTextColor(Color.WHITE)
                    v.textSize = 13f
                    v.setPadding(dp(10), dp(8), dp(10), dp(8))
                    return v
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getDropDownView(position, convertView, parent) as TextView
                    v.setTextColor(Color.WHITE)
                    v.setBackgroundColor(Color.parseColor("#242428"))
                    v.textSize = 14f
                    v.setPadding(dp(12), dp(10), dp(12), dp(10))
                    return v
                }
            }
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            this.adapter = adapter
            setSelection(ControllerKeyCatalog.indexOfKeyCode(working.keyCode))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (isBinding) return
                    val chosen = ControllerKeyCatalog.allKeys.getOrNull(pos) ?: return
                    if (chosen.androidKeyCode != working.keyCode) {
                        updateAndNotify(working.copy(keyCode = chosen.androidKeyCode))
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        keyboardSection.addView(
            spinner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42))
        )
        root.addView(keyboardSection)
        refreshTypeHighlight()

        // Ukuran Tombol: kolom angka custom (40-400 dp) + slider cepat (40-120 dp)
        val sizeHeaderRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        val tvSize = TextView(ctx).apply {
            text = "Ukuran (${ControllerButtonConfig.MIN_SIZE_DP}–${ControllerButtonConfig.MAX_SIZE_DP} dp)"
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        sizeHeaderRow.addView(
            tvSize,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        var isSyncingSize = false
        lateinit var seekSize: SeekBar
        val etSizeNumber = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(working.sizeDp.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setSelectAllOnFocus(true)
            minWidth = dp(68)
            minHeight = dp(38)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }

        fun applySizeDp(newSize: Int, updateFieldText: Boolean) {
            val clamped = newSize.coerceIn(
                ControllerButtonConfig.MIN_SIZE_DP,
                ControllerButtonConfig.MAX_SIZE_DP
            )
            isSyncingSize = true
            if (updateFieldText && etSizeNumber.text?.toString() != clamped.toString()) {
                etSizeNumber.setText(clamped.toString())
                etSizeNumber.setSelection(etSizeNumber.text.length)
            }
            seekSize.progress = (clamped - ControllerButtonConfig.MIN_SIZE_DP).coerceIn(0, seekSize.max)
            isSyncingSize = false
            if (!isBinding && working.sizeDp != clamped) {
                working = working.copy(sizeDp = clamped)
                onConfigChanged(working)
            }
        }

        fun commitSizeFieldValue() {
            val parsed = etSizeNumber.text?.toString()?.trim()?.toIntOrNull()
            val clamped = (parsed ?: working.sizeDp).coerceIn(
                ControllerButtonConfig.MIN_SIZE_DP,
                ControllerButtonConfig.MAX_SIZE_DP
            )
            applySizeDp(clamped, updateFieldText = true)
        }
        finalizePendingEdits.add(::commitSizeFieldValue)

        etSizeNumber.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitSizeFieldValue()
                v.clearFocus()
                hideKeyboard(v)
                true
            } else {
                false
            }
        }
        etSizeNumber.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                commitSizeFieldValue()
            }
        }
        etSizeNumber.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingSize || isBinding) return
                val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                if (parsed in ControllerButtonConfig.MIN_SIZE_DP..ControllerButtonConfig.MAX_SIZE_DP) {
                    applySizeDp(parsed, updateFieldText = false)
                }
            }
        })

        sizeHeaderRow.addView(
            etSizeNumber,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        )
        sizeHeaderRow.addView(
            TextView(ctx).apply {
                text = "dp"
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
            }
        )
        root.addView(sizeHeaderRow)

        seekSize = SeekBar(ctx).apply {
            max = ControllerButtonConfig.SLIDER_MAX_SIZE_DP - ControllerButtonConfig.MIN_SIZE_DP
            progress = (working.sizeDp - ControllerButtonConfig.MIN_SIZE_DP).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isSyncingSize || isBinding) return
                    val newSize = ControllerButtonConfig.MIN_SIZE_DP + prog
                    applySizeDp(newSize, updateFieldText = true)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(seekSize)

        // Slider Transparansi
        val tvAlpha = TextView(ctx).apply {
            text = "Transparansi (Opasitas): ${working.alphaPercent}%"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, dp(8), 0, dp(2))
        }
        root.addView(tvAlpha)

        val seekAlpha = SeekBar(ctx).apply {
            max = ControllerButtonConfig.MAX_ALPHA_PERCENT - ControllerButtonConfig.MIN_ALPHA_PERCENT
            progress = (working.alphaPercent - ControllerButtonConfig.MIN_ALPHA_PERCENT).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isBinding) return
                    val newAlpha = ControllerButtonConfig.MIN_ALPHA_PERCENT + prog
                    tvAlpha.text = "Transparansi (Opasitas): $newAlpha%"
                    working = working.copy(alphaPercent = newAlpha)
                    onConfigChanged(working)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(seekAlpha)

        // Tombol Bawah: Hapus & Tutup
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val btnDelete = Button(ctx).apply {
            text = "Hapus Tombol"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#B91C1C"))
            }
            setOnClickListener {
                hideKeyboard(this)
                onDelete(working.id)
            }
        }
        val btnClose = Button(ctx).apply {
            text = "Tutup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener {
                finalizePendingEdits.forEach { it() }
                hideKeyboard(this)
                onClose()
            }
        }
        footer.addView(
            btnDelete,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6) }
        )
        root.addView(footer)

        scroll.addView(root)
        card.addView(scroll)
        isBinding = false
        return card
    }

    fun createGlobalScalePanel(
        baseContext: Context,
        initialScalePercent: Int,
        onScaleChanged: (Int) -> Unit,
        onClose: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val minScale = ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT
        val maxScale = ControllerConfigStore.MAX_BUTTON_SCALE_PERCENT
        var workingScale = initialScalePercent.coerceIn(minScale, maxScale)
        var isBinding = true
        var isSyncing = false

        fun hideKeyboard(v: View) {
            try {
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
        }

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val tvHeader = TextView(ctx).apply {
            text = "Skala Semua Tombol"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
        }
        root.addView(tvHeader)

        val tvSubtitle = TextView(ctx).apply {
            text = "Mengubah ukuran seluruh tombol controller (50%–300%)"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(10))
        }
        root.addView(tvSubtitle)

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvLabel = TextView(ctx).apply {
            text = "Skala"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        headerRow.addView(
            tvLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        lateinit var seekScale: SeekBar
        val etScale = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(workingScale.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setSelectAllOnFocus(true)
            minWidth = dp(68)
            minHeight = dp(38)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }

        fun applyScale(newScale: Int, updateField: Boolean) {
            val clamped = newScale.coerceIn(minScale, maxScale)
            workingScale = clamped
            isSyncing = true
            if (updateField && etScale.text?.toString() != clamped.toString()) {
                etScale.setText(clamped.toString())
                etScale.setSelection(etScale.text.length)
            }
            seekScale.progress = clamped - minScale
            isSyncing = false
            if (!isBinding) {
                onScaleChanged(clamped)
            }
        }

        fun commitField() {
            val parsed = etScale.text?.toString()?.trim()?.toIntOrNull()
            val clamped = (parsed ?: workingScale).coerceIn(minScale, maxScale)
            applyScale(clamped, updateField = true)
        }

        etScale.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitField()
                v.clearFocus()
                hideKeyboard(v)
                true
            } else {
                false
            }
        }
        etScale.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                commitField()
            }
        }
        etScale.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isSyncing || isBinding) return
                val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                if (parsed in minScale..maxScale) {
                    applyScale(parsed, updateField = false)
                }
            }
        })

        headerRow.addView(
            etScale,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        )
        headerRow.addView(
            TextView(ctx).apply {
                text = "%"
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
            }
        )
        root.addView(headerRow)

        seekScale = SeekBar(ctx).apply {
            max = maxScale - minScale
            progress = (workingScale - minScale).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isSyncing || isBinding) return
                    applyScale(minScale + prog, updateField = true)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(
            seekScale,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val btnReset = Button(ctx).apply {
            text = "Reset 100%"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            setOnClickListener {
                applyScale(ControllerConfigStore.DEFAULT_BUTTON_SCALE_PERCENT, updateField = true)
            }
        }
        val btnClose = Button(ctx).apply {
            text = "Tutup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener {
                commitField()
                hideKeyboard(this)
                onClose()
            }
        }
        footer.addView(
            btnReset,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6) }
        )
        root.addView(footer)

        card.addView(root)
        isBinding = false
        return card
    }

    fun createAddElementChooserPanel(
        baseContext: Context,
        onAddButton: () -> Unit,
        onAddJoystick: () -> Unit,
        onCancel: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val card = MaterialCardView(ctx).apply {
            radius = dp(20).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val title = TextView(ctx).apply {
            text = "Tambah Elemen Controller"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(title)

        fun makeChoiceButton(label: String, bgHex: String, onClick: () -> Unit): Button {
            return Button(ctx).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(48)
                minimumHeight = dp(48)
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                setOnClickListener { onClick() }
            }
        }

        val btnAddButton = makeChoiceButton("+ Tombol (Keyboard / Klik)", "#3E91FF", onAddButton)
        root.addView(
            btnAddButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        val btnAddJoystick = makeChoiceButton("+ Joystick WASD", "#0284C7", onAddJoystick)
        root.addView(
            btnAddJoystick,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        val btnCancel = makeChoiceButton("Batal", "#2C2C2E", onCancel)
        root.addView(
            btnCancel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        card.addView(root)
        return card
    }

    fun createJoystickConfigPanel(
        baseContext: Context,
        initialConfig: ControllerJoystickConfig,
        onConfigChanged: (ControllerJoystickConfig) -> Unit,
        onDelete: (String) -> Unit,
        onClose: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var working = initialConfig
        var isBinding = true
        val finalizePendingEdits = ArrayList<() -> Unit>()

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val scroll = ScrollView(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val tvHeader = TextView(ctx).apply {
            text = "Atur Joystick WASD"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
        }
        root.addView(tvHeader)

        fun hideKeyboard(v: View) {
            try {
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
        }

        fun updateWorking(updated: ControllerJoystickConfig) {
            working = updated
            onConfigChanged(updated)
        }

        // Mode Joystick: Tetap vs Mengambang
        val tvModeLabel = TextView(ctx).apply {
            text = "Mode Joystick"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(tvModeLabel)

        val modeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modeButtons = mutableMapOf<ControllerJoystickMode, Button>()
        val floatingAreaSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun refreshModeUi() {
            for ((m, b) in modeButtons) {
                val active = (m == working.mode)
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(if (active) "#3E91FF" else "#2C2C2E"))
                }
            }
            floatingAreaSection.visibility =
                if (working.mode == ControllerJoystickMode.FLOATING) View.VISIBLE else View.GONE
        }

        val modeEntries = listOf(
            ControllerJoystickMode.FIXED to "Tetap",
            ControllerJoystickMode.FLOATING to "Mengambang"
        )
        for ((mode, title) in modeEntries) {
            val btn = Button(ctx).apply {
                text = title
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(40)
                minimumHeight = dp(40)
                setOnClickListener {
                    if (!isBinding && working.mode != mode) {
                        updateWorking(working.copy(mode = mode))
                        refreshModeUi()
                    }
                }
            }
            modeButtons[mode] = btn
            modeRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
            )
        }
        root.addView(modeRow)

        fun addNumericSliderControl(
            parent: LinearLayout,
            label: String,
            unit: String,
            minVal: Int,
            maxVal: Int,
            initialVal: Int,
            onValueChanged: (Int) -> Unit
        ) {
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(2))
            }
            val tvTitle = TextView(ctx).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 12f
            }
            headerRow.addView(
                tvTitle,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            var isSyncing = false
            lateinit var seekBar: SeekBar
            val etNumber = EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                imeOptions = EditorInfo.IME_ACTION_DONE
                setText(initialVal.toString())
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#88FFFFFF"))
                textSize = 13f
                gravity = Gravity.CENTER
                setSelectAllOnFocus(true)
                minWidth = dp(64)
                minHeight = dp(38)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#2C2C2E"))
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
            }

            fun commitFieldValue() {
                val parsed = etNumber.text?.toString()?.trim()?.toIntOrNull()
                val clamped = (parsed ?: minVal).coerceIn(minVal, maxVal)
                isSyncing = true
                if (etNumber.text?.toString() != clamped.toString()) {
                    etNumber.setText(clamped.toString())
                    etNumber.setSelection(etNumber.text.length)
                }
                seekBar.progress = clamped - minVal
                isSyncing = false
                if (!isBinding) {
                    onValueChanged(clamped)
                }
            }
            finalizePendingEdits.add(::commitFieldValue)

            etNumber.setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitFieldValue()
                    v.clearFocus()
                    hideKeyboard(v)
                    true
                } else {
                    false
                }
            }
            etNumber.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    commitFieldValue()
                }
            }
            etNumber.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isSyncing || isBinding) return
                    val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                    if (parsed in minVal..maxVal) {
                        isSyncing = true
                        seekBar.progress = parsed - minVal
                        isSyncing = false
                        onValueChanged(parsed)
                    }
                }
            })

            headerRow.addView(
                etNumber,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(4)
                }
            )
            val tvUnit = TextView(ctx).apply {
                text = unit
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
            }
            headerRow.addView(tvUnit)
            parent.addView(headerRow)

            seekBar = SeekBar(ctx).apply {
                max = (maxVal - minVal).coerceAtLeast(1)
                progress = (initialVal - minVal).coerceIn(0, max)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                        if (!fromUser || isSyncing || isBinding) return
                        val newVal = minVal + prog
                        isSyncing = true
                        etNumber.setText(newVal.toString())
                        etNumber.setSelection(etNumber.text.length)
                        isSyncing = false
                        onValueChanged(newVal)
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            parent.addView(seekBar)
        }

        // Zona Mati (default 20%)
        addNumericSliderControl(
            parent = root,
            label = "Zona Mati",
            unit = "%",
            minVal = ControllerJoystickConfig.MIN_DEADZONE_PERCENT,
            maxVal = ControllerJoystickConfig.MAX_DEADZONE_PERCENT,
            initialVal = working.deadzonePercent
        ) { v ->
            updateWorking(working.copy(deadzonePercent = v))
        }

        // Ukuran Joystick (kolom angka custom)
        addNumericSliderControl(
            parent = root,
            label = "Ukuran Joystick",
            unit = "dp",
            minVal = ControllerJoystickConfig.MIN_SIZE_DP,
            maxVal = ControllerJoystickConfig.MAX_SIZE_DP,
            initialVal = working.sizeDp
        ) { v ->
            updateWorking(working.copy(sizeDp = v))
        }

        // Transparansi (kolom angka custom)
        addNumericSliderControl(
            parent = root,
            label = "Transparansi (Opasitas)",
            unit = "%",
            minVal = ControllerJoystickConfig.MIN_ALPHA_PERCENT,
            maxVal = ControllerJoystickConfig.MAX_ALPHA_PERCENT,
            initialVal = working.alphaPercent
        ) { v ->
            updateWorking(working.copy(alphaPercent = v))
        }

        // Pengaturan Ukuran Area Sentuh Mengambang
        val tvAreaTitle = TextView(ctx).apply {
            text = "Ukuran Area Sentuh Mengambang"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        }
        floatingAreaSection.addView(tvAreaTitle)

        addNumericSliderControl(
            parent = floatingAreaSection,
            label = "Lebar Area",
            unit = "dp",
            minVal = ControllerJoystickConfig.MIN_AREA_SIZE_DP,
            maxVal = ControllerJoystickConfig.MAX_AREA_SIZE_DP,
            initialVal = working.areaWidthDp
        ) { v ->
            updateWorking(working.copy(areaWidthDp = v))
        }

        addNumericSliderControl(
            parent = floatingAreaSection,
            label = "Tinggi Area",
            unit = "dp",
            minVal = ControllerJoystickConfig.MIN_AREA_SIZE_DP,
            maxVal = ControllerJoystickConfig.MAX_AREA_SIZE_DP,
            initialVal = working.areaHeightDp
        ) { v ->
            updateWorking(working.copy(areaHeightDp = v))
        }
        root.addView(floatingAreaSection)
        refreshModeUi()

        // Opsi sentuh joystick menyentuh ujung = tahan terus
        val cbEdgeLock = CheckBox(ctx).apply {
            text = "Sentuh joystick menyentuh ujung = tahan terus"
            setTextColor(Color.WHITE)
            textSize = 12f
            isChecked = working.edgeLockEnabled
            setPadding(0, dp(8), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) {
                    updateWorking(working.copy(edgeLockEnabled = checked))
                }
            }
        }
        root.addView(cbEdgeLock)

        // Tombol Bawah: Hapus & Tutup
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnDelete = Button(ctx).apply {
            text = "Hapus Joystick"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#B91C1C"))
            }
            setOnClickListener {
                hideKeyboard(this)
                onDelete(working.id)
            }
        }
        val btnClose = Button(ctx).apply {
            text = "Tutup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener {
                finalizePendingEdits.forEach { it() }
                hideKeyboard(this)
                onClose()
            }
        }
        footer.addView(
            btnDelete,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(6) }
        )
        root.addView(footer)

        scroll.addView(root)
        card.addView(scroll)
        isBinding = false
        return card
    }
}
