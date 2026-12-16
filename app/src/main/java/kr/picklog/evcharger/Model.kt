package kr.picklog.evcharger

import kotlin.math.cos
import kotlin.math.sqrt

data class Charger(val id: String, val type: String, val output: Int)

data class Station(
    val id: String,
    val name: String,
    val addr: String,
    val location: String,
    val lat: Double,
    val lng: Double,
    val useTime: String,
    val busiNm: String,
    val busiCall: String,
    val parkingFree: String,
    val zcode: String,
    val kind: String,
    val floorType: String,
    val floorNum: String,
    val note: String,
    val chargers: List<Charger>,
)

/** 충전기 상태. 시각은 모두 UTC 기준 epoch 분(min). */
data class ChargerStatus(val stat: Int, val updMin: Int?, val chargingSinceMin: Int?, val lastEndMin: Int?)

class Snapshot(val takenMin: Int, val byStation: Map<String, Map<String, ChargerStatus>>)

object Codes {
    fun typeName(code: String): String = when (code) {
        "01" -> "DC차데모"
        "02" -> "AC완속"
        "03" -> "DC차데모+AC3상"
        "04" -> "DC콤보"
        "05" -> "DC차데모+DC콤보"
        "06" -> "DC차데모+AC3상+DC콤보"
        "07" -> "AC3상"
        "08" -> "DC콤보(완속)"
        "09" -> "NACS"
        "10" -> "DC콤보+NACS"
        "11" -> "DC콤보2(버스전용)"
        else -> "기타"
    }

    fun statName(stat: Int): String = when (stat) {
        2 -> "충전 가능"
        3 -> "충전 중"
        6 -> "예약 중"
        1 -> "통신 이상"
        4 -> "운영 중지"
        5 -> "점검 중"
        else -> "상태 미확인"
    }
}

fun nowMin(): Int = (System.currentTimeMillis() / 60000L).toInt()

fun ago(minutes: Int): String = when {
    minutes < 1 -> "방금"
    minutes < 60 -> "${minutes}분 전"
    minutes < 60 * 24 -> "${minutes / 60}시간 ${minutes % 60}분 전".replace(" 0분", "")
    else -> "${minutes / (60 * 24)}일 전"
}

fun duration(minutes: Int): String = when {
    minutes < 60 -> "${minutes}분"
    minutes < 60 * 24 -> "${minutes / 60}시간 ${minutes % 60}분".replace(" 0분", "")
    else -> "${minutes / (60 * 24)}일"
}

/** 두 좌표 사이 거리(m). 가까운 거리용 근사식. */
fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val dy = (lat2 - lat1) * 111_320.0
    val dx = (lng2 - lng1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
    return sqrt(dx * dx + dy * dy)
}

