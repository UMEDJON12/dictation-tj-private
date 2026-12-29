package com.umedjon.dictationtj.data

enum class AppThemeMode(val value: String, val label: String) {
    DARK("dark", "Тёмная"),
    SYSTEM("system", "Как в системе"),
    LIGHT("light", "Светлая"),
}

enum class LiveThinkingLevel(val value: String, val label: String) {
    AUTO("AUTO", "По умолчанию (авто)"),
    MINIMAL("MINIMAL", "MINIMAL (быстрый)"),
    LOW("LOW", "LOW (низкий)"),
    MEDIUM("MEDIUM", "MEDIUM (средний)"),
    HIGH("HIGH", "HIGH (высокий)"),
}

enum class LiveLangMode(val value: String, val label: String, val codes: List<String>) {
    TG_RU("TG_RU", "Таджикский + Русский", listOf("tg-TJ", "ru-RU")),
    TG_RU_EN("TG_RU_EN", "Таджикский + Русский + Английский", listOf("tg-TJ", "ru-RU", "en-US")),
    AUTO("AUTO", "Авто (без привязки)", emptyList()),
    TG("TG", "Таджикский (tg-TJ)", listOf("tg-TJ")),
    RU("RU", "Русский (ru-RU)", listOf("ru-RU")),
}

enum class MicGainMode(val value: String, val label: String, val factor: Float) {
    X1("1.0", "Выкл (1x, без усиления)", 1.0f),
    X1_5("1.5", "1.5x (мягкое)", 1.5f),
    X2("2.0", "2x (+6 дБ)", 2.0f),
    X3("3.0", "3x (+9.5 дБ)", 3.0f),
}

enum class OverlayMode(val value: String, val label: String) {
    KEYBOARD("keyboard", "Только при открытой клавиатуре"),
    ALWAYS("always", "Всегда поверх экрана"),
    OFF("off", "Выключена"),
}

enum class OverlayPosition(val value: String, val label: String) {
    TOP_RIGHT("top_right", "Над клавиатурой справа"),
    TOP_CENTER("top_center", "Над клавиатурой по центру"),
    TOP_LEFT("top_left", "Над клавиатурой слева"),
}

enum class PostDictationFocus(val value: String, val label: String) {
    INPUT("input", "В поле ввода"),
    BUTTON("button", "На кнопке диктовки"),
}

enum class EngineKind {
    TINYASR,
    GEMINI_LIVE,
    GEMINI_BATCH,
    ELEVENLABS_LIVE,
    ELEVENLABS_BATCH,
}

data class HistoryItem(
    val id: String,
    val filePath: String,
    val time: String,
    val durationSec: String,
    val preview: String,
    val model: String,
)

data class AppSettings(
    val apiKey: String = "",
    val apiKeysList: List<String> = emptyList(),
    val elevenLabsKey: String = "",
    val geminiModel: String = Defaults.TEXT_MODELS.first(),
    val transcribeModel: String = "tinyasr-auto",
    val textModels: List<String> = Defaults.TEXT_MODELS,
    val transcribeModels: List<String> = Defaults.TRANSCRIBE_MODELS,
    val hints: List<String> = Defaults.HINTS,
    val useAi: Boolean = true,
    val recordTranscribe: Boolean = true,
    val dopApi: Boolean = false,
    val detectHints: Boolean = true,
    val forceCursorEnd: Boolean = false,
    val autoStopOnSilence: Boolean = false,
    val silenceMs: Int = 2000,
    val silenceThreshold: Int = 2500,
    val autoModelSwitch: Boolean = true,
    val enableTranslation: Boolean = false,
    val selectedLanguage: String = "русский",
    val languagesOrder: List<String> = Defaults.LANGUAGES,
    val addEmojis: Boolean = false,
    val emojiMode: String = "Обычные",
    val endSymbols: String = "",
    val aiEndSymbols: String = "",
    val chatMode: Boolean = false,
    val detailedAnswers: Boolean = false,
    val focusMode: Boolean = false,
    val soundEnabled: Boolean = true,
    val vibrationEnabled: Boolean = true,
    val soundVolume: Int = 80,
    val autoSend: Boolean = false,
    val showServerErrors: Boolean = false,
    val timeoutMs: Long = 15000L,
    val lowerCaseSend: Boolean = false,
    val liveThinkingLevel: String = "AUTO",
    val liveLangMode: String = "TG_RU",
    val voiceRecSource: Boolean = false,
    val liveAecEnabled: Boolean = false,
    val liveRealtimeInsert: Boolean = true,
    val liveMicGainMode: String = "1.0",
    val transcribeSmartMode: Boolean = true,
    val transcribeCustomVocab: String = "",
    val elevenSmartEdit: Boolean = true,
    val tinyAsrLastLang: String = "tg",
    val lastAudioDir: String = "",
    val overlayMode: String = "keyboard",
    val overlayPosition: String = "top_right",
    val overlayCustomPos: Boolean = false,
    val overlayX: Int = 24,
    val overlayY: Int = 260,
    val overlayAutoFocusOnKeyboard: Boolean = false,
    val postDictationFocus: String = "input",
    val imeAutoStart: Boolean = true,
    val imeAutoReturn: Boolean = false,
    val volumeKeyShortcut: Boolean = false,
    val themeMode: String = "dark",
    val lastLaunchInfo: String = "",
)

object Defaults {
    val TEXT_MODELS = listOf(
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-3-flash-preview",
        "gemini-robotics-er-2-preview",
        "gemini-flash-lite-latest",
        "gemini-flash-latest",
        "gemini-3.1-flash-lite",
        "gemini-3.1-flash-lite-preview",
        "gemini-3.5-flash-lite",
        "gemini-3.5-flash",
        "gemini-3.6-flash",
        "gemini-3.7-flash",
    )

    val TRANSCRIBE_MODELS = listOf(
        "tinyasr-auto",
        "tinyasr-tg",
        "tinyasr-ru-en",
        "gemini-transcribe-live-1",
        "gemini-transcribe-1",
        "gemini-live-1",
        "gemini-4-live",
        "gemini-3.5-transcribe-live",
        "gemini-3.5-transcribe",
        "gemini-3.8-live",
        "gemini-3.8-live-extended-thinking",
        "scribe_v3_live",
        "scribe_v3",
        "gemini-3.7-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
    )

    val HINTS = listOf(
        // RU
        "Сообщение",
        "Комментарий",
        "Что дальше?",
        "Опишите задачу",
        "Спросить Gemini",
        "Спросить ChatGPT",
        "Написать сообщение",
        "Введите сообщение",
        "Добавьте комментарий",
        "Задайте вопрос",
        "Напишите что-нибудь",
        "Поиск",
        "Поиск в Google",
        "Текстовое сообщение",
        "Ответить",
        "Ответить...",
        // TG
        "Паём",
        "Шарҳ",
        "Ҷустуҷӯ",
        "Паём нависед",
        // EN
        "Message",
        "Comment",
        "Ask Gemini",
        "Ask anything",
        "Type a message",
        "Write a comment",
        "Search",
    )
    val EMOJI_MODES = listOf("Обычные", "Без цензуры")
    val SILENCE_MS_OPTIONS = listOf(500, 1000, 1500, 2000, 2500, 3000, 3500, 4000, 4500, 5000)
    val NOISE_THRESHOLD_OPTIONS = (500..12000 step 500).toList()
    val TIMEOUT_OPTIONS = listOf(5000L, 10000L, 15000L, 30000L, 60000L, 90000L)
    val VOLUME_OPTIONS = (0..100 step 10).toList()

    val LANGUAGES = listOf(
        "русский", "таджикский", "английский", "узбекский", "персидский",
        "арабский", "бенгальский", "венгерский", "вьетнамский", "греческий",
        "датский", "иврит", "индонезийский", "испанский", "итальянский",
        "китайский упрощённый", "китайский традиционный", "корейский", "немецкий",
        "нидерландский", "норвежский", "польский", "португальский", "румынский",
        "сербский", "словацкий", "словенский", "тайский", "турецкий", "украинский",
        "финский", "французский", "хинди", "хорватский", "чешский", "шведский",
        "эстонский", "японский", "африкаанс", "албанский", "амхарский", "армянский",
        "азербайджанский", "баскский", "белорусский", "бирманский", "болгарский",
        "каталанский", "валлийский", "галисийский", "грузинский", "гуджарати",
        "хауса", "исландский", "ирландский", "яванский", "каннада", "казахский",
        "кхмерский", "курдский", "кыргызский", "лаосский", "латышский", "литовский",
        "македонский", "малайский", "малаялам", "мальтийский", "маори", "маратхи",
        "монгольский", "непальский", "панджаби", "пушту", "кечуа", "санскрит",
        "сингальский", "сунданский", "тагальский", "тамильский", "татарский",
        "телугу", "тибетский", "тигринья", "уйгурский", "урду", "фиджийский",
        "филиппинский", "фризский", "гаитянский креольский", "игбо", "йоруба", "зулу",
    )

    const val PROMPT_EDITOR =
        "Ты — редактор-корректор. Исправь пунктуацию и орфографию в тексте.\n" +
            "1. НЕ перефразируй, НЕ заменяй слова синонимами, НЕ перестраивай предложения.\n" +
            "2. НЕ добавляй и НЕ удаляй слова (включая вводные конструкции, частицы, междометия).\n" +
            "3. Исправляй пропущенные или неверные знаки препинания.\n" +
            "4. Начинай предложение всегда с заглавной буквы, после знаков препинания ставь пробел.\n" +
            "5. Верни ТОЛЬКО исправленный текст без комментариев, пояснений или заголовков.\n"

    const val PROMPT_EDITOR2 =
        "Ты — редактор-стилист. Переработай текст так, чтобы он стал максимально чётким, логичным и стилистически выверенным.\n" +
            "1. Исправь пунктуацию и орфографию.\n" +
            "2. Устрани повторы слов и избыточные конструкции.\n" +
            "3. Замени неудачные формулировки на более точные и понятные.\n" +
            "4. Сохраняй смысл оригинала и не добавляй новую информацию.\n" +
            "5. Начинай каждое предложение с заглавной буквы.\n" +
            "6. Верни ТОЛЬКО исправленный текст без пояснений и заголовков.\n"

    const val PROMPT_CHAT_BRIEF =
        "Ты — собеседник в чате. Отвечай кратко, естественно и по делу. Отвечай строго на языке %s. Верни только ответ.\n"

    const val PROMPT_CHAT_DETAILED =
        "Ты — собеседник в чате. Отвечай развёрнуто и подробно, но по сути вопроса. Отвечай строго на языке %s.\n"

    const val PROMPT_EMOJI_REQ =
        "%s\nСтарайся возвращать столько смайликов, сколько я попросил выше (если неясно — не больше трёх). Верни только эмодзи без текста.\n"

    const val PROMPT_TRANSLATE =
        "Переведи текст на %s. Соблюдай правила пунктуации и орфографии целевого языка. Сохраняй смысл и стиль оригинала. Верни только чистый перевод.\n"

    const val PROMPT_EMOJI_NEUTRAL =
        "Добавь 1–2 нейтральных эмодзи, подходящих по смыслу.\n"

    const val PROMPT_EMOJI_EXPLICIT =
        "Добавь 1–2 пошлых/матерных эмодзи, подходящих по смыслу.\n"

    const val ELEVENLABS_EDIT_PROMPT =
        "Remove filler sounds (uh, um, э-э, а-а, мм) and accidental word repetitions, fix punctuation and capitalization. " +
            "Strictly preserve original languages and scripts (keep Tajik in Cyrillic, Russian in Cyrillic, English in Latin). Do not translate or summarize."

    private val BIDI_REGEX = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
    private val THINK_BLOCK_REGEX = Regex("<think>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val NOISE_TAG_REGEX = Regex("\\[[^\\]]{1,40}\\]")
    private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")

    fun normalizeHint(s: String): String =
        s.replace(BIDI_REGEX, "")
            .trim()
            .trimEnd { it.isWhitespace() || it == '…' || it == '.' }
            .lowercase()

    fun needsLeadingSpace(before: String, next: String): Boolean {
        if (before.isEmpty() || next.isEmpty()) return false
        val lastChar = before.last()
        if (lastChar.isWhitespace()) return false
        val firstChar = next.first()
        if (firstChar.isWhitespace()) return false
        return firstChar !in ",.!?;:)"
    }

    fun cleanAiText(raw: String): String {
        var out = raw.replace(THINK_BLOCK_REGEX, "").trim()
        val quotePairs = listOf('"' to '"', '«' to '»', '“' to '”')
        var stripped = true
        while (stripped && out.length >= 2) {
            stripped = false
            for ((open, close) in quotePairs) {
                if (out.first() == open && out.last() == close) {
                    out = out.substring(1, out.length - 1).trim()
                    stripped = true
                    break
                }
            }
        }
        return out
    }

    fun cleanTranscriptNoiseTags(raw: String): String =
        raw.replace(NOISE_TAG_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .replace(Regex(" *\\n *"), "\n")
            .trim()

    fun isHintText(text: String, hints: List<String>): Boolean {
        val norm = normalizeHint(text)
        if (norm.isEmpty()) return false
        return hints.any { normalizeHint(it) == norm }
    }

    fun mergeMissingItems(existing: List<String>, defaults: List<String>): List<String> {
        val result = existing.toMutableList()
        val seen = existing.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toMutableSet()
        for (item in defaults) {
            val key = item.trim().lowercase()
            if (key.isNotEmpty() && seen.add(key)) {
                result.add(item)
            }
        }
        return result
    }

    fun mergeMissingHints(existing: List<String>): List<String> = mergeMissingItems(existing, HINTS)

    fun isTinyAsr(model: String): Boolean = model.trim().lowercase().contains("tinyasr")

    fun tinyAsrMode(model: String): String {
        val m = model.trim().lowercase()
        return when {
            m == "tinyasr-tg" || m.contains("tinyasr-tg") -> "tg"
            m == "tinyasr-ru-en" || m.contains("ru-en") -> "ru-en"
            else -> "auto"
        }
    }

    fun isElevenLabs(model: String): Boolean {
        val m = model.trim().lowercase()
        if (isTinyAsr(m) || m.contains("gemini") || m.contains("transcribe")) return false
        return m.contains("scribe") || m.contains("elevenlabs")
    }

    fun engineOf(model: String): EngineKind {
        val m = model.trim().lowercase()
        return when {
            isTinyAsr(m) -> EngineKind.TINYASR
            isElevenLabs(m) && m.contains("live") -> EngineKind.ELEVENLABS_LIVE
            isElevenLabs(m) -> EngineKind.ELEVENLABS_BATCH
            m.contains("live") -> EngineKind.GEMINI_LIVE
            else -> EngineKind.GEMINI_BATCH
        }
    }

    fun isStreaming(model: String): Boolean {
        val e = engineOf(model)
        return e == EngineKind.TINYASR || e == EngineKind.GEMINI_LIVE || e == EngineKind.ELEVENLABS_LIVE
    }
}
