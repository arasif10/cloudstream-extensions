// Plugin version, bump for every release users should receive
version = 1

dependencies {
    // Full app API (Plugin.load(Context), openSettings) for the settings
    // button. Provided by the CloudStream runtime, not packaged.
    val cloudstream by configurations
    cloudstream("com.lagradost:cloudstream3:pre-release")
}

cloudstream {
    description = "Movies and series from MovieBox with Hindi and other audio tracks"
    authors = listOf("arasif10")

    /**
     * 0: Down, 1: Ok, 2: Slow, 3: Beta-only
     */
    status = 1

    // Uses the full CloudStream plugin API for the provider settings button.
    isCrossPlatform = false

    tvTypes = listOf("Movie", "TvSeries", "Anime", "AnimeMovie")
    iconUrl = "https://raw.githubusercontent.com/arasif10/cloudstream-extensions/master/icons/moviebox.png"
}
