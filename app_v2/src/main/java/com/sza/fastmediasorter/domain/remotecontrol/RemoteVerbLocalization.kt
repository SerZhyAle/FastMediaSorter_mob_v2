package com.sza.fastmediasorter.domain.remotecontrol

import java.util.Locale

/**
 * Controller-facing `remote.title` and argument `title` values (REMOTE-CONTROL 0.20 rule 7, `commands --lang`).
 * Verbs already standardized in WINDOW.md section 6 omit `remote.title` so controllers keep their own words.
 */
object RemoteVerbLocalization {
    const val LANG_EN = "en"
    const val LANG_RU = "ru"
    const val LANG_UK = "uk"
    const val MAX_TITLE_LENGTH = 40

    private data class LocalizedTitles(val en: String, val ru: String, val uk: String) {
        fun forLang(lang: String): String = when (lang) {
            LANG_RU -> ru
            LANG_UK -> uk
            else -> en
        }
    }

    private val VERB_TITLES: Map<String, LocalizedTitles> = mapOf(
        "playback-stop" to LocalizedTitles("Stop playback", "Остановить воспроизведение", "Зупинити відтворення"),
        "playback-play-pause" to LocalizedTitles("Play or pause", "Пауза / продолжить", "Пауза / продовжити"),
        "playback-next" to LocalizedTitles("Next item", "Следующий файл", "Наступний файл"),
        "playback-previous" to LocalizedTitles("Previous item", "Предыдущий файл", "Попередній файл"),
        "playback-start" to LocalizedTitles(
            "Play stream or file",
            "Воспроизвести поток или файл",
            "Відтворити потік або файл",
        ),
        "cast-stop" to LocalizedTitles(
            "Stop casting",
            "Остановить трансляцию на экран",
            "Зупинити трансляцію на екран",
        ),
        "broadcast-stop" to LocalizedTitles("Stop live broadcast", "Остановить прямой эфир", "Зупинити прямий ефір"),
        "broadcast-start" to LocalizedTitles(
            "Start prepared broadcast",
            "Запустить прямой эфир",
            "Запустити прямий ефір",
        ),
    )

    private val ARG_TITLES: Map<String, LocalizedTitles> = mapOf(
        "lang" to LocalizedTitles("Language", "Язык", "Мова"),
        "url" to LocalizedTitles("Stream or file URL", "Адрес потока или файла", "Адреса потоку або файлу"),
        "title" to LocalizedTitles("Title", "Заголовок", "Заголовок"),
        "mode" to LocalizedTitles("Broadcast mode", "Режим трансляции", "Режим трансляції"),
        "id" to LocalizedTitles("Item ID", "ID элемента", "ID елемента"),
        "limit" to LocalizedTitles("Maximum entries", "Сколько записей показать", "Скільки записів показати"),
        "folder" to LocalizedTitles("Folder on that device", "Папка на том устройстве", "Тека на тому пристрої"),
        "for" to LocalizedTitles("For whom", "Для кого", "Для кого"),
        "name" to LocalizedTitles("Name", "Название", "Назва"),
        "type" to LocalizedTitles("Operation", "Что сделать", "Що зробити"),
        "sourceId" to LocalizedTitles("Source resource ID", "ID источника", "ID джерела"),
        "targetId" to LocalizedTitles("Destination resource ID", "ID назначения", "ID призначення"),
        "intervalMinutes" to LocalizedTitles("Repeat every, min", "Повторять каждые, мин", "Повторювати що, хв"),
        "startHour" to LocalizedTitles("Start hour", "Час запуска", "Година запуску"),
        "startMinute" to LocalizedTitles("Start minute", "Минута запуска", "Хвилина запуску"),
        "overwrite" to LocalizedTitles(
            "Overwrite existing files",
            "Заменять существующие файлы",
            "Замінювати наявні файли",
        ),
        "stream" to LocalizedTitles("Audio stream", "Аудиопоток", "Аудіопотік"),
        "level" to LocalizedTitles("Level", "Уровень", "Рівень"),
        "delta" to LocalizedTitles("Change by", "Изменить на", "Змінити на"),
        "mute" to LocalizedTitles("Mute", "Без звука", "Без звуку"),
        "action" to LocalizedTitles("Action", "Действие", "Дія"),
        "enabled" to LocalizedTitles("Enabled", "Включено", "Увімкнено"),
        "minutes" to LocalizedTitles("Minutes", "Минут", "Хвилин"),
        "text" to LocalizedTitles("Text", "Текст", "Текст"),
        "sound" to LocalizedTitles("Play sound", "Со звуком", "Зі звуком"),
        "seconds" to LocalizedTitles("Seconds", "Секунд", "Секунд"),
        "stop" to LocalizedTitles("Stop ringing", "Остановить звонок", "Зупинити дзвінок"),
    )

    fun normalizeLang(tag: String?): String {
        val base = tag?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-')?.substringBefore('_')
        return when (base) {
            LANG_RU -> LANG_RU
            LANG_UK, "ua" -> LANG_UK
            else -> LANG_EN
        }
    }

    fun verbTitle(spec: RemoteVerbSpec, lang: String? = null): String? {
        val resolved = VERB_TITLES[spec.name]?.forLang(normalizeLang(lang)) ?: spec.title
        return resolved?.take(MAX_TITLE_LENGTH)
    }

    fun argTitle(arg: RemoteVerbArg, lang: String? = null): String? =
        ARG_TITLES[arg.name]?.forLang(normalizeLang(lang)) ?: arg.title
}
