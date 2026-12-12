"""KitKat 셸 비교용 r2 기준 사본. 설치 패키지에는 포함되지 않는다."""
import hashlib
from pathlib import Path

FIXTURES = Path(__file__).resolve().parents[1] / "fixtures/097r2"
SHA256 = {
    "dp-manager/common.sh": "127405f255c7642fa2ed8b83138b3ad0e9f3aabea60321891c315a36ebf5e357",
    "dp-manager/control.sh": "98de896ae9dc9cf457e46c7ac1edaba17f5e2860aae8baffd1e96880b08d98d6",
    "dp-manager/detailfilter.sh": "50368ca4391524f37e7076fee88b8f10cebbccf3db624e4a6c7f8e99e446bae2",
    "dp-manager/logd.sh": "ff4ffa981a3e7a04a75d947048ad7a981539449b780195dc656bbb6dd9d8d3e2",
    "dp-manager/logfilter.sh": "422f84e047f528ec651b59c7bbd19781b692c77b08f472e578f44bc1871b6f05",
    "dp-manager/native-health.sh": "8e59f55b6fcc604f566f7fd8a0692e5ff174944bc0eea8b1b519e503953c84e5",
    "dp-manager/settings.sh": "3522d8edcc781195419bb005736d2ba6a75067febede058bba37fdc966659071",
    "scripts/preun.sh": "17f3db2b0088f4bbc2052bcc98363a3f6c2333aece43bab7fe407e1830a713a3",
}


def read_script(relative: str) -> bytes:
    """공개 스냅샷과 개발 트리에서 같은 기준 바이트만 반환한다."""
    expected = SHA256[relative]
    data = (FIXTURES / relative).read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"r2 비교 스크립트 지문 불일치: {relative}")
    return data
