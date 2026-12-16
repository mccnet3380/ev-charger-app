package kr.picklog.evcharger

/**
 * 정보 신뢰도: 공공데이터 상태가 오래 안 바뀌면 그대로 믿지 않는다.
 *  - '충전 가능'이 3일 넘게 그대로면: 통신이 끊겼을 수 있어 '확인 필요'
 *  - '충전 중'이 3시간 넘게 그대로면: 급속 충전은 보통 1시간 안팎이라 실제로는 비었을 수 있어 '확인 필요'
 * 이 판단은 폰 안에서만 한다(서버 변경 없음).
 */
object Trust {
    const val STALE_FREE_MIN = 3 * 24 * 60
    const val STALE_CHARGING_MIN = 3 * 60
    /** 상태 파일이 이보다 오래되면 서버 갱신이 늦어진 것으로 본다. 정상은 5분 주기. */
    const val LATE_SNAPSHOT_MIN = 15
}

enum class Availability { FREE, BUSY, UNSURE, OFF, CLOSED }

/** 화면 색 구분용. */
enum class Tone { FREE, BUSY, UNSURE, OFF }

fun isStale(st: ChargerStatus, now: Int): Boolean = when (st.stat) {
    2 -> {
        val last = listOfNotNull(st.updMin, st.lastEndMin).maxOrNull()
        last == null || now - last > Trust.STALE_FREE_MIN
    }
    3 -> {
        val since = st.chargingSinceMin ?: st.updMin
        since != null && now - since > Trust.STALE_CHARGING_MIN
    }
    else -> false
}

/** 믿을 만한 '충전 가능' 충전기 수. */
fun freeCount(station: Station, status: Map<String, ChargerStatus>?, now: Int): Int =
    station.chargers.count { c -> status?.get(c.id)?.let { it.stat == 2 && !isStale(it, now) } == true }

/** '확인 필요' 충전기 수 (오래 멈춘 '충전 가능' 또는 '충전 중'). */
fun unsureCount(station: Station, status: Map<String, ChargerStatus>?, now: Int): Int =
    station.chargers.count { c -> status?.get(c.id)?.let { (it.stat == 2 || it.stat == 3) && isStale(it, now) } == true }

/**
 * 충전소 전체 상태.
 *  운영시간 밖/이용 불가 → CLOSED, 믿을 만한 빈 충전기 → FREE, 최근 사용 중 → BUSY,
 *  오래 멈춘 상태뿐 → UNSURE, 그 외 → OFF.
 */
fun availability(station: Station, status: Map<String, ChargerStatus>?, now: Int, closedNow: Boolean = false): Availability {
    if (closedNow) return Availability.CLOSED
    if (status == null) return Availability.OFF
    val list = station.chargers.mapNotNull { status[it.id] }
    return when {
        list.any { it.stat == 2 && !isStale(it, now) } -> Availability.FREE
        list.any { (it.stat == 3 || it.stat == 6) && !isStale(it, now) } -> Availability.BUSY
        list.any { (it.stat == 2 || it.stat == 3) && isStale(it, now) } -> Availability.UNSURE
        else -> Availability.OFF
    }
}

/** 충전기 한 줄 설명: 상태 이름과, 그 상태가 얼마나 믿을 만한지. */
fun chargerLine(st: ChargerStatus?, now: Int): Pair<String, Tone> {
    if (st == null) return "상태 미확인" to Tone.OFF
    val stale = isStale(st, now)
    return when (st.stat) {
        2 -> if (stale) {
            val last = listOfNotNull(st.updMin, st.lastEndMin).maxOrNull()
            val how = last?.let { "${duration(now - it)}째 그대로" } ?: "바뀐 기록 없음"
            "충전 가능으로 표시 · $how · 확인 필요" to Tone.UNSURE
        } else {
            val tail = st.updMin?.let { " · ${ago(now - it)}부터 비어 있음" }
                ?: st.lastEndMin?.let { " · ${ago(now - it)} 마지막 사용" } ?: ""
            "충전 가능$tail" to Tone.FREE
        }
        3 -> {
            val since = st.chargingSinceMin ?: st.updMin
            if (stale && since != null) {
                "충전 중으로 표시 · ${duration(now - since)}째 그대로 · 비었을 수 있음" to Tone.UNSURE
            } else {
                "사용 중" + (since?.let { " · ${duration(now - it)}째 충전 중" } ?: "") to Tone.BUSY
            }
        }
        6 -> "예약 중" + (st.updMin?.let { " · ${ago(now - it)} 바뀜" } ?: "") to Tone.BUSY
        else -> Codes.statName(st.stat) + (st.updMin?.let { " · ${ago(now - it)} 바뀜" } ?: "") to Tone.OFF
    }
}

/** 상태 파일 시각에 대한 안내. 서버가 늦으면 그렇다고 말한다. */
fun snapshotNote(takenMin: Int?, now: Int): String = when {
    takenMin == null -> "상태 정보를 불러오지 못했어요"
    now - takenMin > Trust.LATE_SNAPSHOT_MIN -> "${ago(now - takenMin)} 정보예요 · 갱신이 늦어지고 있어요"
    else -> "${ago(now - takenMin)} 확인 · 5분마다 갱신"
}
