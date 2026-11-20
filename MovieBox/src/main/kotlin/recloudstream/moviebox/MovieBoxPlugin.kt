package recloudstream.moviebox

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieBoxPlugin : Plugin() {
    override fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        loadPreferences(prefs)

        openSettings = { ctx ->
            AlertDialog.Builder(ctx)
                .setTitle("MovieBox Settings")
                .setItems(
                    arrayOf("Preferred audio language", "API host", "Home sections"),
                ) { _, which ->
                    when (which) {
                        0 -> showAudioLanguages(ctx, prefs)
                        1 -> showApiHosts(ctx, prefs)
                        2 -> showHomeSections(ctx, prefs)
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        }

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
