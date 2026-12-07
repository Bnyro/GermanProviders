// use an integer for version numbers
version = 2


cloudstream {
    language = "de"
    // All of these properties are optional, you can safely remove them

    description = "Animes online ansehen und streamen"
    authors = listOf("Hexated", "Bnyro", "womot")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 3 // will be 3 if unspecified
    tvTypes = listOf("Anime", "AnimeMovies")

    iconUrl = "https://www.google.com/s2/favicons?domain=https://aniworld.to&sz=%size%"
}
