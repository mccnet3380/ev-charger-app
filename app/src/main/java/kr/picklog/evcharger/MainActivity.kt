package kr.picklog.evcharger

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.kakao.vectormap.KakaoMap
import com.kakao.vectormap.KakaoMapReadyCallback
import com.kakao.vectormap.LatLng
import com.kakao.vectormap.MapLifeCycleCallback
import com.kakao.vectormap.MapView
import com.kakao.vectormap.camera.CameraUpdateFactory
import com.kakao.vectormap.label.LabelOptions
import com.kakao.vectormap.label.LabelStyle
import com.kakao.vectormap.label.LabelStyles
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var statusText: TextView
    private var map: KakaoMap? = null
    private var styleFree: LabelStyles? = null
    private var styleBusy: LabelStyles? = null
    private var styleOff: LabelStyles? = null
    private var styleUnsure: LabelStyles? = null

    /** 알림을 눌러 들어왔을 때 열어 줄 충전소. 목록과 지도가 준비되면 연다. */
    private var pendingOpenId: String? = null

    private val repo by lazy { (application as App).repo }
    private val shown = mutableMapOf<String, Station>()
    private var snapshots: Map<String, Snapshot> = emptyMap()
    private var refreshJob: Job? = null

    // 기본 위치: 서울시청 (위치 권한이 없을 때)
    private var centerLat = 37.5665
    private var centerLng = 126.9780
    private var zoom = 14

    // 마지막으로 핀을 그린 기준
    private var drawnLat = 0.0
    private var drawnLng = 0.0
    private var drawnZoom = -1
    private var drawnAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var lastSeenLat = 0.0
    private var lastSeenLng = 0.0
    private var lastSeenZoom = -1
    private var stillTicks = 0

    /** 1초마다 지도 위치를 보고, 움직임이 멈추면 그 자리 기준으로 핀을 다시 그린다. 2분마다 상태도 새로 받는다. */
    private val watcher = object : Runnable {
        override fun run() {
            val pos = map?.cameraPosition
            if (pos != null) {
                val lat = pos.position.latitude
                val lng = pos.position.longitude
                val z = pos.zoomLevel
                val moved = distanceM(lat, lng, lastSeenLat, lastSeenLng) > 20 || z != lastSeenZoom
                lastSeenLat = lat; lastSeenLng = lng; lastSeenZoom = z
                stillTicks = if (moved) 0 else stillTicks + 1
                val far = distanceM(lat, lng, drawnLat, drawnLng) > radiusFor(z) * 0.3 || z != drawnZoom
                val stale = System.currentTimeMillis() - drawnAt > 120_000L
                if (stillTicks >= 1 && (far || stale)) {
                    centerLat = lat; centerLng = lng; zoom = z
                    refresh()
                }
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) moveToMyLocation() else refresh()
    }

    private var pendingWatch: Station? = null
    private val notifyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val s = pendingWatch ?: return@registerForActivityResult
        pendingWatch = null
        if (ok) startWatch(s) else Toast.makeText(this, "알림을 허용해야 빈자리 알림을 받을 수 있어요", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        mapView = findViewById(R.id.map_view)
        statusText = findViewById(R.id.status_text)

        findViewById<MaterialButton>(R.id.favorites_button).setOnClickListener { showFavorites() }
        findViewById<FloatingActionButton>(R.id.my_location_button).setOnClickListener { moveToMyLocation() }
        findViewById<android.view.View>(R.id.status_card).setOnClickListener {
            if (repo.stations.isEmpty()) loadStations() else refresh()
        }
        pendingOpenId = intent?.getStringExtra(Watch.EXTRA_STATION)

        mapView.start(object : MapLifeCycleCallback() {
            override fun onMapDestroy() {}
            override fun onMapError(error: Exception) {
                statusText.text = "지도를 불러오지 못했어요: ${error.message}"
            }
        }, object : KakaoMapReadyCallback() {
            override fun onMapReady(kakaoMap: KakaoMap) {
                map = kakaoMap
                setupLabels(kakaoMap)
                if (pendingOpenId == null) askLocation() else openPending()
            }

            override fun getPosition(): LatLng = LatLng.from(centerLat, centerLng)
            override fun getZoomLevel(): Int = 14
        })

        loadStations()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(Watch.EXTRA_STATION)?.let {
            pendingOpenId = it
            openPending()
        }
    }

    private fun loadStations() {
        statusText.text = "불러오는 중…"
        lifecycleScope.launch {
            try {
                repo.loadStations()
                statusText.text = "급속 충전소 ${repo.stations.size}곳"
                if (!openPending()) refresh()
            } catch (e: Exception) {
                statusText.text = "인터넷 연결이 안 돼 충전소 목록을 받지 못했어요. 연결한 뒤 여기를 눌러 다시 시도해 주세요."
            }
        }
    }

    /** 알림에서 고른 충전소가 있으면 지도를 옮기고 연다. 열었으면 true. */
    private fun openPending(): Boolean {
        val id = pendingOpenId ?: return false
        if (map == null || repo.stations.isEmpty()) return false
        pendingOpenId = null
        val s = repo.byId(id) ?: return false
        focusAndOpen(s)
        return true
    }

    private fun focusAndOpen(s: Station) {
        map?.moveCamera(CameraUpdateFactory.newCenterPosition(LatLng.from(s.lat, s.lng), 15))
        centerLat = s.lat; centerLng = s.lng; zoom = 15
        refresh { openStation(s) }
    }

    private fun radiusFor(z: Int): Double = when {
        z >= 16 -> 2_000.0
        z == 15 -> 3_000.0
        z == 14 -> 5_000.0
        z == 13 -> 9_000.0
        z == 12 -> 15_000.0
        else -> 0.0
    }

    private fun setupLabels(kakaoMap: KakaoMap) {
        val lm = kakaoMap.labelManager ?: return
        styleFree = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_free).setAnchorPoint(0.5f, 1.0f)))
        styleBusy = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_busy).setAnchorPoint(0.5f, 1.0f)))
        styleOff = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_off).setAnchorPoint(0.5f, 1.0f)))
        styleUnsure = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_unsure).setAnchorPoint(0.5f, 1.0f)))
        kakaoMap.setOnLabelClickListener { _, _, label ->
            shown[label.tag as? String]?.let { openStation(it) }
            true
        }
    }

    /**
     * 충전소 상세. 꽉 찼을 때 보여 줄 대안은 '충전소 좌표' 기준 10km 안에서 폰이 계산한다
     * (사용자 위치는 쓰지 않고, 서버에 아무것도 보내지 않는다).
     */
    private fun openStation(station: Station) {
        lifecycleScope.launch {
            val around = repo.nearby(station.lat, station.lng, 10_000.0, 80)
            snapshots = snapshots + repo.loadStatus(around.map { it.zcode }.toSet() + station.zcode)
            val offline = repo.statusFailed
            val snap = snapshots[station.zcode]
            val alts = alternatives(
                station, around, { s -> snapshots[s.zcode]?.byStation?.get(s.id) }, nowMin(), Clock.now(),
            )
            StationSheet.show(
                this@MainActivity, station, snap?.byStation?.get(station.id), snap?.takenMin, offline, alts,
                onWatch = { askWatch(it) },
                onPick = { focusAndOpen(it) },
            )
        }
    }

    private fun askWatch(station: Station) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingWatch = station
            notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startWatch(station)
        }
    }

    private fun startWatch(station: Station) {
        Watch.start(this, station.id)
        Toast.makeText(
            this,
            "${station.name}에 빈자리가 생기면 알려 드릴게요 (최대 ${Watch.LIMIT_MIN}분). 끝까지 안 비면 근처 빈 곳을 같이 알려 드려요.",
            Toast.LENGTH_LONG,
        ).show()
    }

    /** 즐겨찾기 목록: 지금 상태를 같이 보여 주고, 누르면 지도에서 연다. */
    private fun showFavorites() {
        val ids = Favorites.all(this)
        val list = ids.mapNotNull { repo.byId(it) }
        if (list.isEmpty()) {
            Toast.makeText(this, "충전소를 눌러 ☆ 즐겨찾기를 추가해 보세요", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val snaps = repo.loadStatus(list.map { it.zcode }.toSet())
            snapshots = snapshots + snaps
            val now = nowMin()
            val labels = list.map { s ->
                val st = snaps[s.zcode]?.byStation?.get(s.id)
                val free = freeCount(s, st, now)
                val unsure = unsureCount(s, st, now)
                "${s.name}\n   급속 ${free}/${s.chargers.size}대 사용 가능" + if (unsure > 0) " · 확인 필요 ${unsure}대" else ""
            }.toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("즐겨찾기")
                .setItems(labels) { _, i ->
                    focusAndOpen(list[i])
                }
                .setNegativeButton("닫기", null)
                .show()
        }
    }

    private fun askLocation() {
        if (hasLocation()) {
            moveToMyLocation()
        } else {
            locationPermission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    private fun hasLocation() =
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    /** 현재 위치는 이 폰 안에서만 쓰고 서버로 보내지 않는다. */
    @SuppressLint("MissingPermission")
    private fun moveToMyLocation() {
        if (!hasLocation()) {
            askLocation()
            return
        }
        LocationServices.getFusedLocationProviderClient(this)
            .getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null) {
                    centerLat = loc.latitude
                    centerLng = loc.longitude
                    zoom = 14
                    map?.moveCamera(CameraUpdateFactory.newCenterPosition(LatLng.from(centerLat, centerLng), 14))
                } else {
                    Toast.makeText(this, "현재 위치를 찾지 못했어요", Toast.LENGTH_SHORT).show()
                }
                refresh()
            }
            .addOnFailureListener { refresh() }
    }

    /** 지도 중심 반경(확대 수준에 따라 2~15km) 안의 급속 충전소(최대 300곳)를 상태와 함께 다시 그린다. */
    private fun refresh(after: (() -> Unit)? = null) {
        val kakaoMap = map ?: return
        if (repo.stations.isEmpty()) return
        drawnLat = centerLat; drawnLng = centerLng; drawnZoom = zoom; drawnAt = System.currentTimeMillis()
        val radius = radiusFor(zoom)
        if (radius == 0.0) {
            kakaoMap.labelManager?.layer?.removeAll()
            shown.clear()
            statusText.text = "지도를 조금 더 확대하면 충전소가 보여요"
            return
        }
        val near = repo.nearby(centerLat, centerLng, radius, 300)
        val km = (radius / 1000).toInt()
        if (near.isEmpty()) {
            kakaoMap.labelManager?.layer?.removeAll()
            shown.clear()
            statusText.text = "이 근처 ${km}km 안에 급속 충전소가 없어요"
            return
        }
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            snapshots = snapshots + repo.loadStatus(near.map { it.zcode }.toSet())
            val layer = kakaoMap.labelManager?.layer ?: return@launch
            layer.removeAll()
            shown.clear()
            var free = 0
            var unsure = 0
            var closed = 0
            val now = nowMin()
            val clock = Clock.now()
            for (s in near) {
                val avail = availability(s, snapshots[s.zcode]?.byStation?.get(s.id), now, Rules.closedNow(s, clock))
                when (avail) {
                    Availability.FREE -> free++
                    Availability.UNSURE -> unsure++
                    Availability.CLOSED -> closed++
                    else -> {}
                }
                val style = when (avail) {
                    Availability.FREE -> styleFree
                    Availability.BUSY -> styleBusy
                    Availability.UNSURE -> styleUnsure
                    Availability.CLOSED, Availability.OFF -> styleOff
                } ?: continue
                layer.addLabel(
                    LabelOptions.from(s.id, LatLng.from(s.lat, s.lng))
                        .setStyles(style)
                        .setClickable(true)
                        .setTag(s.id)
                )
                shown[s.id] = s
            }
            val taken = near.mapNotNull { snapshots[it.zcode]?.takenMin }.minOrNull()
            val counts = buildString {
                append("주변 ${km}km 급속 ${near.size}곳 · 빈자리 ${free}곳")
                if (unsure > 0) append(" · 확인 필요 ${unsure}곳")
                if (closed > 0) append(" · 지금 이용 불가 ${closed}곳")
            }
            statusText.text = when {
                repo.statusFailed && taken == null ->
                    "인터넷 연결이 안 돼 충전 상태를 받지 못했어요. 연결한 뒤 여기를 눌러 다시 시도해 주세요."
                repo.statusFailed ->
                    "$counts\n인터넷 연결이 안 돼 ${ago(now - taken!!)} 정보를 보여 드려요 · 눌러서 다시 시도"
                else -> "$counts\n${snapshotNote(taken, now)}"
            }
            after?.invoke()
        }
    }

    override fun onResume() {
        super.onResume()
        mapView.resume()
        handler.postDelayed(watcher, 1000L)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(watcher)
        mapView.pause()
    }
}
