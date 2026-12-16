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

    /** 마지막 상태 받기에서 인터넷 문제 등으로 하나라도 못 받았으면 true. 화면에서 오프라인 안내에 쓴다. */
    @Volatile
    var statusFailed = false
        private set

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
                kind = a.optString(11), floorType = a.optString(12), floorNum = a.optString(13), note = a.optString(14),
                chargers = chargers,
            )
        }
        return out
    }

    /** 시도별 상태 파일: 1분 안에 받은 것은 다시 받지 않는다. */
    suspend fun loadStatus(zones: Set<String>, maxAgeMs: Long = 60_000L): Map<String, Snapshot> = withContext(Dispatchers.IO) {
        val result = mutableMapOf<String, Snapshot>()
        var failed = false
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
                failed = true
                cached?.let { result[z] = it.second }
            }
        }
        statusFailed = failed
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
