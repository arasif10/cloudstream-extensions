package recloudstream.moviebox

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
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
        MovieBoxProvider.preferredLanguage = prefs.getString(KEY_LANGUAGE, "").orEmpty()
        MovieBoxProvider.preferredHost = prefs.getString(KEY_HOST, "").orEmpty()
        MovieBoxProvider.hiddenSections = prefs.getString(KEY_SECTIONS, "").orEmpty()
            .split(",")
            .filter { it.isNotBlank() }
            .toSet()
    }

    private fun showSettings(context: Context, prefs: SharedPreferences) {
        lateinit var dialog: AlertDialog
        val view = buildSettingsView(context, prefs) { open ->
            dialog.dismiss()
            open()
        }
        dialog = AlertDialog.Builder(context)
            .setTitle("MovieBox Settings")
            .setView(view)
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    private fun buildSettingsView(
        context: Context,
        prefs: SharedPreferences,
        onAction: ((() -> Unit) -> Unit),
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val primary = themeColor(context, android.R.attr.textColorPrimary, Color.WHITE)
        val secondary = themeColor(context, android.R.attr.textColorSecondary, Color.GRAY)
        val selectable = TypedValue().also {
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }.resourceId

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }

        fun addRow(title: String, subtitle: String, action: () -> Unit) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(14), dp(24), dp(14))
                isClickable = true
                isFocusable = true
                if (selectable != 0) setBackgroundResource(selectable)
            }
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            labels.addView(TextView(context).apply {
                text = title
                textSize = 16f
                setTextColor(primary)
            })
            labels.addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(secondary)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(context).apply {
                text = "\u203A"
                textSize = 24f
                setTextColor(secondary)
            })
            row.setOnClickListener { onAction(action) }
            container.addView(row)
        }

        val language = MovieBoxProvider.audioOptions
            .firstOrNull { it.second.equals(MovieBoxProvider.preferredLanguage, ignoreCase = true) }
            ?.first ?: "Automatic"
        val host = MovieBoxProvider.preferredHost
            .takeIf { it.isNotBlank() }
            ?.removePrefix("https://")
            ?: "Default (automatic)"
        val visibleSections = MovieBoxProvider.sectionOptions.count {
            it.first !in MovieBoxProvider.hiddenSections
        }
        val totalSections = MovieBoxProvider.sectionOptions.size

        addRow("Preferred audio language", language) { showAudioLanguages(context, prefs) }
        addRow("API host", host) { showApiHosts(context, prefs) }
        addRow("Home sections", "$visibleSections of $totalSections shown") {
            showHomeSections(context, prefs)
        }

        return container
    }

    private fun themeColor(context: Context, attribute: Int, fallback: Int): Int {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attribute, value, true)) return fallback
        return if (value.resourceId != 0) {
            @Suppress("DEPRECATION")
            context.resources.getColor(value.resourceId)
        } else {
            value.data
        }
    }

    private fun showAudioLanguages(context: Context, prefs: SharedPreferences) {
        val options = MovieBoxProvider.audioOptions
        val selected = options.indexOfFirst {
            it.second.equals(MovieBoxProvider.preferredLanguage, ignoreCase = true)
        }.coerceAtLeast(0)

        AlertDialog.Builder(context)
            .setTitle("Preferred audio language")
            .setSingleChoiceItems(options.map { it.first }.toTypedArray(), selected) { dialog, which ->
                val value = options[which].second
                prefs.edit().putString(KEY_LANGUAGE, value).apply()
                MovieBoxProvider.preferredLanguage = value
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showApiHosts(context: Context, prefs: SharedPreferences) {
        val options = MovieBoxProvider.hostOptions
        val selected = options.indexOfFirst {
            it.second.equals(MovieBoxProvider.preferredHost, ignoreCase = true)
        }.coerceAtLeast(0)

        AlertDialog.Builder(context)
            .setTitle("API host")
            .setSingleChoiceItems(options.map { it.first }.toTypedArray(), selected) { dialog, which ->
                val value = options[which].second
                prefs.edit().putString(KEY_HOST, value).apply()
                MovieBoxProvider.preferredHost = value
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showHomeSections(context: Context, prefs: SharedPreferences) {
        val sections = MovieBoxProvider.sectionOptions
        val checked = sections.map { it.first !in MovieBoxProvider.hiddenSections }.toBooleanArray()

        AlertDialog.Builder(context)
            .setTitle("Home sections")
            .setMultiChoiceItems(sections.map { it.first }.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
                val hidden = sections.filterIndexed { index, _ -> !checked[index] }
                    .map { it.first }
                    .toSet()
                prefs.edit().putString(KEY_SECTIONS, hidden.joinToString(",")).apply()
                MovieBoxProvider.hiddenSections = hidden
            }
            .setPositiveButton("Done", null)
            .show()
    }

    private companion object {
        const val PREFS = "MovieBox"
        const val KEY_LANGUAGE = "preferred_language"
        const val KEY_HOST = "preferred_host"
        const val KEY_SECTIONS = "hidden_sections"
    }
}
