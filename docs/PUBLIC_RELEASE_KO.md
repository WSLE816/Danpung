# 공개 릴리스의 소스와 배포 파일 확인

[설치와 안전 모드](INSTALL_AND_SAFEMODE_KO.md) · [Android Auto 공조 ADB 명령](ADB_KO.md) · [변경 기록](CHANGELOG_KO.md) · [도구와 빌드](BUILD_HOSTS_KO.md)

## 어떤 커밋을 확인하나요?

`release`에는 정식 버전마다 제품 커밋 하나를 추가합니다. `0.9.7-r6` → `0.9.8-r11` → `0.9.9-r5` → `1.0.0-r4` → `1.0.1-r7` → `1.0.2-r7` → `1.0.3-r4` → `1.0.4-r6` → `1.0.5-r9` 순서입니다. `1.0.5-r9`의 유일한 부모는 `1.0.4-r6`입니다. 개발 이력은 `main`에서 관리합니다.

[0.9.7-r6](https://github.com/WSLE816/Danpung/releases/tag/v0.9.7-r6) · [0.9.8-r11](https://github.com/WSLE816/Danpung/releases/tag/v0.9.8-r11) · [0.9.9-r5](https://github.com/WSLE816/Danpung/releases/tag/v0.9.9-r5) · [1.0.0-r4](https://github.com/WSLE816/Danpung/releases/tag/v1.0.0-r4) · [1.0.1-r7](https://github.com/WSLE816/Danpung/releases/tag/v1.0.1-r7) · [1.0.2-r7](https://github.com/WSLE816/Danpung/releases/tag/v1.0.2-r7) · [1.0.3-r4](https://github.com/WSLE816/Danpung/releases/tag/v1.0.3-r4) · [1.0.4-r6](https://github.com/WSLE816/Danpung/releases/tag/v1.0.4-r6) · [1.0.5-r9](https://github.com/WSLE816/Danpung/releases/tag/v1.0.5-r9) · [직전 버전과 소스 비교](https://github.com/WSLE816/Danpung/compare/v1.0.4-r6...v1.0.5-r9)

설치 ZIP의 `BUILD_RECEIPT.json`과 내부 `BUILD`에 기록된 `commit`, `product_commit`, `test_commit`은 모두 이 버전의 주석 태그가 가리키는 커밋과 일치해야 합니다.

## 1.0.5-r9 확인 방법

태그와 이력이 있는 Git 체크아웃에서 실행합니다. GitHub의 `Source code` ZIP에는 Git 이력이 없습니다.

```sh
git log --oneline --first-parent release
git rev-list --parents -n 1 v1.0.5-r9
git rev-parse "v1.0.4-r6^{commit}"
git for-each-ref --format="%(contents)" refs/tags/v1.0.5-r9
```

두 번째 명령은 `1.0.5-r9`의 커밋 ID와 부모 ID를 순서대로 출력합니다. 부모 ID는 세 번째 명령으로 확인한 `1.0.4-r6` 커밋 ID와 같아야 합니다. 마지막 명령은 태그 설명과 설치 ZIP 한 개의 SHA-256을 보여 줍니다.

### 설치 파일 확인

[정식 릴리스의 Assets](https://github.com/WSLE816/Danpung/releases/tag/v1.0.5-r9)에서 <strong>`Danpung_1.0.5-r9_Native_Install.zip`과 `SHA256SUMS`</strong>를 같은 폴더에 받으세요. `0.9.9-r5`, `1.0.0-r4`, `1.0.1-r7`, `1.0.2-r7`, `1.0.3-r4`, `1.0.4-r6`의 Native 설치본과 그 이전 두 버전의 Fast·Universal 설치본은 각 버전의 릴리스에서 받을 수 있습니다. 공용 [안전 모드 USB](../README.md#공용-안전-모드-usb)와 [순정 파일 추출 USB](../README.md#stock-extractor)는 [별도 체크섬](../artifacts/usb/SHA256SUMS)을 사용하므로 다른 폴더에 저장하세요.

`SHA256SUMS`에는 소문자 SHA-256과 공백 두 칸, 설치 ZIP 파일명으로 구성된 한 줄이 들어 있습니다. 이 줄이 주석 태그의 지문 행과 일치하는지 확인합니다. 설치 ZIP이 있는 폴더에서 다음 명령을 실행하고 **`OK`가 표시된 경우에만** [설치 절차](INSTALL_AND_SAFEMODE_KO.md)를 진행하세요.

**Windows PowerShell**

```powershell
$name = 'Danpung_1.0.5-r9_Native_Install.zip'
$lines = @(Get-Content -LiteralPath .\SHA256SUMS -ErrorAction Stop)
$digest = (Get-FileHash -LiteralPath $name -Algorithm SHA256 -ErrorAction Stop).Hash.ToLowerInvariant()
if ($lines.Count -ne 1 -or $lines[0] -cne "$digest  $name") { throw '파일명 또는 SHA-256 불일치' }
Write-Output "OK $name"
```

**Linux와 macOS**

```sh
file='Danpung_1.0.5-r9_Native_Install.zip'
if [ "$(uname -s)" = Darwin ]; then
    digest=$(shasum -a 256 "$file")
else
    digest=$(sha256sum "$file")
fi &&
    printf '%s\n' "$digest" | cmp -s - SHA256SUMS &&
    printf 'OK %s\n' "$file"
```

## 같은 버전에서 파일 지문이 다를 때

앱에서 같은 `1.0.5-r9`가 보이더라도 파일명에 `_Test_`가 들어간 ZIP은 실차 시험용입니다. 정식 설치 ZIP의 `BUILD_RECEIPT.json`에서 `package_variant=native`, `build_tier=official-release`, `native_rule_count=14`, `fast_delta_count=0`을 확인할 수 있습니다. [첫 설치와 설정 유지](USER_GUIDE_KO.md#native-trial)도 확인하세요.

출고된 실행 파일이 같아도 Git 커밋을 기록하는 `BUILD`와 외부 영수증이 바뀌면 설치 ZIP의 SHA-256도 달라집니다. 이 경우 공개판에 포함된 지문만 사용합니다. `payload_sha256`은 내부 `BUILD`를 제외한 멤버를 대조하는 용도입니다. 예전 파일의 전체 SHA-256이나 새 시험 결과를 대신하지 않습니다.

공개판에서 검증 도구나 시험이 바뀌어 소스 지문이 달라지면 배포하는 설치 ZIP마다 엄격 회귀를 다시 실행합니다. 신규 개발 안내는 [호스트별 실행 절차](BUILD_HOSTS_KO.md)를 우선 확인하세요. 출고 당시의 도구 하위 문서와 도움말도 소스 지문에 포함됩니다. Windows의 체인 위임은 `--wsl`을 명시할 때만 작동합니다.

차량 검증은 [검증 범위](VERIFICATION_KO.md)를 확인합니다. ① 호스트·QEMU와 ② 펌웨어 복원 근거를 ③ 정차·④ 주행 결과로 확대하지 않습니다.
