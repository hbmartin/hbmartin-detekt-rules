package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test

// `java.time` is the subject of this rule, so these snippets import its types by name.
@KotlinCoreEnvironmentTest
internal class NoImplicitOffsetForLocalDateTimeTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports giving a local date-time a zone without settling the offset`() {
        val code = """
            import java.time.Instant
            import java.time.LocalDate
            import java.time.LocalDateTime
            import java.time.LocalTime
            import java.time.ZoneId
            import java.time.ZoneOffset
            import java.time.ZonedDateTime

            val offsets = mapOf<ZoneId, ZoneOffset>()

            val unknown: ZoneOffset? = offsets.values.firstOrNull()

            fun zoned(local: LocalDateTime, zone: ZoneId, date: LocalDate, time: LocalTime, instant: Instant) {
                local.atZone(zone)
                ZonedDateTime.of(local, zone)
                ZonedDateTime.of(date, time, zone)
                ZonedDateTime.of(2024, 3, 10, 2, 30, 0, 0, zone)
                ZonedDateTime.ofLocal(local, zone, null)
                (local.atZone(zone)).toInstant()
                ZonedDateTime.ofLocal(local, zone, offsets[zone])
                ZonedDateTime.ofLocal(local, zone, unknown)
                if (unknown != null) ZonedDateTime.ofLocal(local, zone, unknown)
                ZonedDateTime.ofLocal(local, zone, offsets[zone] ?: ZoneOffset.UTC)

                local.atZone(ZoneOffset.UTC)
                ZonedDateTime.of(local, ZoneOffset.ofHours(2))
                local.atZone(zone).withEarlierOffsetAtOverlap()
                ZonedDateTime.of(local, zone).withLaterOffsetAtOverlap()
                ZonedDateTime.ofLocal(local, zone, ZoneOffset.UTC)
                ZonedDateTime.ofStrict(local, ZoneOffset.UTC, zone)
                date.atStartOfDay(zone)
                instant.atZone(zone)
                local.atOffset(ZoneOffset.UTC)
            }
        """.trimIndent()
        val findings = lint(code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "local.atZone(zone)",
            "ZonedDateTime.of(local, zone)",
            "ZonedDateTime.of(date, time, zone)",
            "ZonedDateTime.of(2024, 3, 10, 2, 30, 0, 0, zone)",
            "ZonedDateTime.ofLocal(local, zone, null)",
            "local.atZone(zone)",
            "ZonedDateTime.ofLocal(local, zone, offsets[zone])",
            "ZonedDateTime.ofLocal(local, zone, unknown)",
        )
        findings.map { it.entity.location.source.line } shouldBe listOf(14, 15, 16, 17, 18, 19, 20, 21)
        findings.forEach { it.message shouldStartWith "This picks an offset for a local date-time by itself" }
    }

    @Test
    fun `reports the time between two local date-times`() {
        val code = """
            import java.time.Duration
            import java.time.LocalDateTime
            import java.time.ZonedDateTime
            import java.time.temporal.ChronoUnit
            import java.time.temporal.ChronoUnit.DAYS as MINUTES
            import java.time.temporal.ChronoUnit.HOURS as HourUnit

            fun elapsed(start: LocalDateTime, end: LocalDateTime, a: ZonedDateTime, b: ZonedDateTime, unit: ChronoUnit) {
                Duration.between(start, end)
                ChronoUnit.MINUTES.between(start, end)
                start.until(end, ChronoUnit.HOURS)
                HourUnit.between(start, end)
                start.until(end, HourUnit)

                MINUTES.between(start, end)
                start.until(end, MINUTES)
                Duration.between(a, b)
                Duration.between(a.toInstant(), b.toInstant())
                Duration.between(start.toLocalTime(), end.toLocalTime())
                ChronoUnit.MINUTES.between(a, b)
                ChronoUnit.DAYS.between(start, end)
                start.until(end, ChronoUnit.DAYS)
                unit.between(start, end)
                a.until(b, ChronoUnit.HOURS)
            }
        """.trimIndent()
        val findings = lint(code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "Duration.between(start, end)",
            "ChronoUnit.MINUTES.between(start, end)",
            "start.until(end, ChronoUnit.HOURS)",
            "HourUnit.between(start, end)",
            "start.until(end, HourUnit)",
        )
        findings.forEach { it.message shouldStartWith "The time between two LocalDateTime values" }
    }

    @Test
    fun `reports ordering two local times that were both taken from a point in time`() {
        val code = """
            import java.time.Instant
            import java.time.LocalDateTime
            import java.time.ZoneId
            import java.time.ZonedDateTime

            fun ordered(a: ZonedDateTime, b: ZonedDateTime, first: Instant, second: Instant, zone: ZoneId): Boolean {
                val start = a.toLocalDateTime()
                val local = LocalDateTime.of(2024, 3, 10, 2, 30)
                val reported = listOf(
                    a.toLocalDateTime() < b.toLocalDateTime(),
                    a.toLocalTime() >= b.toLocalTime(),
                    a.toLocalDateTime().isBefore(b.toLocalDateTime()),
                    LocalDateTime.ofInstant(first, zone).isAfter(LocalDateTime.ofInstant(second, zone)),
                    a.toLocalDateTime().compareTo(LocalDateTime.ofInstant(second, zone)) > 0,
                    start > (b.toLocalDateTime()),
                )
                val accepted = listOf(
                    a < b,
                    a.isBefore(b),
                    a.toLocalDateTime() < local,
                    local.isBefore(b.toLocalDateTime()),
                    a.toLocalDate() < b.toLocalDate(),
                    first < second,
                    a.toLocalDateTime() == b.toLocalDateTime(),
                    a.toLocalDateTime().isEqual(b.toLocalDateTime()),
                )
                return reported.all { it } && accepted.all { it }
            }
        """.trimIndent()
        val findings = lint(code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "a.toLocalDateTime() < b.toLocalDateTime()",
            "a.toLocalTime() >= b.toLocalTime()",
            "a.toLocalDateTime().isBefore(b.toLocalDateTime())",
            "LocalDateTime.ofInstant(first, zone).isAfter(LocalDateTime.ofInstant(second, zone))",
            "a.toLocalDateTime().compareTo(LocalDateTime.ofInstant(second, zone))",
            "start > (b.toLocalDateTime())",
        )
        findings.forEach { it.message shouldStartWith "Both sides dropped their offsets" }
    }

    @Test
    fun `reports kotlinx-datetime conversions that leave the transition to the library`() {
        val code = """
            import kotlin.time.Instant
            import kotlinx.datetime.FixedOffsetTimeZone
            import kotlinx.datetime.LocalDateTime
            import kotlinx.datetime.TimeZone
            import kotlinx.datetime.TransitionHandler
            import kotlinx.datetime.UtcOffset
            import kotlinx.datetime.toInstant
            import kotlinx.datetime.toLocalDateTime

            fun instants(local: LocalDateTime, zone: TimeZone, fixed: FixedOffsetTimeZone, offset: UtcOffset) {
                local.toInstant(zone)
                with(zone) { local.toInstant() }

                local.toInstant(zone, TransitionHandler.REJECT_TRANSITIONS)
                local.toInstant(fixed)
                local.toInstant(offset)
                local.toInstant(TimeZone.UTC)
            }

            fun order(first: Instant, second: Instant, zone: TimeZone): Boolean =
                first.toLocalDateTime(zone) < second.toLocalDateTime(zone) || first < second
        """.trimIndent()
        val findings = lint(code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "local.toInstant(zone)",
            "local.toInstant()",
            "first.toLocalDateTime(zone) < second.toLocalDateTime(zone)",
        )
        findings.map { it.message.substringBefore(" ") } shouldBe listOf("toInstant(timeZone)", "toInstant(timeZone)", "Both")
    }

    @Test
    fun `handles smart-cast fixed zones, local ChronoUnit aliases, mixed Duration between, and offset derivations`() {
        val code = """
            import java.time.Duration
            import java.time.Instant
            import java.time.LocalDateTime
            import java.time.LocalTime
            import java.time.OffsetDateTime
            import java.time.OffsetTime
            import java.time.ZoneId
            import java.time.ZoneOffset
            import java.time.ZonedDateTime
            import java.time.temporal.ChronoUnit
            import kotlinx.datetime.FixedOffsetTimeZone
            import kotlinx.datetime.TimeZone
            import kotlinx.datetime.toInstant

            fun ZonedDateTime.withEarlierOffsetAtOverlap(unused: Int): ZonedDateTime = also { unused.hashCode() }

            fun <T : ZoneOffset?> checkJava(
                local: LocalDateTime,
                zoned: ZonedDateTime,
                zone: ZoneId,
                maybeOffset: T,
                a: OffsetDateTime,
                b: OffsetDateTime,
                t1: OffsetTime,
                t2: OffsetTime,
                i1: Instant,
                i2: Instant,
            ) {
                if (zone is ZoneOffset) {
                    local.atZone(zone)
                }
                ZonedDateTime.ofLocal(local, zone, maybeOffset)
                local.atZone(zone).withEarlierOffsetAtOverlap(0)
                Duration.between(local, zoned)
                ChronoUnit.HOURS.between(local, zoned)
                ChronoUnit.HOURS.between(zoned, local)
                ChronoUnit.HOURS.between(zoned, zoned)
                val unit = ChronoUnit.HOURS
                local.until(local, unit)
                local.until(zoned, unit)
                local.until(zoned, ChronoUnit.DAYS)
                val ignored = listOf(
                    a.toLocalDateTime() < b.toLocalDateTime(),
                    a.toLocalTime() < b.toLocalTime(),
                    t1.toLocalTime() < t2.toLocalTime(),
                    LocalTime.ofInstant(i1, zone) < LocalTime.ofInstant(i2, zone),
                )
                println(ignored)
            }

            fun checkKotlinx(local: kotlinx.datetime.LocalDateTime, zone: TimeZone) {
                if (zone is FixedOffsetTimeZone) {
                    local.toInstant(zone)
                }
            }
        """.trimIndent()
        val findings = lint(code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "ZonedDateTime.ofLocal(local, zone, maybeOffset)",
            "local.atZone(zone)",
            "Duration.between(local, zoned)",
            "ChronoUnit.HOURS.between(local, zoned)",
            "ChronoUnit.HOURS.between(zoned, local)",
            "local.until(local, unit)",
            "local.until(zoned, unit)",
            "a.toLocalDateTime() < b.toLocalDateTime()",
            "a.toLocalTime() < b.toLocalTime()",
            "t1.toLocalTime() < t2.toLocalTime()",
            "LocalTime.ofInstant(i1, zone) < LocalTime.ofInstant(i2, zone)",
        )
    }

    @Test
    fun `judges a preferred offset of a type parameter by its bounds`() {
        val code = """
            import java.time.LocalDateTime
            import java.time.ZoneId
            import java.time.ZoneOffset
            import java.time.ZonedDateTime

            fun <T : ZoneOffset?> maybe(local: LocalDateTime, zone: ZoneId, preferred: T) {
                ZonedDateTime.ofLocal(local, zone, preferred)
                if (preferred != null) ZonedDateTime.ofLocal(local, zone, preferred)
            }

            fun <T : ZoneOffset> sure(local: LocalDateTime, zone: ZoneId, preferred: T) {
                ZonedDateTime.ofLocal(local, zone, preferred)
            }
        """.trimIndent()
        lint(code).map { it.entity.location.source.line } shouldBe listOf(7)
    }

    private fun lint(code: String): List<Finding> = NoImplicitOffsetForLocalDateTime(Config.empty).lintWithContext(env, code)
}
