package kr.picklog.evcharger

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

object StationSheet {
    fun show(
        context: Context,
        station: Station,
        status: Map<String, ChargerStatus>?,
        takenMin: Int?,
        offline: Boolean,
        alternatives: List<Alternative>,
        onWatch: (Station) -> Unit,
        onPick: (Station) -> Unit,
    ) {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_station, null)
        val now = nowMin()
        val clock = Clock.now()
        fun color(id: Int) = ContextCompat.getColor(context, id)

        view.findViewById<TextView>(R.id.name).text = station.name

        // 헛걸음 방지 배지: 운영시간, 이용 제한, 주차 요금
        val chips = view.findViewById<ChipGroup>(R.id.badges)
        for (b in Rules.badges(station, clock)) {
            val (bg, fg) = when (b.tone) {
                BadgeTone.GOOD -> R.color.badge_good_bg to R.color.badge_good_fg
                BadgeTone.INFO -> R.color.badge_info_bg to R.color.badge_info_fg
                BadgeTone.CAUTION -> R.color.badge_caution_bg to R.color.badge_caution_fg
                BadgeTone.WARN -> R.color.badge_warn_bg to R.color.badge_warn_fg
            }
            chips.addView(Chip(context).apply {
                text = b.text
                isClickable = false
                isCheckable = false
                textSize = 12f
                chipMinHeight = 28f * resources.displayMetrics.density
                chipBackgroundColor = ColorStateList.valueOf(color(bg))
                setTextColor(color(fg))
                chipStrokeWidth = 0f
            })
        }
        chips.visibility = if (chips.childCount == 0) View.GONE else View.VISIBLE

        val closed = Rules.closedNow(station, clock)
        val avail = availability(station, status, now, closed)
        val free = freeCount(station, status, now)
        val unsure = unsureCount(station, status, now)
        val summary = view.findViewById<TextView>(R.id.summary)
        summary.text = buildString {
            if (closed) append("지금 이용 불가로 보여요 · ")
            append("급속 ${free}/${station.chargers.size}대 사용 가능")
            if (unsure > 0) append(" · 확인 필요 ${unsure}대")
        }
        summary.setTextColor(
            color(
                when (avail) {
                    Availability.FREE -> R.color.free
                    Availability.BUSY -> R.color.busy
                    Availability.UNSURE -> R.color.unsure
                    Availability.CLOSED -> R.color.warn
                    Availability.OFF -> R.color.off
                }
            )
        )
        view.findViewById<TextView>(R.id.updated).text =
            if (offline) "인터넷 연결이 안 돼 최신 상태를 못 받았어요 · " + snapshotNote(takenMin, now)
            else snapshotNote(takenMin, now)

        val list = view.findViewById<LinearLayout>(R.id.chargers)
        for (c in station.chargers) {
            val (line, tone) = chargerLine(status?.get(c.id), now)
            list.addView(TextView(context).apply {
                textSize = 15f
                setPadding(0, 10, 0, 10)
                text = "${c.output}kW ${Codes.typeName(c.type)}\n$line"
                setTextColor(
                    color(
                        when (tone) {
                            Tone.FREE -> R.color.free
                            Tone.BUSY -> R.color.busy
                            Tone.UNSURE -> R.color.unsure
                            Tone.OFF -> R.color.off
                        }
                    )
                )
            })
        }

        // 꽉 찼거나 확실하지 않을 때: 이 충전소 좌표 기준 근처의 지금 빈 급속 충전소
        if (avail != Availability.FREE) {
            val title = view.findViewById<TextView>(R.id.alt_title)
            val box = view.findViewById<LinearLayout>(R.id.alt_list)
            title.visibility = View.VISIBLE
            box.visibility = View.VISIBLE
            if (alternatives.isEmpty()) {
                box.addView(TextView(context).apply {
                    textSize = 14f
                    setPadding(0, 6, 0, 6)
                    setTextColor(color(R.color.text_sub))
                    text = "10km 안에 지금 확실히 비어 있는 급속 충전소를 찾지 못했어요"
                })
            }
            for (a in alternatives) {
                box.addView(TextView(context).apply {
                    textSize = 15f
                    setPadding(0, 12, 0, 12)
                    text = "${a.station.name}\n여기서 ${distanceText(a.distanceM)} · 빈 급속 ${a.free}대  ›"
                    setTextColor(color(R.color.free))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        onPick(a.station)
                    }
                })
            }
        }

        val info = buildList {
            add(station.addr + if (station.location.isNotBlank() && station.location != "null") " (${station.location})" else "")
            if (station.floorNum.isNotBlank() && station.floorNum != "null") {
                add((if (station.floorType == "B") "지하 " else "지상 ") + station.floorNum + "층")
            }
            if (station.useTime.isNotBlank() && station.useTime != "null") add("운영시간: ${station.useTime}")
            add(
                "주차요금: " + when (station.parkingFree) {
                    "Y" -> "무료"
                    "N" -> "유료"
                    else -> "확인 필요"
                }
            )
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
