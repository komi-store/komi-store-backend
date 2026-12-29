package zed.rainxch.githubstore.util

// NSFW blocklist — mirrors the Python fetcher's BLOCKED_TOPICS.
object BlockedTerms {

    private val terms = setOf(
        "nsfw", "porn", "pornography", "hentai", "e-hentai", "ehentai",
        "adult", "adult-content", "xxx", "erotic", "erotica", "sex",
        "nude", "nudes", "nudity", "lewd", "r18", "r-18",
        "rule34", "rule-34", "booru", "gelbooru", "danbooru",
        "nhentai", "hanime", "ecchi", "yaoi", "yuri", "doujin", "doujinshi",
        "onlyfans", "fansly", "chaturbate", "xvideos", "pornhub",
        "xhamster", "xnxx", "redtube", "cam-girl", "camgirl",
        "fetish", "bdsm", "harem", "waifu", "18+",
    )

    fun isInText(text: String): Boolean {
        val lower = text.lowercase()
        return terms.any { it in lower }
    }

    fun isInRepo(topics: List<String>, description: String?): Boolean =
        topics.any { it.lowercase() in terms } || isInText(description.orEmpty())
}
