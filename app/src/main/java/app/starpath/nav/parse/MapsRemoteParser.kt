package app.starpath.nav.parse

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import app.starpath.nav.model.NavManeuver
import app.starpath.nav.model.NavState
import app.starpath.nav.model.NavUpdate

/**
 * Lightweight Maps notification parser: `largeIcon` arrow pixels first,
 * `extras` text as fallback.
 *
 * Deliberately no RemoteViews inflation (no `createPackageContext`,
 * `LayoutInflater`, view-id maps): it was heavy, fragile across Maps
 * releases, and unnecessary once the icon classifier handles icon-only
 * instructions ("40 m" + street → `◀◀`/`▶▶` via moments).
 * [IconClassifier] decides direction when confident; [GMapsParser] covers
 * the rest (street/trip, rerouting, text-only verbs, icon-missing frames).
 */
object MapsRemoteParser {

    /** Where the winning update came from. */
    enum class Source { EXTRAS, ICON, NONE }

    /**
     * Hidden framework extra (API 36+): the Live Updates status-chip text,
     * set via `Builder.setShortCriticalText`. Google Maps is the reference
     * adopter of promoted/Live-Update navigation notifications, which can
     * leave the classic title/text extras empty (issue #4).
     */
    private const val SHORT_CRITICAL_TEXT_KEY = "android.shortCriticalText"

    /**
     * sbn + extras snapshot for the [LastParse] debug ring. Pure data, so
     * `LastParse` stays Android-free. Captured for every Maps post — parsed,
     * dropped (not ongoing), or blocked — so a notification-format change
     * shows what Maps actually posted instead of silently vanishing.
     */
    data class PostInfo(
        val id: Int,
        val tag: String?,
        val groupKey: String,
        val isGroup: Boolean,
        val isGroupSummary: Boolean,
        val ongoing: Boolean,
        val flagsHex: String,
        val channel: String,
        /** Style class short name, e.g. `ProgressStyle` ("" when default). */
        val template: String,
        /** `android.requestPromotedOngoing` — Live Updates promotion request. */
        val promoted: Boolean,
        val hasLargeIcon: Boolean,
        /** All known text fields (blanks kept) incl. the Live Updates chip text. */
        val texts: Map<String, String>,
    )

    /**
     * Full pipeline result for one Maps post, including everything the
     * on-device debug screen needs. [iconManeuver] is the classifier verdict
     * on the Maps arrow pixels (null when no icon was captured);
     * [appliedIcon] is true when the icon decided the final maneuver.
     * [info] is the raw sbn/extras snapshot for the debug ring.
     */
    data class Outcome(
        val update: NavUpdate?,
        val source: Source,
        val iconManeuver: NavManeuver?,
        val iconScore: Double,
        val appliedIcon: Boolean,
        val note: String,
        /** 16 `#`/`.` mask rows used by the icon classifier ("" when skipped). */
        val maskArt: String = "",
        /** Confidence per direction, e.g. "L=0.86 R=0.00 U=0.00". */
        val headScores: String = "",
        val info: PostInfo? = null,
    )

    /**
     * Every text field StarPath knows about, blanks included so the debug
     * ring shows exactly what Maps sent. `shortCritical` is the Live Updates
     * chip text; `ticker` is diagnostics-only (deprecated, often noise — it
     * must not poison street extraction, so it is never parsed).
     */
    fun readTexts(extras: Bundle, ticker: CharSequence?): LinkedHashMap<String, String> = linkedMapOf(
        "title" to extras.getString(Notification.EXTRA_TITLE).orEmpty(),
        "text" to extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
        "bigText" to extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty(),
        "textLines" to (extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString(" | ") { it.toString() }.orEmpty()),
        "subText" to extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty(),
        "infoText" to extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString().orEmpty(),
        "summaryText" to extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString().orEmpty(),
        "shortCritical" to extras.getString(SHORT_CRITICAL_TEXT_KEY).orEmpty(),
        "ticker" to ticker?.toString().orEmpty(),
    )

    /**
     * sbn/extras snapshot without parsing — cheap enough to run for posts
     * that are dropped before parsing (not ongoing) or blocked from delivery.
     */
    @Suppress("DEPRECATION")
    fun readPostInfo(sbn: StatusBarNotification): PostInfo {
        val notification = sbn.notification
        val extras = notification.extras
        return PostInfo(
            id = sbn.id,
            tag = sbn.tag,
            groupKey = sbn.groupKey.orEmpty(),
            isGroup = sbn.isGroup,
            isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            ongoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            flagsHex = "0x" + Integer.toHexString(notification.flags),
            channel = notification.channelId.orEmpty(),
            template = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
                .substringAfterLast('.').substringAfterLast('$'),
            promoted = extras.getBoolean("android.requestPromotedOngoing", false),
            hasLargeIcon = notification.getLargeIcon() != null,
            texts = readTexts(extras, notification.tickerText),
        )
    }

    internal data class Resolved(
        val update: NavUpdate?,
        val source: Source,
        val appliedIcon: Boolean,
        val note: String,
    )

    /**
     * Pure icon-vs-text arbitration (JVM-tested): the final update when the
     * icon verdict is confident.
     * - Text verdict exists: the icon overrides its maneuver ([Source.EXTRAS]
     *   kept, [Resolved.appliedIcon] true), with a note only when it changed.
     * - No text verdict ([textUpdate] null, e.g. Live Update layouts with
     *   empty extras): synthesize the update from the icon alone —
     *   [Source.ICON], empty street (never a fake street), trip line only
     *   when [tripCandidate] looks like one (subText feeds the trip line
     *   only, never distance).
     * - A DESTINATION verdict far from arrival is suppressed: far away the
     *   icon is a lookalike (roundabout loop, pin+road), so keep the text
     *   verdict or stay null — never a false DEST.
     */
    internal fun resolveUpdate(
        textUpdate: NavUpdate?,
        icon: NavManeuver,
        tripCandidate: String,
    ): Resolved {
        val trip = tripCandidate.takeIf { GMapsParser.looksLikeTripLine(it) }.orEmpty()
        if (textUpdate == null) {
            if (icon == NavManeuver.DESTINATION && !GMapsParser.isPlausibleDestination(trip)) {
                return Resolved(null, Source.NONE, false, " icon DEST suppressed (trip far)")
            }
            return Resolved(NavUpdate(icon, "", trip, NavState.ENROUTE), Source.ICON, true, "")
        }
        if (icon == NavManeuver.DESTINATION && !GMapsParser.isPlausibleDestination(textUpdate.tripLine)) {
            return Resolved(textUpdate, Source.EXTRAS, false, " icon DEST suppressed (trip far)")
        }
        val note = when {
            textUpdate.maneuver == icon -> ""
            textUpdate.maneuver == NavManeuver.UNKNOWN -> " icon→$icon"
            else -> " icon→$icon over text ${textUpdate.maneuver}"
        }
        return Resolved(textUpdate.copy(maneuver = icon), Source.EXTRAS, true, note)
    }

    /**
     * End-to-end parse: largeIcon pixels first, extras text as fallback.
     * Never throws; a null [Outcome.update] with a note means "nothing
     * usable" and the caller should skip the post.
     */
    fun parseOutcome(sbn: StatusBarNotification, context: Context): Outcome {
        val info = readPostInfo(sbn)
        val texts = info.texts
        val rawTextLines = sbn.notification.extras
            .getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.map { it.toString() }.orEmpty()
        var update = GMapsParser.parse(
            title = texts["title"],
            text = texts["text"],
            bigText = texts["bigText"],
            textLines = rawTextLines,
            subText = texts["subText"],
            extraLines = listOfNotNull(texts["infoText"], texts["summaryText"], texts["shortCritical"]),
        )
        var source = if (update != null) Source.EXTRAS else Source.NONE

        // Icon-first, independent of the text verdict: the arrow is the
        // direction signal (language-free, immune to ambiguous phrasing like
        // bare "toward X" — field case turn_right_with_toward_text). Text is
        // the fallback for icon-missing or low-confidence frames; moments
        // (topMeanX − bottomMeanX) ignore shaft thickness/style. The
        // classifier also runs when the text parse failed, so icon-only
        // frames (Live Updates layouts with empty extras, issue #4) still
        // produce a turn instead of dying as "no parsable content".
        var iconManeuver: NavManeuver? = null
        var iconScore = 0.0
        var appliedIcon = false
        var maskArt = ""
        var headScores = ""
        var suppressNote = ""
        if (update == null || update.state == NavState.ENROUTE) {
            val pixels = parseIconPixels(sbn, context)
            if (pixels != null) {
                val detail = IconClassifier.classifyDetailed(pixels)
                iconManeuver = detail.maneuver
                iconScore = detail.score
                maskArt = detail.maskArt
                headScores = detail.scores.entries.joinToString(" ") { (m, s) ->
                    val tag = when (m) {
                        NavManeuver.TURN_LEFT -> "L"
                        NavManeuver.TURN_RIGHT -> "R"
                        NavManeuver.STRAIGHT -> "S"
                        NavManeuver.DESTINATION -> "D"
                        else -> "U"
                    }
                    "$tag=%.2f".format(s)
                }
                if (detail.maneuver != NavManeuver.UNKNOWN) {
                    val resolved = resolveUpdate(update, detail.maneuver, texts["subText"].orEmpty())
                    update = resolved.update
                    if (update != null) source = resolved.source
                    appliedIcon = resolved.appliedIcon
                    suppressNote = resolved.note
                }
            }
        }

        if (update == null) {
            return Outcome(
                update = null,
                source = Source.NONE,
                iconManeuver = iconManeuver,
                iconScore = iconScore,
                appliedIcon = appliedIcon,
                note = "no parsable content" + suppressNote,
                maskArt = maskArt,
                headScores = headScores,
                info = info,
            )
        }

        return Outcome(
            update = update,
            source = source,
            iconManeuver = iconManeuver,
            iconScore = iconScore,
            appliedIcon = appliedIcon,
            maskArt = maskArt,
            headScores = headScores,
            note = buildString {
                append("source=$source")
                append(suppressNote)
            },
            info = info,
        )
    }

    /**
     * Captures the Maps direction arrow pixels from the notification's
     * large icon. Returns null when no bitmap is available.
     */
    fun parseIconPixels(
        sbn: StatusBarNotification,
        context: Context,
    ): IconClassifier.IconPixels? {
        return try {
            if (Build.VERSION.SDK_INT < 23) return null
            val icon = sbn.notification.getLargeIcon() ?: return null
            val drawable = icon.loadDrawable(context) as? BitmapDrawable ?: return null
            toPixels(drawable.bitmap)
        } catch (_: Exception) {
            null
        }
    }

    private fun toPixels(bitmap: Bitmap): IconClassifier.IconPixels? {
        return try {
            val safe = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            } ?: return null
            val pixels = IntArray(safe.width * safe.height)
            safe.getPixels(pixels, 0, safe.width, 0, 0, safe.width, safe.height)
            IconClassifier.IconPixels(safe.width, safe.height, pixels)
        } catch (_: Exception) {
            null
        }
    }
}
