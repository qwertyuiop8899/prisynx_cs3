version = 14

cloudstream {
    description = "PriSynx Games: retro emulazione personale (motore nativo libretro con comandi touch, menu pausa, 3 slot di salvataggio e salvataggio automatico) (NES, SNES, N64, GB, Mega Drive, Neo Geo, Arcade MAME) + categoria cloudstream-games (Ayu CloudStream Games) da repo GitHub pubblico o privato (stremiomod/rm) o catalog.json, con salvataggi persistenti e gamepad TV."
    authors = listOf("PriSynx")
    status = 1
    tvTypes = listOf("Others")
    language = "it"
    iconUrl = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/main/assets/logos/PriSynx.png"
}

dependencies {
    "cloudstream"("com.lagradost:cloudstream3:pre-release")
}
