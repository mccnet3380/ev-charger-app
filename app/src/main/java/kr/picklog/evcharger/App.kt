package kr.picklog.evcharger

import android.app.Application
import com.kakao.vectormap.KakaoMapSdk

class App : Application() {
    lateinit var repo: Repository
        private set

    override fun onCreate() {
        super.onCreate()
        KakaoMapSdk.init(this, BuildConfig.KAKAO_NATIVE_KEY)
        repo = Repository(this)
        Watch.createChannel(this)
    }
}
