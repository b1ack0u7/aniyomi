package eu.kanade.tachiyomi.ui.player

import eu.kanade.tachiyomi.animesource.model.Video

internal class PlayerVideoLoad(
    val video: Video,
    val positionMs: Long?,
    val episodeId: Long?,
    val isCurrent: () -> Boolean,
    val validate: suspend () -> Boolean,
)

internal class PlayerVideoLoadGate(
    private val beginLoad: () -> Long,
    private val enqueue: (Long, () -> Unit) -> Unit,
    private val canRun: () -> Boolean,
    private val launchValidation: (suspend () -> Unit) -> Unit,
) {
    fun admit(
        isCurrent: () -> Boolean,
        validate: suspend () -> Boolean,
        prepare: (Long) -> Unit,
    ) {
        if (!isCurrent()) return
        submit(beginLoad(), isCurrent, validate, prepare)
    }

    fun submit(
        generation: Long,
        isCurrent: () -> Boolean,
        validate: suspend () -> Boolean,
        prepare: (Long) -> Unit,
    ) {
        enqueue(generation) queued@{
            if (!isCurrent()) return@queued
            launchValidation validation@{
                if (!isCurrent() || !validate() || !isCurrent()) return@validation
                if (!canRun()) {
                    submit(generation, isCurrent, validate, prepare)
                    return@validation
                }
                enqueue(generation) {
                    if (isCurrent()) prepare(generation)
                }
            }
        }
    }
}
