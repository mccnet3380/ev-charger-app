# 충전소 빈자리 (EV charger app)

급속 충전소 빈자리 지도 앱. 서버(ev-charger-collector)가 5분마다 올리는 공개 파일을 받아, 현재 위치는 폰 안에서만 써서 가까운 충전소를 보여 준다.

- 최신 테스트 APK: https://github.com/mccnet3380/ev-charger-app/releases/latest/download/ev-charger.apk
- 빌드: main에 push하면 GitHub Actions가 APK를 만든다. 카카오 네이티브 앱 키는 저장소 Secret `KAKAO_NATIVE_KEY`.
- 패키지명: `kr.picklog.evcharger`
- 디버그 서명 키 해시(카카오 등록용): `Aq2LREaLFtK5yv1BD/jf1Mrk9cE=`
- 데이터 출처: 한국환경공단 전기자동차 충전소 정보 (공공누리 제1유형)
