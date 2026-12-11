package kr.picklog.evcharger

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var statusText: TextView
    private var map: KakaoMap? = null
    private var styleFree: LabelStyles? = null
    private var styleBusy: LabelStyles? = null
    private var styleOff: LabelStyles? = null

    private val repo by lazy { (application as App).repo }
    private val shown = mutableMapOf<String, Station>()
    private var snapshots: Map<String, Snapshot> = emptyMap()

    // 기본 위치: 서울시청 (위치 권한이 없을 때)
    private var centerLat = 37.5665
    private var centerLng = 126.9780

    private val permission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) moveToMyLocation() else refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        mapView = findViewById(R.id.map_view)
        statusText = findViewById(R.id.status_text)

        findViewById<MaterialButton>(R.id.refresh_button).setOnClickListener {
            map?.cameraPosition?.position?.let {
                centerLat = it.latitude
                centerLng = it.longitude
            }
            refresh()
        }
        findViewById<FloatingActionButton>(R.id.my_location_button).setOnClickListener { moveToMyLocation() }

        mapView.start(object : MapLifeCycleCallback() {
            override fun onMapDestroy() {}
            override fun onMapError(error: Exception) {
                statusText.text = "지도를 불러오지 못했어요: ${error.message}"
            }
        }, object : KakaoMapReadyCallback() {
            override fun onMapReady(kakaoMap: KakaoMap) {
                map = kakaoMap
                setupLabels(kakaoMap)
                askLocation()
            }

            override fun getPosition(): LatLng = LatLng.from(centerLat, centerLng)
            override fun getZoomLevel(): Int = 14
        })

        lifecycleScope.launch {
            try {
                repo.loadStations()
                statusText.text = "급속 충전소 ${repo.stations.size}곳"
                refresh()
            } catch (e: Exception) {
                statusText.text = "충전소 목록을 받지 못했어요. 인터넷 연결을 확인해 주세요."
            }
        }
    }

    private fun setupLabels(kakaoMap: KakaoMap) {
        val lm = kakaoMap.labelManager ?: return
        styleFree = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_free).setAnchorPoint(0.5f, 1.0f)))
        styleBusy = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_busy).setAnchorPoint(0.5f, 1.0f)))
        styleOff = lm.addLabelStyles(LabelStyles.from(LabelStyle.from(R.drawable.pin_off).setAnchorPoint(0.5f, 1.0f)))
        kakaoMap.setOnLabelClickListener { _, _, label ->
            val station = shown[label.tag as? String]
            if (station != null) {
                val snap = snapshots[station.zcode]
                StationSheet.show(this, station, snap?.byStation?.get(station.id), snap?.takenMin)
            }
            true
        }
    }

    private fun askLocation() {
        val granted = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            moveToMyLocation()
        } else {
            permission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    /** 현재 위치는 이 폰 안에서만 쓰고 서버로 보내지 않는다. */
    @SuppressLint("MissingPermission")
    private fun moveToMyLocation() {
        val granted = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (!granted) {
            askLocation()
            return
        }
        LocationServices.getFusedLocationProviderClient(this)
            .getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null) {
                    centerLat = loc.latitude
                    centerLng = loc.longitude
                    map?.moveCamera(CameraUpdateFactory.newCenterPosition(LatLng.from(centerLat, centerLng), 14))
                } else {
                    Toast.makeText(this, "현재 위치를 찾지 못했어요", Toast.LENGTH_SHORT).show()
                }
                refresh()
            }
            .addOnFailureListener { refresh() }
    }

    /** 지도 중심 반경 5km 안의 급속 충전소(최대 200곳)를 상태와 함께 다시 그린다. */
    private fun refresh() {
        val kakaoMap = map ?: return
        if (repo.stations.isEmpty()) return
        val near = repo.nearby(centerLat, centerLng, 5_000.0, 200)
        if (near.isEmpty()) {
            statusText.text = "주변 5km 안에 급속 충전소가 없어요"
            return
        }
        statusText.text = "상태 확인 중…"
        lifecycleScope.launch {
            snapshots = repo.loadStatus(near.map { it.zcode }.toSet())
            val layer = kakaoMap.labelManager?.layer ?: return@launch
            layer.removeAll()
            shown.clear()
            var free = 0
            for (s in near) {
                val avail = availability(s, snapshots[s.zcode]?.byStation?.get(s.id))
                if (avail == Availability.FREE) free++
                val style = when (avail) {
                    Availability.FREE -> styleFree
                    Availability.BUSY -> styleBusy
                    Availability.OFF -> styleOff
                } ?: continue
                layer.addLabel(
                    LabelOptions.from(s.id, LatLng.from(s.lat, s.lng))
                        .setStyles(style)
                        .setClickable(true)
                        .setTag(s.id)
                )
                shown[s.id] = s
            }
            val taken = snapshots.values.maxOfOrNull { it.takenMin }
            val when_ = if (taken != null) " · ${ago(nowMin() - taken)} 기준" else ""
            statusText.text = "주변 5km 급속 충전소 ${near.size}곳 중 ${free}곳 빈자리 있음$when_"
        }
    }

    override fun onResume() {
        super.onResume()
        mapView.resume()
    }

    override fun onPause() {
        super.onPause()
        mapView.pause()
    }
}
