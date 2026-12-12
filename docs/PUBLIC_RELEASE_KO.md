# 공개 릴리스의 소스와 배포 파일 확인

[설치와 안전 모드](INSTALL_AND_SAFEMODE_KO.md) · [Android Auto 공조 ADB 명령](ADB_KO.md) · [변경 기록](CHANGELOG_KO.md) · [도구와 빌드](BUILD_HOSTS_KO.md)

## 어떤 커밋을 확인하나요?

공개판 `0.9.7-r6`은 **부모가 없는 단일 커밋**입니다. `release`와 주석 태그 `v0.9.7-r6`는 같은 제품 커밋을 가리킵니다. 설치 ZIP의 `BUILD_RECEIPT.json`과 내부 `BUILD`에 들어 있는 `commit`, `product_commit`, `test_commit`은 이 커밋 ID와 모두 일치해야 합니다.

## 0.9.7-r6 확인 방법

태그가 포함된 Git 체크아웃에서 실행하세요. GitHub의 소스 압축 파일에는 Git 이력이 없습니다.

```sh
git rev-list --count release
git rev-parse "v0.9.7-r6^{commit}"
git for-each-ref --format="%(contents)" refs/tags/v0.9.7-r6
```

첫 줄의 결과는 `1`입니다. 두 번째 명령은 제품 커밋 ID, 세 번째 명령은 태그 설명과 설치 ZIP 두 개의 SHA-256을 출력합니다. ZIP 안에 제품 커밋 ID가 들어가므로 ZIP을 만든 뒤 그 지문을 주석 태그와 릴리스에 기록합니다.

### 설치 파일 확인

첫 GitHub 공개판 **0.9.7-r6**의 릴리스에 직접 첨부하는 파일은 세 개입니다.

| 파일 | 용도 |
|---|---|
| `Danpung_0.9.7-r6_Fast_Install.zip` | 공식 7개 조합 |
| `Danpung_0.9.7-r6_Universal_Install.zip` | 그 밖의 국내형 Gen5W V039 이상 호환 후보 |
| `SHA256SUMS` | 위 두 ZIP의 SHA-256과 파일명, 한 줄씩 총 두 줄 |

설치할 때는 [차량에 맞는 ZIP](../README.md#설치-파일-선택) 하나와 `SHA256SUMS`만 받으면 됩니다. 릴리스에서 받은 `SHA256SUMS`의 두 줄이 위 명령으로 확인한 주석 태그의 두 체크섬과 일치해야 합니다.

[공용 안전 모드 USB](../README.md#공용-안전-모드-usb)는 저장소에서 제공하며 [별도 체크섬](../artifacts/usb/SHA256SUMS)을 사용합니다. 설치 ZIP과 같은 폴더에 두면 이름이 같은 `SHA256SUMS`를 덮어쓸 수 있습니다.

#### 설치 ZIP 하나만 받은 경우

다운로드한 폴더에서 아래 명령을 실행하세요. Universal을 받았다면 파일명의 `Fast`를 `Universal`로 바꿉니다. 출력한 64자리 값이 `SHA256SUMS`의 같은 이름 옆 값과 일치해야 합니다. 대소문자는 구분하지 않습니다. 다르면 설치하지 마세요.

| 호스트 | 명령 |
|---|---|
| Windows PowerShell | `Get-FileHash -LiteralPath .\Danpung_0.9.7-r6_Fast_Install.zip -Algorithm SHA256` |
| Linux | `sha256sum Danpung_0.9.7-r6_Fast_Install.zip` |
| macOS | `shasum -a 256 Danpung_0.9.7-r6_Fast_Install.zip` |

#### 두 설치 ZIP을 모두 검사하는 경우

ZIP 두 개와 릴리스의 `SHA256SUMS`를 한 폴더에 모은 뒤 그곳에서 실행합니다. 파일명이 틀리거나 중복된 목록, 누락된 파일과 잘못된 지문은 거부합니다.

**Windows PowerShell**

```powershell
$names = @('Danpung_0.9.7-r6_Fast_Install.zip', 'Danpung_0.9.7-r6_Universal_Install.zip')
$lines = @(Get-Content -LiteralPath .\SHA256SUMS -ErrorAction Stop)
if ($lines.Count -ne $names.Count) { throw '설치 ZIP 두 개의 체크섬이 필요합니다.' }
$seen = @{}
foreach ($line in $lines) {
    if ($line -cnotmatch '^([a-f0-9]{64})  ([A-Za-z0-9._-]+)$') { throw '잘못된 체크섬 형식' }
    $want = $Matches[1]
    $name = $Matches[2]
    if ($names -cnotcontains $name -or $seen.ContainsKey($name)) { throw "잘못되거나 중복된 파일명 $name" }
    $seen[$name] = $true
    $actual = Get-FileHash -LiteralPath $name -Algorithm SHA256 -ErrorAction Stop
    if ($actual.Hash -ne $want) { throw "불일치 $name" }
    "OK $name"
}
```

**Linux · macOS**

```sh
LC_ALL=C awk '
  length($1) != 64 || $1 !~ /^[a-f0-9]+$/ || $0 != $1 "  " $2 { bad = 1 }
  { seen[$2]++ }
  END {
    exit (bad || NR != 2 || seen["Danpung_0.9.7-r6_Fast_Install.zip"] != 1 ||
          seen["Danpung_0.9.7-r6_Universal_Install.zip"] != 1)
  }' SHA256SUMS && {
    case "$(uname -s)" in
        Darwin) shasum -a 256 -c SHA256SUMS ;;
        *) sha256sum -c SHA256SUMS ;;
    esac
}
```

**두 파일 모두 `OK`가 나왔을 때만** 다음 단계로 진행하세요.

## 같은 버전에서 파일 지문이 다를 때

출고된 실행 파일이 같아도 Git 커밋을 기록하는 `BUILD`와 외부 영수증이 바뀌면 설치 ZIP의 SHA-256도 달라집니다. 이 경우 공개판에 포함된 지문만 사용합니다. `payload_sha256`은 내부 `BUILD`를 제외한 멤버를 대조하는 용도입니다. 예전 파일의 전체 SHA-256이나 새 시험 결과를 대신하지 않습니다.

공개판에서 검증 도구나 시험이 바뀌어 소스 지문이 달라지면 두 설치 ZIP의 전체 엄격 회귀를 다시 실행합니다. 신규 개발 안내는 [호스트별 실행 절차](BUILD_HOSTS_KO.md)를 우선 확인하세요. 출고 당시의 도구 하위 문서와 도움말도 소스 지문에 포함됩니다. Windows의 체인 위임은 `--wsl`을 명시할 때만 작동합니다.

차량 검증은 [검증 범위](VERIFICATION_KO.md)를 확인합니다. ① 호스트·QEMU와 ② 펌웨어 복원 근거를 ③ 정차·④ 주행 결과로 확대하지 않습니다.
