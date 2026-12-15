android {
    sourceSets.getByName("main").java.srcDir(rootProject.file("shared/src/main/kotlin"))
}

version = 17

cloudstream {
    description = "Mediaset Infinity: film, serie TV, programmi e canali in diretta, con le sezioni ufficiali ricostruite dal feed JSON (VOD Widevine, live senza DRM). Disponibile solo da Italia."
    authors = listOf("PriSynx")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Live")
    language = "it"
    iconUrl = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/main/assets/logos/Mediaset.png"
}
