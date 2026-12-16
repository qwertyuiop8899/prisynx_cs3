android {
    sourceSets.getByName("main").java.srcDir(rootProject.file("shared/src/main/kotlin"))
}

version = 1

cloudstream {
    description = "HGTV - Home & Garden TV: programmi e serie TV del canale Discovery dedicato a casa, design e ristrutturazioni."
    authors = listOf("PriSynx")
    status = 1
    tvTypes = listOf("TvSeries", "Live", "Movie")
    language = "it"
    iconUrl = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/main/assets/logos/HGTV.png"
}
