package io.github.kjh8078.voiceoverlay

/**
 * Experimental voice send command ("뮤즈에게 전송").
 *
 * Pure parser, no Android imports, so it can be unit-tested on the JVM.
 * A command is only recognised at the END of a recognised segment:
 *   "뮤즈에게 전송"                  -> command only, content is prior segments
 *   "오늘 일정 알려줘 뮤즈에게 전송" -> trailing command, content kept, command stripped
 *   "전송해줘"                       -> bare command, target = preselected/first app
 * Anything else returns null and the segment is treated as dictation.
 */
data class VoiceSendCommand(
    /** Target app id, or null for a bare "전송해줘". */
    val targetAppId: String?,
    /** Dictation text before the command in the same segment (may be blank). */
    val contentBefore: String
)

data class VoiceCommandCandidate(
    val appId: String,
    val aliases: List<String>
)

object VoiceCommandParser {

    private val VERBS = listOf(
        "전송해 주세요", "전송해주세요", "전송해줘요", "전송해줘", "전송해", "전송하기", "전송",
        "보내 주세요", "보내주세요", "보내줘요", "보내줘", "보내기", "보내"
    )

    /** Spoken names for a target app, longest/most specific first. */
    fun aliasesFor(appId: String, displayName: String, packageName: String?): List<String> {
        val aliases = linkedSetOf<String>()
        when (appId) {
            "muse" -> aliases += listOf("뮤즈", "muse")
            "claude" -> aliases += listOf("클로드", "claude")
            "pickle" -> aliases += listOf("피클", "pickle")
            "claude_duet" -> aliases += listOf("클로드 듀엣", "클로드듀엣", "듀엣", "claude duet")
            "gemini" -> aliases += listOf("제미나이", "제미니", "gemini")
            "samsung_notes" -> aliases += listOf("삼성 노트", "삼성노트", "노트")
        }
        when (packageName) {
            "com.facebook.aura" -> aliases += listOf("뮤즈", "muse")
            "com.openai.chatgpt" -> aliases += listOf("챗지피티", "챗gpt", "지피티", "chatgpt")
            "com.google.android.apps.antigravity" ->
                aliases += listOf("안티그래비티", "안티", "antigravity")
            "com.anthropic.claude" -> aliases += listOf("클로드", "claude")
            "com.google.android.apps.bard" -> aliases += listOf("제미나이", "제미니", "gemini")
            "com.samsung.android.app.notes" -> aliases += listOf("삼성 노트", "삼성노트", "노트")
        }
        val display = displayName.trim().lowercase()
        if (display.isNotBlank()) aliases += display
        return aliases.filter { it.isNotBlank() }
            .sortedByDescending { it.replace(" ", "").length }
    }

    fun parse(segment: String, candidates: List<VoiceCommandCandidate>): VoiceSendCommand? {
        val text = normalize(segment)
        if (text.isBlank()) return null

        // "<app>에게 전송" (optionally preceded by dictation content).
        // Longest alias first so "클로드 듀엣" wins over "클로드".
        val flat = candidates.flatMap { c -> c.aliases.map { c.appId to it } }
            .sortedByDescending { it.second.replace(" ", "").length }
        for ((appId, alias) in flat) {
            val match = commandRegex(alias).find(text) ?: continue
            val content = text.substring(0, match.range.first).trim()
            return VoiceSendCommand(appId, content)
        }

        // Bare "전송해줘" as the whole segment.
        if (VERBS.any { verb -> spaceless(text) == spaceless(verb) }) {
            return VoiceSendCommand(null, "")
        }
        return null
    }

    /**
     * poc4: remove a trailing "<앱>에게 보내줘/전송" command from [text],
     * preserving the original dictation before it. This is the last line
     * of defence for paths where the command reached the transcript
     * without going through [parse] first: a partial result merged by
     * the 완료/icon tap, or the command split across two segments
     * ("뮤즈에게" + "보내줘") and only rejoined at finalize time.
     * Returns [text] unchanged when there is no trailing command.
     */
    fun stripTrailingCommand(text: String, candidates: List<VoiceCommandCandidate>): String {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return trimmed
        val flat = candidates.flatMap { c -> c.aliases.map { c.appId to it } }
            .sortedByDescending { it.second.replace(" ", "").length }
        for ((_, alias) in flat) {
            val match = commandRegex(alias, allowTrailingPunctuation = true)
                .find(trimmed) ?: continue
            return trimmed.substring(0, match.range.first).trim()
                .trimEnd(',', '，', ' ')
        }
        return trimmed
    }

    /**
     * poc4: the command split across segments ("뮤즈에게" merged as
     * dictation, then a bare "보내줘") leaves the app address at the end
     * of the accumulated text. Remove that trailing address too.
     */
    fun stripTrailingAppAddress(text: String, candidates: List<VoiceCommandCandidate>): String {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return trimmed
        val flat = candidates.flatMap { c -> c.aliases.map { c.appId to it } }
            .sortedByDescending { it.second.replace(" ", "").length }
        for ((_, alias) in flat) {
            val match = Regex(
                "(?:^|\\s)${spacedPattern(alias)}\\s*(?:에게|한테|으로|로|에)[.!?~,…。！？\\s]*$",
                RegexOption.IGNORE_CASE
            ).find(trimmed) ?: continue
            return trimmed.substring(0, match.range.first).trim()
                .trimEnd(',', '，', ' ')
        }
        return trimmed
    }

    private fun normalize(segment: String): String =
        segment.lowercase()
            .replace(Regex("[.!?~,…。！？]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun spaceless(text: String): String = text.replace(" ", "")

    /** Regex allowing optional spaces between syllables ("뮤즈 에게 전송", "뮤즈에게전송"). */
    private fun spacedPattern(phrase: String): String =
        phrase.replace(" ", "").map { Regex.escape(it.toString()) }.joinToString("\\s*")

    private fun commandRegex(alias: String, allowTrailingPunctuation: Boolean = false): Regex {
        val verbs = VERBS.sortedByDescending { it.replace(" ", "").length }
            .joinToString("|") { spacedPattern(it) }
        val tail = if (allowTrailingPunctuation) "[.!?~,…。！？\\s]*$" else "$"
        return Regex(
            "(?:^|\\s)${spacedPattern(alias)}\\s*(?:에게|한테|으로|로|에)?\\s*(?:$verbs)$tail",
            RegexOption.IGNORE_CASE
        )
    }
}
