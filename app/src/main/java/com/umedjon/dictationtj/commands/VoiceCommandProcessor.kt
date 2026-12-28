package com.umedjon.dictationtj.commands

import com.umedjon.dictationtj.data.PrefsStore

object VoiceCommandProcessor {
    private val NUMBER_WORDS = listOf(
        "один", "два", "три", "четыре", "пять",
        "шесть", "семь", "восемь", "девять", "десять",
        "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
        "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать", "двадцать",
    )

    val COMMANDS_HELP = """
        Доступные голосовые команды:
        • настройки — открыть экран настроек
        • последний / последние — открыть историю записей
        • баланс — проверить баланс ElevenLabs
        • запись — старт/стоп записи
        • повторить — повторно распознать последнюю запись
        • открыть файл — выбрать аудиофайл для транскрипции
        • режим — вкл/выкл обработку ИИ
        • режим записи — вкл/выкл режим транскрипции
        • дополнительная обработка — вкл/выкл доп. обработку Gemini после транскрипции
        • модель / модель записи — переключить на следующую модель
        • модель 1..20 / модель записи 1..20 — выбрать модель по номеру
        • ключ — переключить сохранённый API-ключ Gemini
        • уровень шума — измерить фоновый шум
        • автостарт — вкл/выкл автоотправку сообщений
        • регистр — строчные / с заглавной буквы (без ИИ)
        • подсказка — вкл/выкл определение подсказки в поле
        • курсор — вкл/выкл перенос курсора в конец
        • подробно — вкл/выкл подробные ответы чата
        • смайлики — вкл/выкл добавление эмодзи
        • режим чата — вкл/выкл режим чата
        • перевод — вкл/выкл режим перевода
        • редактировать — стилистически отредактировать текст в поле
        • обработать — откорректировать текст в поле
        • прочитать — озвучить текст в поле
        • отмена — удалить последнее предложение
        • очистить — очистить поле
        • дай смайл <описание> — подобрать эмодзи
        • <название языка> — выбрать язык (при включённом переводе)
        • команды — показать эту справку
    """.trimIndent()

    sealed interface Action {
        data object OpenSettings : Action
        data object OpenHistory : Action
        data object CheckBalance : Action
        data object ToggleRecord : Action
        data object RetryLast : Action
        data object PickFile : Action
        data object RotateKey : Action
        data object MeasureNoise : Action
        data object EditField : Action
        data object ProcessField : Action
        data object ReadField : Action
        data object DeleteLastSentence : Action
        data object ClearField : Action
        data object ShowCommands : Action
        data class EmojiRequest(val rawText: String) : Action
        data class SelectTextModel(val index: Int) : Action
        data class SelectTranscribeModel(val index: Int) : Action
        data class SpeakAndNotify(val message: String) : Action
    }

    fun match(rawText: String): Action? {
        val clean = rawText.trim()
        if (clean.isEmpty()) return null
        val low = clean.lowercase()
        if (low.startsWith("дай смайл")) return Action.EmojiRequest(clean)
        if (clean.length > 30) return null
        val key = low.replace(Regex("[^\\p{L}\\p{N}\\s]"), "").replace(Regex("\\s+"), " ").trim()
        val s = PrefsStore.settings.value

        when (key) {
            "настройки" -> return Action.OpenSettings
            "последний", "последние" -> return Action.OpenHistory
            "баланс" -> return Action.CheckBalance
            "запись" -> return Action.ToggleRecord
            "повторить" -> return Action.RetryLast
            "открыть файл" -> return Action.PickFile
            "ключ" -> return Action.RotateKey
            "уровень шума" -> return Action.MeasureNoise
            "редактировать" -> return Action.EditField
            "обработать" -> return Action.ProcessField
            "прочитать" -> return Action.ReadField
            "отмена" -> return Action.DeleteLastSentence
            "очистить" -> return Action.ClearField
            "команды" -> return Action.ShowCommands
            "регистр" -> {
                val nv = !s.lowerCaseSend
                PrefsStore.update { it.copy(lowerCaseSend = nv) }
                return Action.SpeakAndNotify(if (nv) "Только строчные буквы" else "Начинать с заглавной буквы")
            }
            "режим" -> {
                val nv = !s.useAi
                PrefsStore.update { it.copy(useAi = nv) }
                return Action.SpeakAndNotify(if (nv) "Режим: ИИ включён" else "Режим: обычный (без ИИ)")
            }
            "режим записи" -> {
                val nv = !s.recordTranscribe
                PrefsStore.update { it.copy(recordTranscribe = nv) }
                return Action.SpeakAndNotify(if (nv) "Режим транскрипции включён" else "Режим транскрипции выключен")
            }
            "дополнительная обработка" -> {
                val nv = !s.dopApi
                PrefsStore.update { it.copy(dopApi = nv) }
                return Action.SpeakAndNotify(if (nv) "Дополнительная обработка включена" else "Дополнительная обработка отключена")
            }
            "автостарт" -> {
                val nv = !s.autoSend
                PrefsStore.update { it.copy(autoSend = nv) }
                return Action.SpeakAndNotify(if (nv) "Автоотправка включена" else "Автоотправка выключена")
            }
            "подробно" -> {
                val nv = !s.detailedAnswers
                PrefsStore.update { it.copy(detailedAnswers = nv) }
                return Action.SpeakAndNotify(if (nv) "Подробные ответы включены" else "Подробные ответы выключены")
            }
            "смайлики" -> {
                val nv = !s.addEmojis
                PrefsStore.update { it.copy(addEmojis = nv) }
                return Action.SpeakAndNotify(if (nv) "Добавление эмодзи включено" else "Добавление эмодзи выключено")
            }
            "режим чата" -> {
                val nv = !s.chatMode
                PrefsStore.update { it.copy(chatMode = nv) }
                return Action.SpeakAndNotify(if (nv) "Режим чата включён" else "Режим чата выключен")
            }
            "перевод" -> {
                val nv = !s.enableTranslation
                PrefsStore.update { it.copy(enableTranslation = nv) }
                return Action.SpeakAndNotify(if (nv) "Перевод включён, язык ${s.selectedLanguage}" else "Перевод выключен")
            }
            "подсказка" -> {
                val nv = !s.detectHints
                PrefsStore.update { it.copy(detectHints = nv) }
                return Action.SpeakAndNotify(if (nv) "Определение подсказки включено" else "Определение подсказки отключено")
            }
            "курсор" -> {
                val nv = !s.forceCursorEnd
                PrefsStore.update { it.copy(forceCursorEnd = nv) }
                return Action.SpeakAndNotify(if (nv) "Перенос курсора в конец включён" else "Перенос курсора в конец отключён")
            }
            "модель" -> {
                val list = s.textModels
                if (list.isEmpty()) return Action.SpeakAndNotify("Список моделей пуст")
                val nextIdx = (list.indexOf(s.geminiModel) + 1) % list.size
                val chosen = list[nextIdx]
                PrefsStore.update { it.copy(geminiModel = chosen) }
                return Action.SpeakAndNotify("Следующая модель: ${nextIdx + 1}, $chosen")
            }
            "модель записи" -> {
                val list = s.transcribeModels
                if (list.isEmpty()) return Action.SpeakAndNotify("Список моделей записи пуст")
                val nextIdx = (list.indexOf(s.transcribeModel) + 1) % list.size
                val chosen = list[nextIdx]
                PrefsStore.update { it.copy(transcribeModel = chosen) }
                return Action.SpeakAndNotify("Следующая модель записи: ${nextIdx + 1}, $chosen")
            }
        }

        // Numbered model selection
        for (i in 0 until minOf(20, NUMBER_WORDS.size)) {
            val n = i + 1
            if (key == "модель $n" || key == "модель ${NUMBER_WORDS[i]}") return Action.SelectTextModel(i)
            if (key == "модель записи $n" || key == "модель записи ${NUMBER_WORDS[i]}") return Action.SelectTranscribeModel(i)
        }

        // Language selection when translation enabled
        if (s.enableTranslation) {
            val matchedLang = s.languagesOrder.find {
                it.lowercase().replace(Regex("\\s+"), " ").trim() == key
            }
            if (matchedLang != null) {
                PrefsStore.promoteLanguage(matchedLang)
                return Action.SpeakAndNotify("Выбран язык перевода: $matchedLang")
            }
        }

        return null
    }
}
