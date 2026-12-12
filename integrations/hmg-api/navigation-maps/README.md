# 길안내 상태 지점에 필요한 공개 맵 발췌본

`core/hookpoints/gpm.json`에는 Android Auto 길안내 상태의 클래스와 메서드 선언 두 개가 있습니다. `maps/base/gpm.json`에는 이 두 지점의 공통 매핑이 있습니다. 두 `car.json`에는 차량 이름·지역·펌웨어, GPM 앱의 패키지와 파일 지문, 이 지점들에 적용되는 차량별 항목을 담았습니다. 원본 JSON의 경로와 필드 이름을 유지해 공식 저장소와 동일한 조회 명령을 쓸 수 있습니다. [조회 예제](../HOOK_MAP_KO.md)

이 네 파일은 Open-HMG/HMG-API 기여자의 공개 맵과 카탈로그에서 단풍이 2026-11-28에 해당 앱과 기능만 선택해 편집한 발췌본입니다. 원본의 나머지 앱, 메서드와 다른 차종은 제외했습니다. 이용허락은 GNU Affero General Public License 제3판입니다. [라이선스 전문](../../../LICENSES/AGPL-3.0.txt) · [원저장소 고지](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/NOTICE.md)

| 동봉 파일 | 고정 원본 |
|---|---|
| [기능 선언](core/hookpoints/gpm.json) | [공식 GPM 카탈로그](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/core/hookpoints/gpm.json) |
| [공통 매핑](maps/base/gpm.json) | [공식 GPM 공통 맵](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/maps/base/gpm.json) |
| [국내 아이오닉 5](maps/hyundai/neev/kor/260902/car.json) | [공식 아이오닉 5 차량 맵](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/maps/hyundai/neev/kor/260902/car.json) |
| [국내 아이오닉 6](maps/hyundai/ceev/kor/260902/car.json) | [공식 아이오닉 6 차량 맵](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/maps/hyundai/ceev/kor/260902/car.json) |
