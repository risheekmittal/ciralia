package com.meta.wearable.dat.externalsampleapps.cameraaccess.ciralia

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Follows a production change and says where it has got to.
 *
 * Before this, the only thing the wearer could do was ask, repeatedly, and get
 * "the changes are still shipping" every time — a sentence with no information
 * in it, produced by a model reading a ledger field that was stale anyway.
 *
 * The workflow now posts a stage as it enters each step. This polls for those
 * transitions and announces them once each, with what comes next, so the
 * question does not need to be asked at all. Nothing here infers or predicts:
 * if the job stops reporting, the announcements stop too, and the silence is
 * itself accurate.
 */
object DeployWatch {

    private const val TAG = "DeployWatch"
    private const val POLL_MS = 6_000L
    private const val MAX_MS = 8 * 60 * 1000L

    /**
     * Outcomes CI actually reported (plus never_reported, which the worker
     * only asserts after checking GitHub). Everything else in the outcome
     * field — "in_progress", "unknown" — is the ledger describing its own
     * uncertainty, not a result, and must never end a watch or be spoken as
     * one.
     */
    private val FINAL_OUTCOMES =
        setOf("shipped", "no_change", "rolled_back", "failed", "never_reported")

    /**
     * How long before an already-present verdict is trusted as belonging to
     * the deploy this watch was started for. Inside this window, without ever
     * having seen the deploy live, deploys[0] is more likely the previous
     * deploy the ledger hasn't rolled past yet.
     */
    private const val STALE_VERDICT_MS = 90_000L

    data class Progress(
        val active: Boolean = false,
        val kind: String = "deploy",
        val site: String = "",
        val what: String = "",
        val stage: String = "",
        val say: String = "",
        val next: String = "",
        val etaSeconds: Int = 0,
        val step: Int = 0,
        val steps: Int = 0,
        val startedAtMs: Long = 0L,
        /** Set once CI reports a verdict: shipped / no_change / rolled_back / failed. */
        val outcome: String? = null,
        val outcomeText: String? = null,
    )

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private var job: Job? = null

    /**
     * True from the moment a watch starts until it ends, which is NOT the same
     * as `progress.active`.
     *
     * `active` only turns true once the worker reports a live stage, and there
     * is a gap of several seconds after "ship it" before that happens. The
     * session's idle timer needs the wider window: it must not close the
     * microphone at any point while a production change is in flight, including
     * that gap and including the stretches where `live` blinks out between
     * workflow steps. Losing the mic there means "roll back" is not heard.
     */
    val isWatching: Boolean get() = job?.isActive == true

    /**
     * Start following whatever is currently in flight.
     *
     * @param speak false for the app's own polling, so opening the deployment
     *   screen does not start narrating into the wearer's ear.
     */
    fun start(scope: CoroutineScope, speak: Boolean = true) {
        job?.cancel()
        job = scope.launch {
            val began = System.currentTimeMillis()
            var announcedStage: String? = null
            var announcedOutcome = false
            var sawLive = false

            while (isActive && System.currentTimeMillis() - began < MAX_MS) {
                val snap = CiraliaClient.deployProgress()

                if (snap == null) {
                    delay(POLL_MS)
                    continue
                }

                _progress.value = snap
                if (snap.active) sawLive = true

                // Only a verdict CI actually reported ends the watch. The
                // ledger also serves synthetic states — "in_progress" (recent,
                // silent) and "unknown" (no parseable timestamp) — and treating
                // those as final is why the watch announced stage one of six
                // and then went quiet forever: the moment `live` blinked out
                // between workflow steps, the poll fell through to the ledger,
                // read a non-verdict, and broke out of the loop. The wearer
                // had been promised "I'll tell you when it's live."
                //
                // The sawLive gate covers the other half of the same race: the
                // first poll after "ship it" can land before the ledger has the
                // new entry, so deploys[0] is still the PREVIOUS deploy — with
                // a perfectly real "shipped" on it. Announcing that would be
                // reporting the old deploy's outcome as this one's. Until this
                // watch has seen its own deploy live (or waited long enough
                // that it plainly never registered), an existing verdict is
                // history, not news.
                val isVerdict = snap.outcome in FINAL_OUTCOMES
                val verdictIsOurs = sawLive || System.currentTimeMillis() - began > STALE_VERDICT_MS
                if (isVerdict && verdictIsOurs) {
                    if (!announcedOutcome) {
                        announcedOutcome = true
                        if (speak) Narrator.say(describeOutcome(snap))
                        Log.d(TAG, "final: ${snap.outcome}")
                    }
                    break
                }

                // Announce each stage exactly once. Repeating a stage because
                // the poll came round again is how you get the very behaviour
                // this replaced.
                if (snap.active && snap.stage.isNotBlank() && snap.stage != announcedStage) {
                    announcedStage = snap.stage
                    if (speak) Narrator.say(
                        "${snap.say} Next, ${snap.next}, about ${snap.etaSeconds} seconds.")
                    Log.d(TAG, "stage ${snap.step}/${snap.steps}: ${snap.stage}")
                }

                // Not live and no verdict yet. Keep polling only if a deploy is
                // plausibly still coming: we have already seen ours live (it
                // blinks out between workflow steps), or the ledger says
                // in_progress (dispatched, live not posted yet). Anything else
                // is the Console's passive poll finding nothing to follow, and
                // hammering the API every six seconds for it helps no one.
                val stillComing = sawLive || snap.outcome == "in_progress"
                if (!snap.active && !stillComing) break
                delay(POLL_MS)
            }

            if (isActive && !announcedOutcome && _progress.value.active) {
                // Ran out of patience rather than out of job. Say that, exactly.
                if (speak) Narrator.say(
                    "I have stopped following that deploy. It was still running when I last looked.")
            }
            _progress.value = _progress.value.copy(active = false)
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun describeOutcome(p: Progress): String = when (p.outcome) {
        "shipped" -> "That is live on ${p.site.ifBlank { "the site" }}."
        "no_change" -> "That finished without changing anything — the request was too vague to act on."
        "rolled_back" -> "${p.site.ifBlank { "The site" }} has been rolled back."
        "failed" -> "That failed and nothing shipped. ${p.outcomeText.orEmpty()}".trim()
        "never_reported" ->
            "The job stopped reporting, so I do not know whether that shipped. Worth checking."
        else -> "That finished, but I could not tell how it went."
    }
}
