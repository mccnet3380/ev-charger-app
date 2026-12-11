package kr.picklog.evcharger

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton

enum class Availability { FREE, BUSY, OFF }

/** 충전소 전체 상태: 하나라도 비어 있으면 FREE, 전부 사용 중이면 BUSY, 그 외 OFF. */
fun availability(station: Station, status: Map<String, ChargerStatus>?): Availability {
    if (status == null) return Availability.OFF
    val stats = station.chargers.mapNotNull { status[it.id]?.stat }
    return when {
        stats.any { it == 2 } -> Availability.FREE
        stats.isNotEmpty() && stats.all { it == 3 || it == 6 } -> Availability.BUSY
        stats.any { it == 3 || it == 6 } -> Availability.BUSY
        else -> Availability.OFF
    }
}

object StationSheet {
    fun show(
        context: Context,
        station: Station,
        status: Map<String, ChargerStatus>?,
        takenMin: Int?,
        onWatch: (Station) -> Unit,
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_station, null)
        val now = nowMin()

        view.findViewById<TextView>(R.id.name).text = station.name

        val free = station.chargers.count { status?.get(it.id)?.stat == 2 }
        val summary = view.findViewById<TextView>(R.id.summary)
        summary.text = "급속 ${free}/${station.chargers.size}대 사용 가능"
        summary.setTextColor(
            ContextCompat.getColor(
                context,
                when (availability(station, status)) {
                    Availability.FREE -> R.color.free
                    Availability.BUSY -> R.color.busy
                    Availability.OFF -> R.color.off
                }
            )
        )
        view.findViewById<TextView>(R.id.updated).text =
            if (takenMin != null) "${ago(now - takenMin)} 기준 상태 · 5분마다 갱신" else "상태 정보를 불러오지 못했어요"

        val list = view.findViewById<LinearLayout>(R.id.chargers)
        for (c in station.chargers) {
            val st = status?.get(c.id)
            val row = TextView(context).apply {
                textSize = 15f
                setPadding(0, 10, 0, 10)
            }
            val detail = when (st?.stat) {
                2 -> st.lastEndMin?.let { " · ${ago(now - it)} 마지막 사용" } ?: ""
                3 -> st.chargingSinceMin?.let { " · ${duration(now - it)}째 충전 중" } ?: ""
                else -> ""
            }
            val label = if (st?.stat == 3) "사용 중" else Codes.statName(st?.stat ?: 9)
            row.text = "${c.output}kW ${Codes.typeName(c.type)}\n$label$detail"
            row.setTextColor(
                ContextCompat.getColor(
                    context,
                    when (st?.stat) {
                        2 -> R.color.free
                        3, 6 -> R.color.busy
                        else -> R.color.off
                    }
                )
            )
            list.addView(row)
        }

        val info = buildList {
            add(station.addr + if (station.location.isNotBlank() && station.location != "null") " (${station.location})" else "")
            if (station.floorNum.isNotBlank() && station.floorNum != "null") {
                add((if (station.floorType == "B") "지하 " else "지상 ") + station.floorNum + "층")
            }
            if (station.useTime.isNotBlank()) add("운영시간: ${station.useTime}")
            add("주차요금: " + if (station.parkingFree == "Y") "무료" else "유료 또는 확인 필요")
            if (station.busiNm.isNotBlank()) add("운영사: ${station.busiNm}" + if (station.busiCall.isNotBlank()) " ${station.busiCall}" else "")
            if (station.note.isNotBlank() && station.note != "null") add("안내: ${station.note}")
        }
        view.findViewById<TextView>(R.id.info).text = info.joinToString("\n")

        val favBtn = view.findViewById<MaterialButton>(R.id.favorite)
        fun paintFav() {
            favBtn.text = if (Favorites.has(context, station.id)) "★ 즐겨찾기됨" else "☆ 즐겨찾기"
        }
        paintFav()
        favBtn.setOnClickListener {
            Favorites.toggle(context, station.id)
            paintFav()
        }

        val watchBtn = view.findViewById<MaterialButton>(R.id.watch)
        fun paintWatch() {
            watchBtn.text = when {
                Watch.current(context) == station.id -> "🔕 알림 취소"
                free > 0 -> "지금 빈자리 있음"
                else -> "🔔 비면 알려줘"
            }
            watchBtn.isEnabled = free == 0 || Watch.current(context) == station.id
        }
        paintWatch()
        watchBtn.setOnClickListener {
            if (Watch.current(context) == station.id) {
                Watch.stop(context)
            } else {
                onWatch(station)
            }
            paintWatch()
        }

        view.findViewById<MaterialButton>(R.id.nav_kakao).setOnClickListener {
            open(
                context,
                "kakaomap://route?ep=${station.lat},${station.lng}&by=CAR",
                "https://map.kakao.com/link/to/${Uri.encode(station.name)},${station.lat},${station.lng}",
            )
        }
        view.findViewById<MaterialButton>(R.id.nav_tmap).setOnClickListener {
            open(
                context,
                "tmap://route?goalname=${Uri.encode(station.name)}&goalx=${station.lng}&goaly=${station.lat}",
                "https://play.google.com/store/apps/details?id=com.skt.tmap.ku",
            )
        }

        dialog.setContentView(view)
        dialog.show()
    }

    private fun open(context: Context, appUri: String, fallback: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(appUri)))
        } catch (e: ActivityNotFoundException) {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)))
        }
    }
}
