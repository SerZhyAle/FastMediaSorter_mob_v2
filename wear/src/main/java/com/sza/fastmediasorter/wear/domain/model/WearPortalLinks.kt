package com.sza.fastmediasorter.wear.domain.model
import java.util.Locale

/**
 * S2496: the external addresses the watch offers to open.
 *
 * Held here rather than inside the About screen because two readers need the same address - the
 * on-watch browser intent and the request that hands it to the paired phone - and two copies of a
 * literal would sooner or later point at two different pages.
 */
object WearPortalLinks {

    // S4273: the page of the watch's own function in the media exchange portal; SITE-STRUCTURE 0.2 item E
    // asks the About rows for it, not for the portal start. The addresses are full literals on purpose:
    // assert-site-addresses.ps1 reads them from this file.
    private const val WATCH_EXCHANGE_EN =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/media-exchange-portal/watch-exchange.html"
    private const val WATCH_EXCHANGE_RU =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/media-exchange-portal/watch-exchange-ru.html"
    private const val WATCH_EXCHANGE_UK =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/media-exchange-portal/watch-exchange-uk.html"

    /**
     * The watch page of the portal in [language]. The portal publishes en, ru and uk only; any other language
     * gets the English page, never the nearest published one (SITE-STRUCTURE 0.2 item C).
     */
    fun watchExchangeUrl(language: String = Locale.getDefault().language): String {
        return when (language.lowercase()) {
            "ru" -> WATCH_EXCHANGE_RU
            "uk" -> WATCH_EXCHANGE_UK
            else -> WATCH_EXCHANGE_EN
        }
    }

    // S4948: the About credit and this product's own addresses (ABOUT-PAGE rules 3 and 5). The watch shows
    // them as text (rule 6). Full literals on purpose: assert-site-addresses.ps1 reads them from this file.
    const val AUTHOR_NAME = "Serhii Zhyhunenko"
    const val AUTHOR_SITE_URL = "https://sza.od.ua"
    const val PRODUCT_SITE_URL = "https://serzhyale.github.io/FastMediaSorter_mob_v2/"
    private const val WATCH_HELP_EN = "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/wear/"
    private const val WATCH_HELP_RU =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/wear/index-ru.html"
    private const val WATCH_HELP_UK =
        "https://serzhyale.github.io/FastMediaSorter_mob_v2/docs/wear/index-uk.html"

    /** The watch documentation in [language]; the pages exist in en, ru and uk, anything else reads English. */
    fun watchHelpUrl(language: String = Locale.getDefault().language): String {
        return when (language.lowercase()) {
            "ru" -> WATCH_HELP_RU
            "uk" -> WATCH_HELP_UK
            else -> WATCH_HELP_EN
        }
    }

    /**
     * S4011: the phone app's store listing. The watch and the phone share one `applicationId`, so this is
     * the listing of the phone half; it is opened on the phone, never here.
     */
    const val PHONE_APP_STORE_URL = "market://details?id=com.sza.fastmediasorter"

    private const val PHONE_APP_PLAY_WEB_URL =
        "https://play.google.com/store/apps/details?id=com.sza.fastmediasorter"
    private const val WATCH_FACE_ANCHOR = "#watch-face"

    /**
     * S4949: the address the About line of the phone app shows (ABOUT-PAGE rule 7) - the Play listing for
     * a build Google Play installed, the product's own page for any other install.
     */
    fun phoneAppAboutUrl(fromPlay: Boolean): String =
        if (fromPlay) PHONE_APP_PLAY_WEB_URL else PRODUCT_SITE_URL

    /** S4949: the same rule for the watch face, whose own page is its section of the watch documentation. */
    fun watchFaceAboutUrl(fromPlay: Boolean, language: String = Locale.getDefault().language): String =
        if (fromPlay) WearFaceLinks.WEB_URL else watchHelpUrl(language) + WATCH_FACE_ANCHOR
}
