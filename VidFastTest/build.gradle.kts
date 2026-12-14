android {
    sourceSets.getByName("main").java.srcDir(rootProject.file("shared/src/main/kotlin"))
}

version = 4

cloudstream {
    description = "VidFastTest (sperimentale): estrazione diretta vidfast.vc tramite WebView + selettore server opzionale e diagnostica."
    authors = listOf("PriSynx")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    language = "it"
    iconUrl = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/main/assets/logos/DualSync.png"
}

dependencies {
    "cloudstream"("com.lagradost:cloudstream3:pre-release")
}
