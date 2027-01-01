# 국내형 Gen5W의 USB Wi-Fi와 무선 프로젝션

기본 절차는 **1.0.3-r4** 기준입니다. 개발판의 정비 안내는 1.0.5-r5에서 추가했고 1.0.5-r6에서 설치 상태별 절차를 구분했습니다. 단풍은 차량에서 이미 구동 중인 Wi-Fi를 확인하고 무선 Android Auto(AA)와 CarPlay(CP)에 연결합니다. 드라이버 설치, 핫스팟 생성, 주파수 선택은 차량 또는 Wi-Fi 지원 패키지가 담당합니다. NEMESIS와 순정 방화벽 시작 파일은 그대로 유지합니다.

## 개발판의 JMK Wi-Fi 첫 설치와 HMG-API 제거

단풍은 `jmk-ambient-sound`, `jmk-wifi`, `jmk-map-menu`, `usbwifi.hotspot`을 각각 허용합니다. Wi-Fi 제공자는 하나만 선택하세요. [JMK Wi-Fi 3.0.3](https://github.com/JMK-labs/jmk-gen5w/tree/165fb8cb03cd22c1ed69ea8861d80b3d2f884e84/update)은 `usbwifi.hotspot`과 함께 설치할 수 없습니다.

JMK Wi-Fi를 처음 설치할 때는 JMK 런처와 Wi-Fi를 단풍보다 먼저 설치하세요. 이미 무선 연결이 되면 이 절차를 위해 드라이버를 다시 설치할 필요가 없습니다.

이미 단풍이 설치되어 있으면 JMK Wi-Fi 3.0.3이 `libhardware_legacy.so`의 순정 상태를 확인하지 못해 `preinstall failed rc=1`로 멈출 수 있습니다. [HMG-API 1.1.0 복원](https://github.com/Open-HMG/HMG-API/blob/v1.1.0/core/runtime/java/hmgapi/engine/Engine.java#L2138-L2166)에서 `.hmgapi-new` 생성 시 `EROFS`가 보이면 권한 XML을 복원하지 못한 상태입니다. 두 경우 모두 [NEMESIS 1.17.4](https://github.com/xwtk/hmg_nemesis/blob/v1.17.4/NEMESIS%20Source/native/livepatch.c#L326-L389)와 [1.18.0](https://github.com/xwtk/hmg_nemesis/blob/v1.18.0/NEMESIS%20Source/native/livepatch.c#L343-L409)의 읽기 전용 디렉터리 적용 방식과 관련이 있습니다. `rc=1`만으로 원인을 단정할 수는 없습니다.

[설치 제보 #8의 후속 안내](https://github.com/WSLE816/Danpung/issues/8#issuecomment-8190781654)처럼 단풍에서 추가한 라이브러리 4개와 권한 XML 4개는 두 폴더를 통해 노출됩니다. LivePatch가 활성화되면 `/system/lib`와 `/system/etc/permissions`에 읽기 전용 디렉터리가 보일 수 있습니다. 이 상태에서는 원본 파일을 찾거나 임시 파일을 만드는 다른 패키지의 작업이 실패할 수 있습니다.

- **단풍을 이미 제거한 경우**　JMK Wi-Fi가 정상이라면 그대로 두세요. HMG-API 제거가 남았다면 다른 LivePatch의 영향도 확인하고 [HMG-API 공식 제거 절차](https://github.com/Open-HMG/HMG-API/tree/v1.1.0)와 재부팅을 마친 뒤 단풍을 다시 설치하세요. 제거가 실패했다면 원본 백업과 복구 기록을 보존하세요.
- **단풍 사용 중**　정비할 때마다 단풍을 제거할 필요는 없습니다. 아래 순서를 따르세요.

1. P단으로 정차 후 로그와 설정을 USB로 보관합니다. 진행 중인 설치나 제거가 끝날 때까지 기다립니다.
2. 단풍 **진단 → 안전 모드 전환 (순정 부팅)**으로 재부팅합니다. 모든 LivePatch 패키지에 영향을 줍니다. 1.0.5-r5부터 **진단 → LivePatch**의 **패치 해제 확인** 표시를 살핍니다. 미확인 상태면 작업을 멈추고 진단 로그를 보관합니다.
3. 필요한 작업만 공식 설치기 또는 제거기로 한 건씩 진행합니다. HMG-API 복원이 중단된 경우 기존 복구 기록과 백업을 남겨 둔 채 공식 제거 절차부터 마칩니다. 실패했다면 다른 설치를 이어서 실행하지 않고 최초 실패 문구를 보관합니다.
4. 작업이 끝나면 **진단 → 안전 모드 해제 (단풍 복귀)**를 선택하고 재부팅한 뒤 **진단 → 무결성**과 무선 연결을 확인합니다. 설치·제거 과정에서 재부팅이 있었다면 다음 작업 전 적용 상태를 다시 확인합니다.

여기서 해제 확인은 NEMESIS가 보고한 패치 상태입니다. 타사 패키지의 설치 결과는 해당 설치기에서 확인하세요. `/system`을 강제로 변경하거나 파일을 직접 지우지 마세요.

## 먼저 관리 앱에서 확인할 사항

정차 상태에서 단풍 관리 앱의 **진단 → 동글**을 누르세요. 로그 수집을 켜지 않아도 됩니다.

| 표시 | 확인할 사항 |
|---|---|
| 차량 Wi-Fi 감지, 순정 관리 AP | 내장 모듈이 있으면 USB 동글을 추가할 필요가 없습니다. USB 동글도 순정이 관리할 수 있으므로 USB ID와 드라이버 표시를 함께 봅니다. |
| USB ID와 드라이버, 권장 사양 충족 | 드라이버가 WLAN을 만들었습니다. AP의 동작 여부와 AA·CP 수신 정책을 아래에서 따로 확인합니다. |
| USB ID와 칩셋 계열 후보, WLAN 미생성 | USB 장치는 보입니다. 해당 하드웨어와 차량 커널에 맞는 드라이버, 설치 후 재시동 여부를 확인합니다. 후보명만으로 사양을 판정하지 않습니다. |
| Wi-Fi 미인식 | 단풍이 내장 Wi-Fi 부재를 확인했고 사용 가능한 무선 인터페이스도 찾지 못했습니다. 동글 연결, 지원 패키지, 차종과 펌웨어를 확인합니다. |
| 외부 Wi-Fi 접속 모드 | 차량이 다른 핫스팟에 접속하는 STA 상태입니다. 외부 패키지가 차량을 AP로 전환한 뒤 다시 확인합니다. |
| 확인 필요, 확인 실패 | 근거가 부족합니다. 성능 미달 또는 방화벽 차단으로 단정하지 않습니다. |

부팅 후 제공자가 외부 AP 부재를 연속해서 보고하고 커널에서도 WLAN이 보이지 않는 상태가 **45초** 지속되면 한 번 안내합니다. 이 시간은 부팅 시각부터 계산하지 않습니다. 관리 앱은 화면을 열거나 상태를 갱신할 때 같은 조건을 확인합니다. 미인식 안내의 QR과 주소는 [JMK 저장소](https://github.com/JMK-labs/jmk-gen5w)를 가리킵니다. 안내를 닫은 뒤에는 **진단 → USB Wi-Fi 드라이버 안내 · JMK QR**을 누르세요. **동글 확인**을 누르면 진단 탭에서 다시 조회합니다. 무선 장치가 생기거나 지원 여부를 확인할 수 없으면 미인식 안내를 보류합니다. AP가 꺼진 상태나 휴대전화의 접속 실패도 별도 상황입니다.

### Wi-Fi 드라이버가 필요한 경우

[JMK의 동글 준비 안내](https://jmk-labs.github.io/jmk-gen5w/start/)에서 칩셋을 확인하고 [JMK GitHub 저장소](https://github.com/JMK-labs/jmk-gen5w)와 [설치 및 충돌 안내](https://jmk-labs.github.io/jmk-gen5w/install/)를 참조하세요. 필요한 구성은 **Wi-Fi Driver**(`jmk-wifi`)와 해당 버전이 요구하는 런처입니다. 예를 들어 2.2.1의 메타데이터에는 `jmk-map-menu@>=3.7.3`과 `usb-handler@>=1.17.1`이 지정되어 있습니다. 단풍의 NEMESIS 최소 버전은 1.17.4입니다.

JMK 일괄 설치에는 다른 앱도 들어 있습니다. JMK 안내에 따르면 단풍이 설치된 경우 Wireless AutoPlay와 HUD를 건너뜁니다. 다른 USB Wi-Fi 패키지가 있으면 드라이버도 건너뛸 수 있습니다. 설치 로그에서 Wi-Fi Driver의 결과를 확인하세요. 같은 동글을 제어하는 드라이버 두 개나 무선 프로젝션 구현 두 개를 동시에 설치하지 마세요. 단풍은 이들 패키지를 자동으로 내려받거나 교체하지 않습니다.

## 패키지를 구분하는 기준

같은 ID를 쓰는 서로 다른 구현이 있습니다. 먼저 실제 인터페이스와 AP 관리자를 확인합니다. 아래 표는 2026년 12월 16일에 검토한 공개 소스와 패키지 구성에 근거합니다. 행별 링크는 조사 시점의 소스를 가리킵니다. **표에 있는 드라이버를 모두 실차에서 시험한 것은 아닙니다.**

### 순정 관리 경로

사용 가능한 내장 모듈이 최우선입니다. 순정이 USB `wlan0`을 관리하면 Android Wi-Fi 서비스와 순정 프로젝션 경로를 유지합니다. 차량이 이미 AP를 소유한 경우 외부의 접속 정보를 읽어 덮어쓰지 않습니다.

| 출처 | 구성 및 단풍에서의 판단 |
|---|---|
| [JMK Wi-Fi Driver](https://github.com/JMK-labs/jmk-gen5w/blob/8c902b7642a4f805db70b4a8190b262318e55fb5/docs/features.md) | `jmk-wifi` 1.5.6, 1.6.1, 1.6.7, 2.2.1의 배포본을 대조했습니다. RTL88x2BU와 RTL8851BU 계열을 확인했습니다. 순정 AP가 활성 상태여야 합니다. [AX900 계열의 부팅 전 연결 조건](https://jmk-labs.github.io/jmk-gen5w/install/)도 확인하세요. |
| [GRT47 Stock USB WLAN](https://github.com/GRT47/HKG_5W_Stock_USB_Wlan/blob/82c4bc6be1acf7473df21b8946da390ad16e2d92/README.md) | `stock.hotspot`은 내장 모듈 또는 USB `wlan0`을 순정에서 관리합니다. 별도 `rtwlan0` AP를 만드는 아래 GRT47 제품과 동작이 다릅니다. |
| [MANN1309 EV6 KR](https://github.com/MANN1309/ev6-kr-usbwifi-dongle/blob/5b505206a4ff3766f0a015176beb7f7beb8fb573/pkg/NEMESIS.data) | `usbwifi.hotspot`이라는 ID로 USB `wlan0`을 순정 쪽에 연결합니다. 소스의 4.14.1 메타데이터는 `CVEV.KOR*` 전용입니다. [README](https://github.com/MANN1309/ev6-kr-usbwifi-dongle/blob/5b505206a4ff3766f0a015176beb7f7beb8fb573/README.md)의 배포판 표기는 4.14.0입니다. |
| [Chunwol Gen5W KR](https://github.com/Chunwol/gen5w-kr/blob/414404ef62cd8b2b5accdab6b0df7897152174ff/docs/usb-wifi-experiment.md) | `gen5w.kr.dongle` 0.3.62의 AR9271·AR7010 및 `ath9k_htc` 구성입니다. V039 실험 범위이며 다른 차량에 설치 가능하다는 뜻은 아닙니다. 802.11n 계열은 단풍 권장 사양보다 낮습니다. |

### 독립 USB AP 경로

순정 무선 장치가 없다는 근거가 있고 별도의 USB AP가 활성화돼야 합니다. 단풍은 AP 설정의 소유자, 실행 파일, 모드, 인터페이스, 보안 방식과 실제 가동 상태를 대조합니다. 범용 탐색에서 독립 AP가 둘 이상이거나 핫스팟 설정만 남은 경우에는 사용하지 않습니다.

| 출처 | 구성 및 단풍에서의 판단 |
|---|---|
| [GRT47 USB WLAN](https://github.com/GRT47/HKG_5W_USB_Wlan/blob/ead8f6f8d8718a36d522a6b4229adaeb06513db1/ota/usbwifi-hotspot-daemon.sh) | `usbwifi.hotspot`의 별도 `hostapd_usb`가 `rtwlan0` 등을 관리합니다. AP 모드의 제어 응답과 실시간 상태가 일치해야 합니다. 클라이언트 모드에는 임대 정보를 발급하지 않습니다. |
| [hwjang1 EV6 KR](https://github.com/hwjang1/ev6kr-wireless-carplay/blob/748595813c3cc1d5b0f1511d2027194f79c8a867/hotspot/README.md) | `ev6kr.usbap`은 독립 `rtwlan` AP를 제공합니다. [기존 동기화 도구](https://github.com/hwjang1/ev6kr-wireless-carplay/blob/748595813c3cc1d5b0f1511d2027194f79c8a867/apsync/NEMESIS.data) `ev6kr.usbap.sync`는 자체 드라이버가 아닙니다. 단풍과 동시 운용할 수 있는지는 각 구성 요소의 점유 범위도 확인해야 합니다. |
| [DL3 Wireless LAN AP](https://github.com/lunenk/DL3-Suite/blob/b2509da29afc8083bae64b68b12cf0bf4f0348a3/dl3-setup/lan-ap/svc/hotspot.sh#L739-L744) | K5 DL3용 `dl3.carplay.hotspot` 1.1.1이 사용하는 `dl3ap0`만 별도 이름으로 인식합니다. 보조 포트와 비슷한 이름은 허용하지 않습니다. DL3 Suite의 다른 CarPlay 구성이나 DL3 차량 전체의 호환성은 별도 검증이 필요합니다. |
| [HMG-Seogaemo Wi-Fi](https://github.com/seogaemo/hmg-seogaemo/blob/0e4b9bd0918ebc308722274744b5e951dd502754/modules/wifi/module.sh) | `usb_role=carplay_ap`에서 별도 작업 디렉터리와 상대 설정 파일명을 쓰는 형태입니다. 검증된 전용 디렉터리 안의 단일 파일과 실행 중인 AP의 일치 여부를 검사합니다. `client`는 제외합니다. 2.4 GHz 구성이면 무선 AA의 5 GHz 요구를 보장하지 못합니다. |

### 제한이 있거나 독립 지원 패키지로 보기 어려운 구성

| 검토한 출처 | 제약 |
|---|---|
| [ch0iiih HMG USB Wi-Fi](https://github.com/ch0iiih/hmg-usb-wifi/blob/c3b0d0162e458bf9746147f65267adc1c1894575/README.ko.md) | HMG-API용 RTL8822BU 시험 모듈입니다. 순정 HAL 연동과 Archer T3U Nano의 ID를 참고했습니다. HMG-API 모듈 설치 기능은 포함하지 않습니다. |
| [Geijoh HMG-API USB Wi-Fi](https://github.com/Geijoh/hmgapi-usb-wifi/blob/0e99133f73a7de20498071c4d734ea2e2271809d/usb-wifi/mod.json) | RTL8811AU 계열의 해외 차종 전용 시험 구성입니다. ID는 진단에서만 사용합니다. |
| [Seikoz RTL8812BU](https://github.com/Seikoz/nemesis-gen5w-rtl8812bu-projection/blob/95c3fd1b69b23f3bd7feb503b3cb5a533c7e3582/README.md) | `realtek.88x2bu`와 별도 프로젝션 구성의 묶음입니다. 드라이버로 `rtwlan0`이 생겨도 검증된 AP가 있어야 합니다. |
| [아이오닉 5 외장 USB CarPlay](https://github.com/neev-c5g/ioniq5-external-wirelss-carplay/blob/b3a0f39cb50ca47204c00c23e6ac524fa6652060/README.md) | HMG-API용 준비 도구는 GRT47의 별도 배포물을 사용합니다. 하드웨어 지원은 실제 GRT47 AP에 따라 판단합니다. |
| [NX4 RTL8188EU](https://github.com/EGG-RAMYON/nx4-rtl8188eu-nemesis/blob/f8e10d05afef87451afaa9332a47f2ff39dc1647/README.md) | 무선 클라이언트 실험으로 AA 수신기 상태도 바꿉니다. 차량 AP 제공자로 취급하지 않습니다. |
| [RTL8831BU 애드온](https://github.com/EGG-RAMYON/korea-projection-rtl8831bu-addon/blob/ac4a7fb2ad6e4cdd7893df3f13bece5cec752da7/addon/pkg/NEMESIS.data) | `korea.projection@1.8.0`과 특정 NX4HEV V039에 묶인 애드온입니다. |
| [Korea Projection 1.8.1](https://github.com/StopDragon/korea-projection/blob/2376092ad300332065ce3e48b29dcd11abc7c403/nemesis-pkg/korea.projection/NEMESIS.data) · [Wireless Projection](https://github.com/xwtk/wireless.projection/blob/4792a329f61ef75a1ad23082e015d16fb0ecae4d/README.md) · [Leafia Plus](https://github.com/VysseCodes/HMG-Leafia-Plus/blob/db371907d20d340c791e1cab6502d7ae2e7c4dd6/README.md) | 같은 프로젝션 기능을 담당하는 별개 제품입니다. 단풍에 필요한 독립 드라이버로 설치하지 않습니다. |
| [Wi-Fi Recovery](https://github.com/xwtk/projection.wifi-recovery/blob/df87baeeda9e156638b38bd4caca717fc2b1f7f1/README.md) · [Network Menu](https://github.com/jihoon-seo/network.menu/blob/7767b7b7192156c9cfbba9c8ff62b0e8dbaedc35/README.md) · [DN8 Bridge](https://github.com/so4869/HyundaiS5W-Carrot-Bridge/blob/cb82a6d20927e0212701329875636da4587a2095/package/svc/bridge.sh) | 복구 도구, 메뉴, 다른 용도의 AP입니다. `kpp0` 같은 별도 통신망에 단풍의 수신 예외를 추가하지 않습니다. |
| `niro.carplay.hotspot` · `aa.usbwifi` | 패키지의 충돌 목록에서 이름을 확인했습니다. 해당 이름만으로 설치 대상이나 활성 AP 경로를 판정할 수 없습니다. |

## 칩셋과 성능 표시의 한계

[USB ID 표](../../src/d-native/crates/d-core/src/usbwifi/radio/family.rs)는 8개 계열 113쌍을 담습니다. 배포 모듈 18개의 `alias=usb:`에서 중복을 제거한 90쌍, 기존·별도 근거의 9쌍, [Linux v6.19 RTL8852BU 계열](https://github.com/torvalds/linux/blob/v6.19/drivers/net/wireless/realtek/rtw89/rtw8852bu.c#L34-L61)의 14쌍입니다. 이 수는 동글 제품 수나 호환 인증 수가 아닙니다. 동일한 판매명도 리비전에 따라 칩셋이 다르고 한 동글이 여러 인터페이스를 만들 수 있습니다.

- **권장 사양**은 듀얼밴드, 5 GHz AP, 양방향 2개 이상 공간 스트림과 AC1200급 또는 AX1800급 이상입니다. [실제 커널 응답의 판정](../../src/d-native/crates/d-core/src/usbwifi/radio.rs)에는 대역과 채널, 인터페이스 종류, HT·VHT·HE 폭과 MCS 정보가 쓰입니다.
- `0BDA:B832`는 [DL3 패키지의 로더 선택](https://github.com/lunenk/DL3-Suite/blob/b2509da29afc8083bae64b68b12cf0bf4f0348a3/dl3-setup/lan-ap/svc/hotspot.sh#L14-L28)과 Linux의 계열 표기가 다릅니다. 드라이버와 ID가 서로 다른 계열을 가리키면 미확인으로 남기고, 로더 이름만 보고 단일 스트림 경고를 띄우지 않습니다. Linux의 분류만으로 차량용 커널 모듈 지원을 약속할 수 없습니다.
- **충족**은 커널이 보고한 능력을 기준으로 합니다. 현재 연결 속도, 간섭, 온도, 장시간 안정성은 별도입니다. ID만으로 고성능을 확정하지 않습니다. 명확히 단일 스트림이거나 802.11n에 한정되는 계열은 그 근거를 표시합니다.
- **Wi-Fi 미생성**은 성능 등급과 별개입니다. 모듈이 바인딩되기 전에는 알려진 USB ID도 후보로만 표시합니다. 드라이버의 하드웨어 지원 여부와 차량용 AP 기능은 각각 확인해야 합니다.

수신 예외의 조건과 로그는 [무선 제공자와 수신 정책](wireless-provider.md)에서 설명합니다.
