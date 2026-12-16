android {
    sourceSets.getByName("main").java.srcDir(rootProject.file("shared/src/main/kotlin"))
}

version = 1

cloudstream {
    description = "Discovery Channel: Real Time, NOVE, DMAX, Food Network e HGTV, programmi e serie TV dei canali Discovery Italia."
    authors = listOf("PriSynx")
    status = 1
    tvTypes = listOf("TvSeries", "Live", "Movie")
    language = "it"
    iconUrl = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/main/assets/logos/DiscoveryChannel.png"
}