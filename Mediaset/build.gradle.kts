version = 3

cloudstream {
    description = "Mediaset Infinity e WittyTV: dirette TV, programmi, fiction, film e clip (Widevine nativo, flussi in chiaro e fallback EasyProxy opzionale)."
    authors = listOf("PriSynx")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Live")
    language = "it"
    iconUrl = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/main/assets/logos/Mediaset.png"
}

android {
    sourceSets.getByName("main").java.srcDir(rootProject.file("shared/src/main/kotlin"))
}

dependencies {
    "cloudstream"("com.lagradost:cloudstream3:pre-release")
}
