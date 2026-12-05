package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

/**
 * The short replies of the website stage — picks, stops, a yes, the deploy phrase, take-backs —
 * go straight from the microphone transcript to the worker, without waiting for the Live model
 * to decide to call a tool.
 *
 * Tested with natural Hindi speech into the phone mic (2026-12-05): the model routinely answered
 * these itself instead of calling `ciralia`. It said "I've discarded the changes" after
 * "rehne do" while the preview was still on screen, and asked for "ship it" after a correctly
 * heard "deploy kar do". A safety word that depends on the model's cooperation is not a safety
 * word, the same reasoning as "stop listening" in GeminiSessionViewModel.
 *
 * This file only decides WHAT to forward, and only while a stage flow is active. The worker still
 * decides what it means (pick number, cancel, the exact deploy phrase, negation) from `user_said`,
 * so a loose match here can never ship anything on its own.
 */
object StageWords {
    /** Stage intents from the worker that open (or keep open) the window for short replies. */
    val STAGE_INTENTS = setOf("stage_compare", "stage_pick", "stage_layout", "deploy", "rollback")

    private const val ARMED_MS = 5 * 60_000L
    private const val DUPLICATE_MS = 10_000L
    private const val MAX_WORDS = 8

    private val LATIN = Regex(
        "\\b(pehla|pehli|pahla|pehle|doosra|dusra|doosri|dusri|teesra|tisra|teesri|first|second|third|last|aakhri|akhri" +
            "|ruko|ruk jao|abhi nahi|wait|hold on|mat karo|cancel" +
            "|rehne do|rahne do|hata do|undo|roll ?it back|rollback|wapas" +
            "|deploy|diploid|ship it|live kar do" +
            "|haan|haa|han|theek hai|thik hai|yes|okay|ok)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val DEVANAGARI = Regex(
        "पहला|पहली|दूसरा|दूसरी|दुसरा|तीसरा|तीसरी|आखिरी|आख़िरी" +
            "|रुको|रुक जाओ|अभी नहीं|मत करो" +
            "|रहने दो|हटा दो|वापस" +
            "|डिप्लॉय|डिप्लोय|दीप्लय|डिप्लाय|लाइव कर दो" +
            "|हाँ|हां|ठीक है",
    )

    @Volatile private var armedUntil = 0L
    @Volatile private var handledAt = 0L

    /** While the model's own audio is dropped: between a forwarded reply and the worker's answer. */
    @Volatile var muteModelUntil = 0L

    fun arm() { armedUntil = System.currentTimeMillis() + ARMED_MS }
    fun disarm() { armedUntil = 0L }
    val armed: Boolean get() = System.currentTimeMillis() < armedUntil

    /** True when [text] is a short stage reply that should go straight to the worker. */
    fun matches(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.split(Regex("\\s+")).size > MAX_WORDS) return false
        return LATIN.containsMatchIn(t) || DEVANAGARI.containsMatchIn(t)
    }

    fun markHandled() { handledAt = System.currentTimeMillis() }

    /** A `ciralia` tool call this soon after a forwarded reply is the model repeating it. */
    val justHandled: Boolean get() = System.currentTimeMillis() - handledAt < DUPLICATE_MS

    val modelMuted: Boolean get() = System.currentTimeMillis() < muteModelUntil

    /**
     * What a forwarded reply means, in plain English, for the screen. The app shows what it
     * understood, never the raw transcript (that still goes to the worker as `user_said`).
     */
    fun meaning(text: String): String {
        val t = text.lowercase()
        fun has(vararg w: String) = w.any { t.contains(it) }
        return when {
            has("rehne do", "rahne do", "hata do", "undo", "roll it back", "rollback", "रहने दो", "हटा दो", "वापस") ->
                "Never mind, take it back"
            has("ruko", "ruk jao", "abhi nahi", "wait", "hold on", "mat karo", "cancel", "रुको", "अभी नहीं", "मत करो") ->
                "Stop, not now"
            has("deploy", "diploid", "ship it", "live kar do", "डिप्लॉय", "डिप्लोय", "दीप्लय", "डिप्लाय", "लाइव कर दो") ->
                "Deploy it"
            has("teesra", "tisra", "teesri", "third", "तीसरा", "तीसरी") -> "The third one"
            has("doosra", "dusra", "doosri", "dusri", "second", "दूसरा", "दूसरी", "दुसरा") -> "The second one"
            has("pehla", "pehli", "pahla", "pehle", "first", "पहला", "पहली") -> "The first one"
            has("last", "aakhri", "akhri", "आखिरी", "आख़िरी") -> "The last one"
            else -> "Yes"
        }
    }
}
