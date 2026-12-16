package kr.picklog.evcharger

import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 헛걸음 방지: 운영시간, 이용 제한, 주차 요금을 공공데이터 글(이용시간·안내)에서 읽어 배지로 만든다.
 * 운영시간 글은 형식이 제각각이라, 확실히 읽히는 경우만 '운영시간 아님'으로 판단한다.
 */

/** 한국 시각 기준 지금. */
data class Clock(val day: DayOfWeek, val minuteOfDay: Int) {
    val isWeekend get() = day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY

    companion object {
        fun now(): Clock {
            val t = ZonedDateTime.now(ZoneId.of("Asia/Seoul"))
            return Clock(t.dayOfWeek, t.hour * 60 + t.minute)
        }
    }
}

sealed class Hours {
    object Always : Hours()
    /** 지금 운영 중. untilMin은 오늘 종료 시각(분), 자정을 넘기면 null. */
    data class Open(val untilMin: Int?) : Hours()
    /** 지금 운영시간 아님. opensMin은 오늘 다시 여는 시각(분), 없으면 null. */
    data class Closed(val opensMin: Int?, val reason: String) : Hours()
    object WeekdayOnly : Hours()
    object Unknown : Hours()
}

enum class BadgeTone { GOOD, INFO, CAUTION, WARN }

data class Badge(val text: String, val tone: BadgeTone)

object Rules {
    private data class Range(val start: Int, val end: Int, val pos: Int, val endPos: Int, val kind: Kind)
    private enum class Kind { OPEN, CLOSURE, FEE }

    private const val T = """(\d{1,2})(?::(\d{2})\s*분?|\s*시\s*(?:(\d{1,2})\s*분|반)?|(\d{2})(?!\d))?"""
    private val RANGE = Regex("""(?<!\d|[/.]|\d:)$T\s*[~\-]\s*(?:익일\s*)?$T(?!\d|\.|/\d)""")
    private val DATE_LIKE = Regex("""\d{1,2}\s*/\s*\d{1,2}|\d\s*월|\d{2}\.\d{1,2}|\d{2}년""")
    private val SEASONAL = Regex("""하절기|동절기""")
    private val ALWAYS = Regex("""(?<![~\-\d])24\s*시|상시""")
    private val WEEKEND_KW = Regex("""(주말|휴일|공휴)(?:[\s.,및/]*공휴일?)?\s*[:：]?\s*$""")

    private val WEEKEND_CLOSED = Regex("""주말[^0-9]{0,12}?(미개방|휴무|휴관|불가|미운영|폐쇄|비개방|제외)""")
    private val SATSUN_CLOSED = Regex("""토\s*[,·/~]?\s*일[^0-9~]{0,8}?(미개방|휴무|휴일|휴관|불가|미운영|비개방|제외)""")
    private val SAT_CLOSED = Regex("""토요일[^0-9]{0,6}?(휴무|미개방|불가|휴관)""")
    private val SUN_CLOSED = Regex("""(?<![가-힣\d])일(?:요일)?\s*(?:[,및]\s*)?(?:공휴일\s*)?(미개방|휴무|휴일|휴관|이용\s*불가|사용\s*불가|불가|미운영)""")
    private val WEEKDAY_START = Regex("""^\s*\(?\s*(평일|월\s*[~\-]\s*금|주중)(?!\s*[,/]\s*주말)""")
    private val MENTIONS_WEEKEND = Regex("""주말|토|(?<!공)휴일|일요일""")
    private val DAY_CLOSED = Regex("""(?:매주\s*)?([월화수목금토일])요일\s*(?:및\s*공휴일\s*)?(휴무|휴관|미개방|이용\s*불가|사용\s*불가|정기\s*휴일|휴일)""")
    private val DAY_CLOSED_SHORT = Regex("""(?<![가-힣~\-])([월화수목금])\s*휴무""")
    private val DAY_CLOSED_REV = Regex("""휴무일\s*매주\s*([월화수목금토일])요일""")
    private val CLOSURE_BEFORE = Regex("""(불가\s*시간|제한\s*시간|이용\s*제한|통제)[^0-9]{0,6}$""")
    private val CLOSURE_AFTER = Regex("""^[\s반)]*(이용\s*불가|사용\s*불가|불가|제한|외\s*사용|외\s*이용)""")
    private val FEE_AFTER = Regex("""^[\s)(]*(무료|유료|\d+\s*%|감면)""")
    private val NOT_OPEN = Regex("""^(현재)?(미개방|비개방|개방불가|이용불가|공사중이용불가)$""")

    private val DAYS = mapOf(
        '월' to DayOfWeek.MONDAY, '화' to DayOfWeek.TUESDAY, '수' to DayOfWeek.WEDNESDAY, '목' to DayOfWeek.THURSDAY,
        '금' to DayOfWeek.FRIDAY, '토' to DayOfWeek.SATURDAY, '일' to DayOfWeek.SUNDAY,
    )

    private fun minutesOf(m: MatchResult, base: Int): Int? {
        val g = m.groupValues
        val h = g[base].toIntOrNull() ?: return null
        val mm = listOf(g[base + 1], g[base + 2], g[base + 3]).firstOrNull { it.isNotEmpty() }?.toIntOrNull() ?: 0
        if (h > 24 || mm > 59 || (h == 24 && mm > 0)) return null
        return h * 60 + mm
    }

    private fun ranges(text: String): List<Range> {
        val dated = DATE_LIKE.containsMatchIn(text)
        val out = ArrayList<Range>()
        for (m in RANGE.findAll(text)) {
            val s = minutesOf(m, 1) ?: continue
            var e = minutesOf(m, 5) ?: continue
            val before = text.substring(0, m.range.first)
            val after = text.substring(m.range.last + 1)
            var s2 = s
            if (before.trimEnd().endsWith("오후")) {
                if (s2 < 12 * 60) s2 += 12 * 60
                if (e < 12 * 60) e += 12 * 60
            }
            val kind = when {
                FEE_AFTER.containsMatchIn(after) -> Kind.FEE
                CLOSURE_AFTER.containsMatchIn(after) || CLOSURE_BEFORE.containsMatchIn(before.takeLast(14)) -> Kind.CLOSURE
                else -> Kind.OPEN
            }
            out += Range(s2, e, m.range.first, m.range.last + 1, kind)
        }
        // "07시~09시, 16시~18시 이용 불가"처럼 쉼표로 이어진 범위는 같은 성격으로 본다.
        for (i in out.indices.reversed()) {
            if (i + 1 < out.size && out[i + 1].kind == Kind.CLOSURE && out[i].kind == Kind.OPEN &&
                text.substring(out[i].endPos, out[i + 1].pos).matches(Regex("""[\s,및]*"""))
            ) out[i] = out[i].copy(kind = Kind.CLOSURE)
        }
        for (i in 1 until out.size) {
            if (out[i - 1].kind == Kind.CLOSURE && out[i].kind == Kind.OPEN &&
                text.substring(out[i - 1].endPos, out[i].pos).matches(Regex("""[\s,및]*"""))
            ) out[i] = out[i].copy(kind = Kind.CLOSURE)
        }
        // 날짜가 들어간 임시 휴무(예: 3/26 이용불가)는 매일 규칙이 아니다.
        return if (dated) out.filter { it.kind != Kind.CLOSURE } else out
    }

    private fun inRange(r: Range, t: Int): Boolean {
        if (r.start == r.end) return true
        if (r.start == 0 && r.end >= 1439) return true
        return if (r.start < r.end) t >= r.start && t < r.end else t >= r.start || t < r.end
    }

    private fun fromRange(r: Range, c: Clock): Hours {
        if (r.start == r.end || (r.start == 0 && r.end >= 1439)) return Hours.Always
        return if (inRange(r, c.minuteOfDay)) {
            Hours.Open(if (r.start < r.end) r.end else if (c.minuteOfDay >= r.start) null else r.end)
        } else {
            Hours.Closed(if (r.start > c.minuteOfDay) r.start else null, "운영시간 아님")
        }
    }

    private val ALL_DAYS_END = Regex("""(?:[~\-]\s*일(?:요일)?|매일|(?:주중|평일)\s*[/,·및]\s*주말)\s*$""")
    private val SAT_KW = Regex("""(주말|토요일|(?<![가-힣])토(?:\s*[,·/~]?\s*일(?:요일)?)?)(?:[\s.,및/]*공휴일?)?\s*$""")
    private val SUN_KW = Regex("""(주말|휴일|공휴일?|일요일|(?<![가-힣\d])일)(?:[\s.,및/]*공휴일?)?\s*$""")

    private fun beforeOf(text: String, r: Range) = text.substring(0, r.pos).trimEnd('(', ' ', '.', ',', ':', '：')

    /** 같은 날의 여러 구간(예: 05~12시, 17~21시) 중 지금 해당하는 것, 없으면 다음 여는 시각. */
    private fun pick(rs: List<Range>, c: Clock): Hours? {
        if (rs.isEmpty()) return null
        rs.firstOrNull { inRange(it, c.minuteOfDay) }?.let { return fromRange(it, c) }
        if (rs.any { it.start == it.end || (it.start == 0 && it.end >= 1439) }) return Hours.Always
        val next = rs.map { it.start }.filter { it > c.minuteOfDay }.minOrNull()
        return Hours.Closed(next, "운영시간 아님")
    }

    private fun isWeekendRange(text: String, r: Range): Boolean {
        val before = beforeOf(text, r)
        if (ALL_DAYS_END.containsMatchIn(before)) return false
        return SAT_KW.containsMatchIn(before) || SUN_KW.containsMatchIn(before)
    }

    private fun rangeFor(text: String, r: Range, day: DayOfWeek): Boolean {
        val before = beforeOf(text, r)
        if (ALL_DAYS_END.containsMatchIn(before)) return false
        return when (day) {
            DayOfWeek.SATURDAY -> SAT_KW.containsMatchIn(before)
            DayOfWeek.SUNDAY -> SUN_KW.containsMatchIn(before)
            else -> false
        }
    }

    /** 오늘 이 요일이 휴무로 적혀 있는지. "2,4째주 일요일" 같은 격주 휴무는 판단하지 않는다. */
    private fun dayClosed(text: String, c: Clock): Boolean {
        if (c.day == DayOfWeek.SATURDAY && (WEEKEND_CLOSED.containsMatchIn(text) || SATSUN_CLOSED.containsMatchIn(text) || SAT_CLOSED.containsMatchIn(text))) return true
        if (c.day == DayOfWeek.SUNDAY && (WEEKEND_CLOSED.containsMatchIn(text) || SATSUN_CLOSED.containsMatchIn(text))) return true
        if (c.day == DayOfWeek.SUNDAY) {
            for (m in SUN_CLOSED.findAll(text)) {
                val before = text.substring(0, m.range.first).takeLast(8)
                if (!before.contains("째") && !before.contains("[") && !before.contains("주차")) return true
            }
        }
        for (m in DAY_CLOSED.findAll(text) + DAY_CLOSED_SHORT.findAll(text) + DAY_CLOSED_REV.findAll(text)) {
            val before = text.substring(0, m.range.first).takeLast(8)
            if (before.contains("째") || before.contains("[") || before.contains("주차") || before.contains("2/4")) continue
            if (DAYS[m.groupValues[1].first()] == c.day) return true
        }
        return false
    }

    fun hours(useTime: String, c: Clock): Hours {
        val text = useTime.trim()
        if (text.isEmpty() || text == "null" || text == "~" || text == "-") return Hours.Unknown
        if (NOT_OPEN.matches(text.replace(" ", ""))) return Hours.Closed(null, "이용 불가로 등록됨")
        if (SEASONAL.containsMatchIn(text)) return Hours.Unknown
        if (dayClosed(text, c)) return Hours.Closed(null, "오늘 휴무로 적혀 있음")

        val rs = ranges(text)
        val t = c.minuteOfDay
        rs.filter { it.kind == Kind.CLOSURE }.firstOrNull { inRange(it, t) }?.let {
            return Hours.Closed(it.end, "이용 제한 시간")
        }
        val open = rs.filter { it.kind == Kind.OPEN }
        val always = ALWAYS.findAll(text).toList()
        fun weekendOnly(m: MatchResult): Boolean {
            val before = text.substring(0, m.range.first).trimEnd('(', ' ', ':', '：')
            return WEEKEND_KW.containsMatchIn(before) && !ALL_DAYS_END.containsMatchIn(before)
        }
        val weekendAlways = always.any { weekendOnly(it) }
        val generalAlways = always.any { !weekendOnly(it) }

        if (c.isWeekend) {
            if (weekendAlways) return Hours.Always
            pick(open.filter { rangeFor(text, it, c.day) }, c)?.let { return it }
            if (WEEKDAY_START.containsMatchIn(text)) return Hours.WeekdayOnly
            if (generalAlways) return Hours.Always
            return pick(open.filter { !isWeekendRange(text, it) }, c) ?: Hours.Unknown
        }
        if (generalAlways) return Hours.Always
        val weekday = open.filter { !isWeekendRange(text, it) }.ifEmpty { open }
        return pick(weekday, c) ?: Hours.Unknown
    }

    private val RESTRICT = listOf(
        Regex("""입주민|거주자\s*외""") to "입주민 위주",
        Regex("""투숙객\s*(외|전용)""") to "투숙객 전용",
        Regex("""내방객|방문객\s*전용|업무고객|민원인|방문\s*등록""") to "방문객 위주",
        Regex("""버스\s*전용|버스\s*충전|버스\s*회차|운수업|운수\s*종사자|상용차|물류\s*(전용|차량)|택시\s*차고지|렌터카\s*차고지|관용차""") to "업무용 차량 위주",
        Regex("""임직원|직원\s*전용|직원\s*외|직원\s*및|관계자\s*외|사업장\s*전용|회사\s*내""") to "직원·관계자 위주",
        Regex("""외부인|외부\s*차량|비공용|이용자\s*외|민간인|등록\s*차량|등록된\s*차량|정기\s*등록""") to "외부인 이용 제한",
    )
    private val OPEN_TO_ALL = Regex("""누구나|자유\s*출입|외부인\s*(이용|사용)\s*가능""")

    /** 이용 제한 문구. 없으면 null. 공동주택·사업장(H0)은 글이 없어도 제한 가능으로 본다. 완속 충전기에만 붙은 제한은 무시한다. */
    fun restriction(s: Station): String? {
        val text = listOf(s.useTime, s.note).filter { it != "null" }.joinToString(" ")
        if (OPEN_TO_ALL.containsMatchIn(text)) return null
        for ((re, label) in RESTRICT) {
            for (m in re.findAll(text)) {
                val before = text.substring(maxOf(0, m.range.first - 20), m.range.first)
                if (before.contains("완속")) continue
                return label
            }
        }
        if (s.kind == "H0") return "공동주택·사업장"
        return null
    }

    private fun hm(min: Int) = if (min >= 1440) "24:00" else "%02d:%02d".format(min / 60, min % 60)

    fun badges(s: Station, c: Clock): List<Badge> = buildList {
        when (val h = hours(s.useTime, c)) {
            is Hours.Closed -> add(Badge(
                if (h.opensMin != null) "지금 이용 불가 · ${hm(h.opensMin)}부터" else "지금 이용 불가 · ${h.reason}",
                BadgeTone.WARN,
            ))
            is Hours.Open -> if (h.untilMin != null && h.untilMin - c.minuteOfDay <= 60) {
                add(Badge("${hm(h.untilMin)} 운영 종료", BadgeTone.CAUTION))
            } else if (h.untilMin != null) {
                add(Badge("${hm(h.untilMin)}까지 운영", BadgeTone.INFO))
            }
            Hours.Always -> add(Badge("24시간", BadgeTone.GOOD))
            Hours.WeekdayOnly -> add(Badge("평일만 운영 표시 · 주말 확인", BadgeTone.CAUTION))
            Hours.Unknown -> {}
        }
        restriction(s)?.let { add(Badge((if (it == "공동주택·사업장") "이용 제한 가능 · " else "이용 제한 · ") + it, BadgeTone.WARN)) }
        when (s.parkingFree) {
            "N" -> add(Badge("주차 유료", BadgeTone.CAUTION))
            "Y" -> add(Badge("주차 무료", BadgeTone.GOOD))
        }
    }

    fun closedNow(s: Station, c: Clock): Boolean = hours(s.useTime, c) is Hours.Closed

    /** 누구나 지금 바로 쓸 수 있을 것 같은지 (대안 추천용). */
    fun usableNow(s: Station, c: Clock): Boolean = !closedNow(s, c) && restriction(s) == null
}

data class Alternative(val station: Station, val distanceM: Double, val free: Int)

/**
 * 꽉 찼을 때 대안: 그 충전소 '좌표' 기준으로 가까운, 지금 믿을 만한 빈자리가 있고
 * 운영 중이며 이용 제한이 없는 급속 충전소. 사용자 위치는 쓰지 않는다.
 */
fun alternatives(
    from: Station,
    stations: List<Station>,
    statusOf: (Station) -> Map<String, ChargerStatus>?,
    now: Int,
    clock: Clock,
    limit: Int = 3,
    radiusM: Double = 10_000.0,
): List<Alternative> =
    stations.asSequence()
        .filter { it.id != from.id }
        .map { it to distanceM(from.lat, from.lng, it.lat, it.lng) }
        .filter { it.second <= radiusM }
        .sortedBy { it.second }
        .mapNotNull { (s, d) ->
            val free = freeCount(s, statusOf(s), now)
            if (free > 0 && Rules.usableNow(s, clock)) Alternative(s, d, free) else null
        }
        .take(limit)
        .toList()

fun distanceText(m: Double): String = if (m < 1000) "${(m / 10).toInt() * 10}m" else "%.1fkm".format(m / 1000)
