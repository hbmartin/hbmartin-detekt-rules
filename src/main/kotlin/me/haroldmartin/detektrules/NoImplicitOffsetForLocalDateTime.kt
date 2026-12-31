package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaEnumEntrySymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelectorOrThis

/**
 * Reports code that treats a local date-time as a point in time without saying which offset it has.
 * A `LocalDateTime` is a reading of a wall clock. Where clocks go back, one reading names two
 * instants an hour apart, and where they go forward, some readings never happen. Code that ignores
 * this is right all year and wrong for an hour or two around each change.
 *
 * Four shapes are reported:
 *
 * - `java.time`: `localDateTime.atZone(zone)`, `ZonedDateTime.of(..., zone)`, and
 *   `ZonedDateTime.ofLocal(local, zone, null)` pick the earlier offset in an overlap and shift the
 *   time in a gap. Not reported when the zone is a `ZoneOffset`, when the result goes straight to
 *   `withEarlierOffsetAtOverlap()` or `withLaterOffsetAtOverlap()` (which settle overlaps), or for
 *   `ofLocal` with a non-null preferred offset and `ofStrict` (which rejects gaps too). A preferred
 *   offset that can be null is reported, since `ofLocal` picks for itself whenever it is.
 * - kotlinx-datetime: `localDateTime.toInstant(timeZone)` does the same. Since 0.9.0 it is
 *   deprecated in favor of `toInstant(timeZone, TransitionHandler)`, which is not reported, and
 *   neither are `UtcOffset` or `FixedOffsetTimeZone` (including `TimeZone.UTC`).
 * - `Duration.between`, a time-based `ChronoUnit` such as `ChronoUnit.MINUTES.between`, and
 *   `LocalDateTime.until` with one, on `java.time.LocalDateTime` values: the result ignores the
 *   clock changes between them. Date-based units such as `ChronoUnit.DAYS` count calendar days and
 *   are not reported.
 * - An order comparison (`<`, `>`, `<=`, `>=`, `compareTo`, `isBefore`, `isAfter`) whose two sides
 *   were both just taken from a point in time, with `ZonedDateTime`/`OffsetDateTime`'s
 *   `toLocalDateTime()` or `toLocalTime()`, `OffsetTime.toLocalTime()`,
 *   `LocalDateTime.ofInstant(...)`, `LocalTime.ofInstant(...)`, or kotlinx-datetime's
 *   `Instant.toLocalDateTime(...)`: the conversion dropped the offsets that decide the order.
 *
 * <noncompliant>
 * val start = localStart.atZone(zone).toInstant()
 * val length = Duration.between(localStart, localEnd)
 * val isEarlier = a.toLocalDateTime() < b.toLocalDateTime()
 * </noncompliant>
 *
 * <compliant>
 * val start = localStart.atZone(zone).withEarlierOffsetAtOverlap().toInstant()
 * val length = Duration.between(zonedStart, zonedEnd)
 * val isEarlier = a.toInstant() < b.toInstant()
 * </compliant>
 */
class NoImplicitOffsetForLocalDateTime(config: Config) :
    Rule(
        config,
        "A local date-time has no offset, so converting, subtracting, or ordering it as if it were a point in " +
            "time goes wrong around daylight-saving changes.",
    ),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val message = analyzeWithSession(expression) { problemWith(expression) } ?: return
        report(Finding(entity = Entity.from(expression.getQualifiedExpressionForSelectorOrThis()), message = message))
    }

    override fun visitBinaryExpression(expression: KtBinaryExpression) {
        super.visitBinaryExpression(expression)
        if (expression.operationToken !in ORDER_TOKENS) return
        val isLossy = analyzeWithSession(expression) {
            isDerivedLocal(expression.left) && isDerivedLocal(expression.right)
        }
        if (isLossy) report(Finding(entity = Entity.from(expression), message = ORDER_MESSAGE))
    }
}

private fun KaSession.problemWith(call: KtCallExpression): String? {
    val resolved = resolvedFunctionCall(call)
    val name = resolved?.run { symbol.fqNameString }
    return when {
        resolved == null || name == null -> null
        name in ZONING_FQ_NAMES -> ZONE_MESSAGE.takeIf { picksOffset(call, resolved) }
        name in KOTLINX_TO_INSTANT_FQ_NAMES -> TRANSITION_MESSAGE.takeIf { leavesTransitionImplicit(resolved) }
        name in ELAPSED_FQ_NAMES -> ELAPSED_MESSAGE.takeIf { measuresLocalDateTimes(call, name) }
        else -> ORDER_MESSAGE.takeIf { comparesDerivedLocals(call, resolved) }
    }
}

// A `ZoneOffset` is one fixed offset. Any other zone can have a gap or an overlap at this local time, unless the
// caller names a non-null offset to prefer or settles the overlap on the result.
private fun KaSession.picksOffset(call: KtCallExpression, resolved: KaFunctionCall<*>): Boolean {
    val arguments = resolved.valueArgumentMapping.entries.associate {
        it.value.symbol.returnType.fqNameString to it.key
    }
    val isFixedOffset = arguments[ZONE_ID_FQ_NAME]?.let(::effectiveExpressionType)
        ?.let { isOrExtendsAnyOf(it, ZONE_OFFSET_FQ_NAMES) } == true
    val isOffsetPreferred = arguments[ZONE_OFFSET_FQ_NAME]?.let(::effectiveExpressionType)
        ?.let { !it.lowerBoundIfFlexible().isNullable } == true
    return !isFixedOffset && !isOffsetPreferred && !isOverlapSettled(call)
}

// `local.atZone(zone).withEarlierOffsetAtOverlap()`
private fun KaSession.isOverlapSettled(call: KtCallExpression): Boolean {
    val value = generateSequence<KtExpression>(call) { it.outerValueWrapper() }.lastOrNull() ?: call
    val next = (value.parent as? KtQualifiedExpression)
        ?.takeIf { it.receiverExpression == value }
        ?.selectorExpression as? KtCallExpression
    return next?.let { resolvedFunction(it) }?.let { matchesOrOverrides(it, OVERLAP_SETTLING_FQ_NAMES) } == true
}

// kotlinx-datetime's `toInstant` in a `TimeZone` that is not a fixed offset, without a `TransitionHandler`. The zone
// is a parameter, a context parameter, or the `TimeZone` that the member extension is called in. Checking the
// argument's effective type also exempts `TimeZone.UTC` and `FixedOffsetTimeZone` on kotlinx-datetime < 0.9.0.
private fun KaSession.leavesTransitionImplicit(resolved: KaFunctionCall<*>): Boolean {
    val function = resolved.symbol
    val given = (function.valueParameters + function.contextParameters).map { it.returnType.fqNameString }
    val zoneArg = resolved.valueArgumentMapping.entries
        .firstOrNull { it.value.symbol.returnType.fqNameString == KOTLINX_TIME_ZONE_FQ_NAME }
        ?.key
    val isFixedZoneArg = zoneArg?.let(::effectiveExpressionType)
        ?.let { isOrExtendsAnyOf(it, KOTLINX_FIXED_OFFSET_ZONE_FQ_NAMES) } == true
    val isInZone = KOTLINX_TIME_ZONE_FQ_NAME in given ||
        resolved.dispatchReceiver?.run { type.fqNameString } == KOTLINX_TIME_ZONE_FQ_NAME
    val isLocal = function.receiverParameter?.run { returnType.fqNameString } == KOTLINX_LOCAL_DATE_TIME_FQ_NAME
    return isLocal && isInZone && !isFixedZoneArg && KOTLINX_TRANSITION_HANDLER_FQ_NAME !in given
}

// `Duration.between(a, b)`, `ChronoUnit.HOURS.between(a, b)`, and `a.until(b, ChronoUnit.HOURS)`. A unit counts when
// it resolves to one of the time-based `ChronoUnit` entries, since a count of days or months is on the calendar.
private fun KaSession.measuresLocalDateTimes(call: KtCallExpression, name: String): Boolean {
    val arguments = call.valueArguments.map { it.getArgumentExpression() }
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    return when (name) {
        DURATION_BETWEEN_FQ_NAME -> arguments.isNotEmpty() && arguments.any { isJavaLocalDateTime(it) }
        UNTIL_FQ_NAME -> isJavaLocalDateTime(arguments.firstOrNull()) && isTimeBasedUnit(arguments.lastOrNull())
        else -> isTimeBasedUnit(receiver) && arguments.isNotEmpty() && arguments.all { isJavaLocalDateTime(it) }
    }
}

private fun KaSession.isJavaLocalDateTime(expression: KtExpression?): Boolean =
    expression?.let(::effectiveExpressionType)?.fqNameString == LOCAL_DATE_TIME_FQ_NAME

// The entry that the name (or a local `val` holding it) stands for decides, so import aliases and local aliases work.
private fun KaSession.isTimeBasedUnit(expression: KtExpression?): Boolean {
    val written = expression?.let { definitionOf(it) } ?: return false
    val symbol = (valueIdentity(written) as? ValueIdentity.Singleton)?.symbol as? KaEnumEntrySymbol
    return symbol?.fqNameString in TIME_BASED_UNIT_FQ_NAMES
}

// `a.isBefore(b)`, `a.isAfter(b)`, and `a.compareTo(b)`
private fun KaSession.comparesDerivedLocals(call: KtCallExpression, resolved: KaFunctionCall<*>): Boolean {
    val name = resolved.symbol.name?.asString()
    val receiver = call.getQualifiedExpressionForSelector()?.receiverExpression
    val argument = call.valueArguments.singleOrNull()?.getArgumentExpression()
    return name in ORDER_FUNCTION_NAMES && isDerivedLocal(receiver) && isDerivedLocal(argument)
}

// A local date-time or time that was just taken from a value with an offset, directly or through a stable `val`.
private fun KaSession.isDerivedLocal(expression: KtExpression?): Boolean {
    val written = expression?.let { definitionOf(it) }
    val call = (written as? KtQualifiedExpression)?.selectorExpression ?: written
    return (call as? KtCallExpression)
        ?.let { resolvedFunction(it) }
        ?.let { matchesOrOverrides(it, DERIVING_FQ_NAMES) } == true
}

private fun KaSession.effectiveExpressionType(expression: KtExpression): KaType? {
    val plain = KtPsiUtil.safeDeparenthesize(expression)
    return plain.smartCastInfo?.smartCastType ?: plain.expressionType
}

private const val ZONE_MESSAGE = "This picks an offset for a local date-time by itself: the earlier one where " +
    "clocks go back, and a later time where they go forward. Settle overlaps with withEarlierOffsetAtOverlap(), " +
    "withLaterOffsetAtOverlap(), or ZonedDateTime.ofLocal with a non-null preferred offset, or use ofStrict to " +
    "reject gaps too"

private const val TRANSITION_MESSAGE = "toInstant(timeZone) picks an offset for a local date-time by itself " +
    "where clocks change. Pass a TransitionHandler to say what should happen, or convert with a UtcOffset"

private const val ELAPSED_MESSAGE = "The time between two LocalDateTime values ignores the clock changes between " +
    "them. Measure between Instant or ZonedDateTime values"

private const val ORDER_MESSAGE = "Both sides dropped their offsets, so the order is wrong where clocks go back. " +
    "Compare the Instant or ZonedDateTime values that they came from"

private const val LOCAL_DATE_TIME_FQ_NAME = "java.time.LocalDateTime"

private const val ZONE_ID_FQ_NAME = "java.time.ZoneId"

private const val ZONE_OFFSET_FQ_NAME = "java.time.ZoneOffset"

private val ZONE_OFFSET_FQ_NAMES = setOf(ZONE_OFFSET_FQ_NAME)

private const val DURATION_BETWEEN_FQ_NAME = "java.time.Duration.between"

private const val UNTIL_FQ_NAME = "java.time.LocalDateTime.until"

private const val KOTLINX_LOCAL_DATE_TIME_FQ_NAME = "kotlinx.datetime.LocalDateTime"

private const val KOTLINX_TIME_ZONE_FQ_NAME = "kotlinx.datetime.TimeZone"

private val KOTLINX_FIXED_OFFSET_ZONE_FQ_NAMES = setOf("kotlinx.datetime.FixedOffsetTimeZone")

private const val KOTLINX_TRANSITION_HANDLER_FQ_NAME = "kotlinx.datetime.TransitionHandler"

private val ORDER_TOKENS = setOf(KtTokens.LT, KtTokens.GT, KtTokens.LTEQ, KtTokens.GTEQ)

private val ORDER_FUNCTION_NAMES = setOf("isBefore", "isAfter", "compareTo")

private val OVERLAP_SETTLING_FQ_NAMES = setOf(
    "java.time.ZonedDateTime.withEarlierOffsetAtOverlap",
    "java.time.ZonedDateTime.withLaterOffsetAtOverlap",
    "java.time.chrono.ChronoZonedDateTime.withEarlierOffsetAtOverlap",
    "java.time.chrono.ChronoZonedDateTime.withLaterOffsetAtOverlap",
)

private val ZONING_FQ_NAMES = setOf(
    "java.time.LocalDateTime.atZone",
    "java.time.chrono.ChronoLocalDateTime.atZone",
    "java.time.ZonedDateTime.of",
    "java.time.ZonedDateTime.ofLocal",
)

private val KOTLINX_TO_INSTANT_FQ_NAMES = setOf("kotlinx.datetime.toInstant", "kotlinx.datetime.TimeZone.toInstant")

private val ELAPSED_FQ_NAMES = setOf(
    DURATION_BETWEEN_FQ_NAME,
    UNTIL_FQ_NAME,
    "java.time.temporal.ChronoUnit.between",
    "java.time.temporal.TemporalUnit.between",
)

private val TIME_BASED_UNIT_FQ_NAMES = setOf("NANOS", "MICROS", "MILLIS", "SECONDS", "MINUTES", "HOURS", "HALF_DAYS")
    .map { "java.time.temporal.ChronoUnit.$it" }
    .toSet()

private val DERIVING_FQ_NAMES = setOf(
    "java.time.ZonedDateTime.toLocalDateTime",
    "java.time.ZonedDateTime.toLocalTime",
    "java.time.chrono.ChronoZonedDateTime.toLocalDateTime",
    "java.time.chrono.ChronoZonedDateTime.toLocalTime",
    "java.time.OffsetDateTime.toLocalDateTime",
    "java.time.OffsetDateTime.toLocalTime",
    "java.time.OffsetTime.toLocalTime",
    "java.time.LocalDateTime.ofInstant",
    "java.time.LocalTime.ofInstant",
    "kotlinx.datetime.toLocalDateTime",
    "kotlinx.datetime.TimeZone.toLocalDateTime",
)
