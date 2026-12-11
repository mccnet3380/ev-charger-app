package kr.picklog.evcharger

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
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
    else -> "${minutes / 60}시간 ${minutes % 60}분".replace(" 0분", "")
}

/** 두 좌표 사이 거리(m). 가까운 거리용 근사식. */
fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val dy = (lat2 - lat1) * 111_320.0
    val dx = (lng2 - lng1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
    return sqrt(dx * dx + dy * dy)
}

/**
 * 서버는 모두에게 같은 파일만 준다. 위치는 폰 안에서만 쓰고 서버로 보내지 않는다.
 *  - stations.json.gz : 급속 충전소 목록 (하루 1회 갱신)
 *  - status/{시도코드}.json.gz : 충전기 상태 (5분마다 갱신)
 */
class Repository(private val context: Context) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    var stations: List<Station> = emptyList()
        private set

    private val statusCache = mutableMapOf<String, Pair<Long, Snapshot>>()

    private fun download(path: String): ByteArray {
        val req = Request.Builder().url("${BuildConfig.DATA_BASE}/$path?t=${System.currentTimeMillis() / 60000}").build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("서버 응답 ${res.code}")
            return res.body!!.bytes()
        }
    }

    private fun gunzip(bytes: ByteArray): String =
        GZIPInputStream(bytes.inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /** 충전소 목록: 6시간 안에 받은 파일이 있으면 그것을 쓴다. */
    suspend fun loadStations(force: Boolean = false) = withContext(Dispatchers.IO) {
        val file = File(context.filesDir, "stations.json.gz")
        val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < 6 * 3600_000L
        val bytes = if (!force && fresh) {
            file.readBytes()
        } else {
            try {
                download("stations.json.gz").also { file.writeBytes(it) }
            } catch (e: Exception) {
                if (file.exists()) file.readBytes() else throw e
            }
        }
        stations = parseStations(gunzip(bytes))
    }

    private fun parseStations(json: String): List<Station> {
        val arr = JSONObject(json).getJSONArray("s")
        val out = ArrayList<Station>(arr.length())
        for (i in 0 until arr.length()) {
            val a = arr.getJSONArray(i)
            val cs = a.optJSONArray(15) ?: JSONArray()
            val chargers = (0 until cs.length()).map {
                val c = cs.getJSONArray(it)
                Charger(c.optString(0), c.optString(1), c.optInt(2, 0))
            }
            out += Station(
                id = a.optString(0), name = a.optString(1), addr = a.optString(2), location = a.optString(3),
                lat = a.optDouble(4), lng = a.optDouble(5), useTime = a.optString(6), busiNm = a.optString(7),
                busiCall = a.optString(8), parkingFree = a.optString(9), zcode = a.optString(10),
                floorType = a.optString(12), floorNum = a.optString(13), note = a.optString(14),
                chargers = chargers,
            )
        }
        return out
    }

    /** 시도별 상태 파일: 1분 안에 받은 것은 다시 받지 않는다. */
    suspend fun loadStatus(zones: Set<String>, maxAgeMs: Long = 60_000L): Map<String, Snapshot> = withContext(Dispatchers.IO) {
        val result = mutableMapOf<String, Snapshot>()
        for (z in zones) {
            val cached = statusCache[z]
            if (cached != null && System.currentTimeMillis() - cached.first < maxAgeMs) {
                result[z] = cached.second
                continue
            }
            try {
                val snap = parseStatus(gunzip(download("status/$z.json.gz")))
                statusCache[z] = System.currentTimeMillis() to snap
                result[z] = snap
            } catch (e: Exception) {
                cached?.let { result[z] = it.second }
            }
        }
        result
    }

    private fun parseStatus(json: String): Snapshot {
        val root = JSONObject(json)
        val s = root.getJSONObject("s")
        val map = HashMap<String, Map<String, ChargerStatus>>(s.length())
        val keys = s.keys()
        while (keys.hasNext()) {
            val statId = keys.next()
            val arr = s.getJSONArray(statId)
            val inner = HashMap<String, ChargerStatus>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.getJSONArray(i)
                inner[c.optString(0)] = ChargerStatus(
                    stat = c.optInt(1, 9),
                    updMin = if (c.isNull(2)) null else c.optInt(2),
                    chargingSinceMin = if (c.isNull(3)) null else c.optInt(3),
                    lastEndMin = if (c.isNull(4)) null else c.optInt(4),
                )
            }
            map[statId] = inner
        }
        return Snapshot(root.optInt("t"), map)
    }

    fun byId(id: String): Station? = stations.firstOrNull { it.id == id }

    fun nearby(lat: Double, lng: Double, radiusM: Double, limit: Int): List<Station> =
        stations.asSequence()
            .map { it to distanceM(lat, lng, it.lat, it.lng) }
            .filter { it.second <= radiusM }
            .sortedBy { it.second }
            .take(limit)
            .map { it.first }
            .toList()
}
