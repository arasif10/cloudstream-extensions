package recloudstream.moviebox

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieBoxPlugin : Plugin() {
    override fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        loadPreferences(prefs)
        openSettings = { ctx -> showSettings(ctx, prefs) }
        registerMainAPI(MovieBoxProvider())
    }

    private fun loadPreferences(prefs: SharedPreferences) {
        val savedLanguages = prefs.getString(KEY_LANGUAGES, "").orEmpty()
            .split(",")
            .filter { it.isNotBlank() }
        val legacy = prefs.getString(KEY_LANGUAGE, "").orEmpty()
        MovieBoxProvider.languageOrder = when {
            savedLanguages.isNotEmpty() -> savedLanguages
            legacy.isNotBlank() -> listOf(legacy) +
                MovieBoxProvider.defaultLanguageOrder.filter { it != legacy }
            else -> emptyList()
        }
        MovieBoxProvider.preferredHost = prefs.getString(KEY_HOST, "").orEmpty()
        MovieBoxProvider.hiddenSections = prefs.getString(KEY_SECTIONS, "").orEmpty()
            .split(",")
            .filter { it.isNotBlank() }
            .toSet()
        val order = prefs.getString(KEY_ORDER, "").orEmpty()
            .split(",")
            .filter { it.isNotBlank() }
        MovieBoxProvider.sectionOrder =
            if (order.isEmpty()) MovieBoxProvider.defaultSections.map { it.first } else order
    }

    private fun showSettings(context: Context, prefs: SharedPreferences) {
        lateinit var mainDialog: AlertDialog
        lateinit var manageDialog: AlertDialog
        lateinit var hostDialog: AlertDialog
        lateinit var languageDialog: AlertDialog
        lateinit var openMain: () -> Unit
        lateinit var openManage: () -> Unit
        lateinit var openHost: () -> Unit
        lateinit var openLanguages: () -> Unit

        val width = (context.resources.displayMetrics.widthPixels * 0.92f).toInt()
        openMain = {
            mainDialog = AlertDialog.Builder(context)
                .setView(buildMainPanel(context, prefs, {
                    mainDialog.dismiss()
                    openManage()
                }, {
                    mainDialog.dismiss()
                }, {
                    mainDialog.dismiss()
                    openHost()
                }, {
                    mainDialog.dismiss()
                    openLanguages()
                }))
                .create()
            mainDialog.setOnShowListener {
                mainDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                mainDialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            mainDialog.show()
            mainDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            mainDialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        openHost = {
            hostDialog = AlertDialog.Builder(context)
                .setView(buildHostPanel(context, prefs, {
                    hostDialog.dismiss()
                    openMain()
                }))
                .create()
            hostDialog.setOnShowListener {
                hostDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                hostDialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            hostDialog.show()
            hostDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            hostDialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        openLanguages = {
            languageDialog = AlertDialog.Builder(context)
                .setView(buildLanguagePanel(context, prefs, {
                    languageDialog.dismiss()
                    openMain()
                }, {
                    loadPreferences(prefs)
                    languageDialog.dismiss()
                    openMain()
                }))
                .create()
            val height = (context.resources.displayMetrics.heightPixels * 0.85f).toInt()
            languageDialog.setOnShowListener {
                languageDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                languageDialog.window?.setLayout(width, height)
            }
            languageDialog.show()
            languageDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            languageDialog.window?.setLayout(width, height)
        }
        openManage = {
            manageDialog = AlertDialog.Builder(context)
                .setView(buildManagePanel(context, prefs, {
                    manageDialog.dismiss()
                    openMain()
                }, {
                    loadPreferences(prefs)
                    manageDialog.dismiss()
                    openMain()
                }))
                .create()
            val height = (context.resources.displayMetrics.heightPixels * 0.88f).toInt()
            manageDialog.setOnShowListener {
                manageDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                manageDialog.window?.setLayout(width, height)
            }
            manageDialog.show()
            manageDialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            manageDialog.window?.setLayout(width, height)
        }

        openMain()
    }

    // ============================== Main settings ==============================

    private fun buildMainPanel(
        context: Context,
        prefs: SharedPreferences,
        openManage: () -> Unit,
        close: () -> Unit,
        openHost: () -> Unit,
        openLanguages: () -> Unit,
    ): View {
        val root = panelLayout(context)
        val half = (context.resources.displayMetrics.density * 28).toInt()

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(half, half, half, 8)
        }
        header.addView(TextView(context).apply {
            text = "MovieBox Settings"
            textSize = 22f
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(context).apply {
            text = "\u2713 Save"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 22)
            setPadding(half / 2, 9, half / 2, 9)
            isClickable = true
            setOnClickListener { close() }
        })
        root.addView(header)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(half, 0, half, half)
        }
        root.addView(body, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        body.addView(sectionLabel(context, "API Host"))
        val host = MovieBoxProvider.preferredHost
            .takeIf { it.isNotBlank() }
            ?.removePrefix("https://")
            ?: MovieBoxProvider.hostOptions.firstOrNull()?.first
            ?: "Default"
        body.addView(cardRow(context, "\uD83C\uDF10", "API Host", "Current: $host") {
            openHost()
        })

        body.addView(sectionLabel(context, "Home Sections"))
        body.addView(cardRow(
            context,
            "\uD83C\uDF7F",
            "Manage Sections",
            "Reorder and show/hide home sections",
        ) {
            openManage()
        })

        body.addView(sectionLabel(context, "Audio Languages"))
        val topLanguages = MovieBoxProvider.audioOptions
            .drop(1)
            .firstOrNull { it.second == MovieBoxProvider.orderedLanguages().firstOrNull() }
            ?.first
            ?: "Hindi"
        body.addView(cardRow(
            context,
            "\uD83C\uDFA7",
            "Language Priority",
            "$topLanguages first \u00b7 reorder audio languages",
        ) {
            openLanguages()
        })
        return root
    }

    // ============================== Manage sections ==============================

    private fun buildManagePanel(
        context: Context,
        prefs: SharedPreferences,
        onBack: () -> Unit,
        onSaved: () -> Unit,
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val order = MovieBoxProvider.orderedSections().toMutableList()
        val hidden = MovieBoxProvider.hiddenSections.toMutableSet()

        val root = panelLayout(context)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(18), dp(20), dp(6))
        }
        header.addView(TextView(context).apply {
            text = "\u2039"
            textSize = 30f
            setTextColor(TEXT)
            setPadding(dp(8), 0, dp(12), dp(4))
            isClickable = true
            setOnClickListener { onBack() }
        })
        header.addView(TextView(context).apply {
            text = "Manage Sections"
            textSize = 20f
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        root.addView(TextView(context).apply {
            text = "Untick to hide, use the arrows to reorder. Save applies on the home page."
            textSize = 12f
            setTextColor(MUTED)
            setPadding(dp(24), 0, dp(24), dp(10))
        })

        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun render() {
            list.removeAllViews()
            order.forEachIndexed { index, section ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }
                val check = CheckBox(context).apply {
                    isChecked = section.first !in hidden
                    buttonTintList = ColorStateList.valueOf(ACCENT)
                    contentDescription = section.first
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) hidden.remove(section.first) else hidden.add(section.first)
                    }
                }
                row.addView(check, LinearLayout.LayoutParams(dp(40), dp(40)))
                row.addView(TextView(context).apply {
                    text = section.first
                    textSize = 14f
                    setTextColor(TEXT)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(arrow(context, "\u25B2", index > 0) {
                    if (index > 0) {
                        val item = order.removeAt(index)
                        order.add(index - 1, item)
                        render()
                    }
                })
                row.addView(arrow(context, "\u25BC", index < order.lastIndex) {
                    if (index < order.lastIndex) {
                        val item = order.removeAt(index)
                        order.add(index + 1, item)
                        render()
                    }
                })
                list.addView(row)
                list.addView(View(context).apply {
                    setBackgroundColor(DIVIDER)
                }, LinearLayout.LayoutParams(-1, 1))
            }
        }
        render()

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(10), dp(24), dp(24))
        }
        actions.addView(TextView(context).apply {
            text = "Reset to Default"
            textSize = 14f
            setTextColor(MUTED)
            setPadding(0, dp(12), 0, dp(12))
            isClickable = true
            setOnClickListener {
                order.clear()
                order.addAll(MovieBoxProvider.defaultSections)
                hidden.clear()
                render()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(TextView(context).apply {
            text = "Save"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 22)
            setPadding(dp(32), dp(10), dp(32), dp(10))
            isClickable = true
            setOnClickListener {
                prefs.edit()
                    .putString(KEY_ORDER, order.joinToString(",") { it.first })
                    .putString(KEY_SECTIONS, hidden.joinToString(","))
                    .apply()
                MovieBoxProvider.sectionOrder = order.map { it.first }
                MovieBoxProvider.hiddenSections = hidden
                onSaved()
            }
        })
        root.addView(actions)
        return root
    }

    // ============================== Language priority ==============================

    private fun buildLanguagePanel(
        context: Context,
        prefs: SharedPreferences,
        onBack: () -> Unit,
        onSaved: () -> Unit,
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val labels = MovieBoxProvider.audioOptions.drop(1).associate { it.second to it.first }
        fun labelOf(value: String): String =
            labels[value] ?: value.replaceFirstChar { it.uppercase() }

        val order = MovieBoxProvider.orderedLanguages()
            .map { labelOf(it) to it }
            .toMutableList()

        val root = panelLayout(context)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(18), dp(20), dp(6))
        }
        header.addView(TextView(context).apply {
            text = "\u2039"
            textSize = 30f
            setTextColor(TEXT)
            setPadding(dp(8), 0, dp(12), dp(4))
            isClickable = true
            setOnClickListener { onBack() }
        })
        header.addView(TextView(context).apply {
            text = "Audio Language Priority"
            textSize = 20f
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        root.addView(TextView(context).apply {
            text = "Use the arrows to reorder. The first language is preferred on cards and in playback."
            textSize = 12f
            setTextColor(MUTED)
            setPadding(dp(24), 0, dp(24), dp(10))
        })

        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun render() {
            list.removeAllViews()
            order.forEachIndexed { index, language ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(8), dp(8), dp(8))
                }
                row.addView(TextView(context).apply {
                    text = "${index + 1}."
                    textSize = 13f
                    setTextColor(MUTED)
                }, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(TextView(context).apply {
                    text = language.first
                    textSize = 15f
                    setTextColor(TEXT)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(arrow(context, "\u25B2", index > 0) {
                    if (index > 0) {
                        val item = order.removeAt(index)
                        order.add(index - 1, item)
                        render()
                    }
                })
                row.addView(arrow(context, "\u25BC", index < order.lastIndex) {
                    if (index < order.lastIndex) {
                        val item = order.removeAt(index)
                        order.add(index + 1, item)
                        render()
                    }
                })
                list.addView(row)
                list.addView(View(context).apply {
                    setBackgroundColor(DIVIDER)
                }, LinearLayout.LayoutParams(-1, 1))
            }
        }
        render()

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(10), dp(24), dp(24))
        }
        actions.addView(TextView(context).apply {
            text = "Reset to Default"
            textSize = 14f
            setTextColor(MUTED)
            setPadding(0, dp(12), 0, dp(12))
            isClickable = true
            setOnClickListener {
                order.clear()
                order.addAll(MovieBoxProvider.defaultLanguageOrder.map { labelOf(it) to it })
                render()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(TextView(context).apply {
            text = "Save"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 22)
            setPadding(dp(32), dp(10), dp(32), dp(10))
            isClickable = true
            setOnClickListener {
                val values = order.map { it.second }
                prefs.edit().putString(KEY_LANGUAGES, values.joinToString(",")).apply()
                MovieBoxProvider.languageOrder = values
                onSaved()
            }
        })
        root.addView(actions)
        return root
    }

    // ============================== Host picker ==============================

    private fun buildHostPanel(
        context: Context,
        prefs: SharedPreferences,
        onBack: () -> Unit,
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val options = MovieBoxProvider.hostOptions
        var selected = MovieBoxProvider.preferredHost
            .takeIf { it.isNotBlank() }
            ?: options.firstOrNull()?.second.orEmpty()

        val root = panelLayout(context)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(18), dp(20), dp(6))
        }
        header.addView(TextView(context).apply {
            text = "\u2039"
            textSize = 30f
            setTextColor(TEXT)
            setPadding(dp(8), 0, dp(12), dp(4))
            isClickable = true
            setOnClickListener { onBack() }
        })
        header.addView(TextView(context).apply {
            text = "Select API Host"
            textSize = 20f
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(context).apply {
            text = "\u2713 Save"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(ACCENT, 22)
            setPadding(dp(20), dp(9), dp(20), dp(9))
            isClickable = true
            setOnClickListener { onBack() }
        })
        root.addView(header)

        root.addView(TextView(context).apply {
            text = "Select the MovieBox API host \u2014 applies immediately."
            textSize = 13f
            setTextColor(MUTED)
            setPadding(dp(24), 0, dp(24), dp(8))
        })

        val scroll = ScrollView(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), dp(8))
        }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun render() {
            list.removeAllViews()
            options.forEach { (label, url) ->
                val isSelected = url == selected
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(14), dp(4), dp(14))
                    isClickable = true
                    setOnClickListener {
                        selected = url
                        prefs.edit().putString(KEY_HOST, url).apply()
                        MovieBoxProvider.preferredHost = url
                        render()
                    }
                }
                row.addView(TextView(context).apply {
                    text = if (isSelected) "\u25C9" else "\u25CB"
                    textSize = 22f
                    setTextColor(if (isSelected) ACCENT else MUTED)
                }, LinearLayout.LayoutParams(dp(40), dp(40)))
                row.addView(TextView(context).apply {
                    text = label
                    textSize = 17f
                    setTextColor(TEXT)
                    setPadding(dp(8), 0, 0, 0)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                list.addView(row)
            }
        }
        render()
        return root
    }

    // ============================== Small view helpers ==============================

    private fun panelLayout(context: Context): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(BG, 18)
            clipToOutline = true
        }

    private fun sectionLabel(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(MUTED)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(4, 20, 0, 8)
        }

    private fun cardRow(
        context: Context,
        icon: String,
        title: String,
        subtitle: String,
        onClick: () -> Unit,
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(CARD, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(TextView(context).apply {
            text = icon
            textSize = 20f
            gravity = Gravity.CENTER
            background = rounded(0xFF2A3150.toInt(), 10)
        }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })

        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(context).apply {
            text = title
            textSize = 16f
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        })
        labels.addView(TextView(context).apply {
            text = subtitle
            textSize = 12f
            setTextColor(MUTED)
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(context).apply {
            text = "\u203A"
            textSize = 24f
            setTextColor(MUTED)
        })
        return row.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
        }
    }

    private fun arrow(context: Context, symbol: String, enabled: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = symbol
            textSize = 14f
            setTextColor(if (enabled) ACCENT else 0xFF3A3A44.toInt())
            gravity = Gravity.CENTER
            setPadding(12, 12, 12, 12)
            isClickable = enabled
            if (enabled) setOnClickListener { onClick() }
        }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusDp * 3f
        }

    private companion object {
        const val PREFS = "MovieBox"
        const val KEY_LANGUAGE = "preferred_language"
        const val KEY_HOST = "preferred_host"
        const val KEY_SECTIONS = "hidden_sections"
        const val KEY_ORDER = "section_order"
        const val KEY_LANGUAGES = "language_order"

        val BG = Color.rgb(18, 18, 24)
        val CARD = Color.rgb(30, 30, 38)
        val TEXT = Color.WHITE
        val MUTED = Color.rgb(154, 154, 165)
        val ACCENT = Color.rgb(108, 143, 247)
        val DIVIDER = Color.rgb(42, 42, 51)
    }
}
