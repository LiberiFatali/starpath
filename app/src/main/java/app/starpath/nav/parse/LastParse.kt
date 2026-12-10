package app.starpath.nav.parse

/**
 * Latest Maps post records, kept in memory for the on-device debug screen in
 * `MainActivity` ("Last notification"). Phone-only debugging (no adb) depends
 * on this: the user copies/shares the dump when a direction is wrong.
 *
 * Keeps a small ring of the last [MAX_POSTS] Maps posts — parsed, dropped
 * before parsing (not ongoing), or skipped (delivery blocked) — so a
 * notification-format change (e.g. Android 16+ Live Updates) shows what Maps
 * actually posted instead of silently vanishing. Ephemeral by design:
 * in-memory only, never persisted; notification content leaves the phone
 * only through the explicit copy/share debug buttons.
 */
object LastParse {

    const val MAX_POSTS = 5

    @Volatile
    var current: String = "No Maps notification seen yet."
        private set

    @Volatile
    var timestampMs: Long = 0L
        private set

    /** Most recent post dumps, newest first ([current] is posts[0]). */
    @Volatile
    var posts: List<String> = emptyList()
        private set

    fun store(outcome: MapsRemoteParser.Outcome) {
        timestampMs = System.currentTimeMillis()
        val dump = buildString {
            appendLine("time=${now()}")
            appendLine("kind=parsed")
            appendLine("note=${outcome.note}")
            appendMeta(outcome.info)
            val u = outcome.update
            if (u == null) {
                appendLine("update=null")
            } else {
                appendLine("maneuver=${u.maneuver} state=${u.state}")
                appendLine("street='${u.street}'")
                appendLine("trip='${u.tripLine}'")
            }
            appendLine(
                "icon=${outcome.iconManeuver} " +
                    "score=${"%.2f".format(outcome.iconScore)} " +
                    "applied=${outcome.appliedIcon}",
            )
            if (outcome.headScores.isNotBlank()) appendLine("heads=${outcome.headScores}")
            if (outcome.maskArt.isNotBlank()) {
                appendLine("mask:")
                outcome.maskArt.lines().forEach { appendLine("  $it") }
            }
            appendFields(outcome.info?.texts.orEmpty())
        }
        record(dump)
    }

    /** Delivery blocked (both/neither companion app) — no parse happened. */
    fun storeSkipped(reason: String, info: MapsRemoteParser.PostInfo? = null) {
        timestampMs = System.currentTimeMillis()
        record(simpleDump("skipped", reason, info))
    }

    /** Dropped before parsing (e.g. not ongoing) — recorded, never delivered. */
    fun storeDropped(info: MapsRemoteParser.PostInfo, reason: String) {
        timestampMs = System.currentTimeMillis()
        record(simpleDump("dropped", reason, info))
    }

    /** Debug-screen text: the whole ring, oldest last, for copy/share. */
    fun debugDump(): String {
        if (posts.size <= 1) return current
        return buildString {
            append(current)
            posts.drop(1).forEachIndexed { i, post ->
                appendLine()
                appendLine()
                appendLine("── earlier post ${i + 2}/${posts.size} ──")
                append(post.trimEnd())
            }
        }
    }

    private fun record(dump: String) {
        current = dump
        posts = (listOf(dump) + posts).take(MAX_POSTS)
    }

    private fun simpleDump(kind: String, reason: String, info: MapsRemoteParser.PostInfo?): String =
        buildString {
            appendLine("time=${now()}")
            appendLine("kind=$kind")
            appendLine("note=$reason")
            appendMeta(info)
            appendFields(info?.texts.orEmpty())
        }

    private fun StringBuilder.appendMeta(info: MapsRemoteParser.PostInfo?) {
        if (info == null) return
        appendLine(
            "meta: id=${info.id} tag=${info.tag ?: "null"} flags=${info.flagsHex} " +
                "ongoing=${info.ongoing} groupSummary=${info.isGroupSummary} inGroup=${info.isGroup} " +
                "channel=${info.channel} template=${info.template} promoted=${info.promoted} " +
                "largeIcon=${info.hasLargeIcon}",
        )
        appendLine("groupKey=${info.groupKey.take(60)}")
    }

    private fun StringBuilder.appendFields(texts: Map<String, String>) {
        appendLine("fields:")
        val present = texts.filterValues { it.isNotBlank() }
        if (present.isEmpty()) {
            appendLine("  (none)")
        } else {
            for ((k, v) in present) {
                val trimmed = if (v.length <= 80) v else v.take(77) + "..."
                appendLine("  $k='$trimmed'")
            }
        }
    }

    private fun now(): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
}
