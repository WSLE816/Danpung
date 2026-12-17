"""공식 V040 순정 시스템의 차종별 빌드 입력을 확인한다."""
import hashlib
from pathlib import Path

from vehicle_port import ROOT, read_json, relative_file


NEEV_ID = "hyundai/neev/kor/261103"
INPUT_COUNTS = {
    NEEV_ID: 66,
    "hyundai/ax1/kor/261103": 66,
    "hyundai/nx4/kor/261103": 67,
    "kia/cvev/kor/261103": 66,
    "hyundai/ceev/kor/261103": 67,
}


def check_v040_inputs(stock, profile_id=NEEV_ID):
    if profile_id not in INPUT_COUNTS:
        raise ValueError(f"미등록 V040 프로필 {profile_id}")
    directory = ROOT / "profiles" / profile_id
    pins = read_json(directory / "inputs.json")
    profile = read_json(directory / "profile.json")
    required = set(profile["stock"]) | {"lib/libc.so"}
    if profile["model"] == "nx4_kr":
        required.add("onebin/nx4hev_kr/featurexml.cfg")
    if profile["model"] == "ceev_kr":
        # 차량 추출본에는 활성 모델과 별개로 빈 지역 표시 파일이 포함된다.
        required.add("onebin/car_region/featurexml.cfg")
    if len(pins) != INPUT_COUNTS[profile_id] or not required <= pins.keys():
        raise ValueError(f"{profile_id}: V040 순정 입력 목록 불일치")
    for name, expected in pins.items():
        digest = hashlib.sha256(relative_file(Path(stock), name).read_bytes()).hexdigest()
        if digest != expected or (name in profile["stock"] and digest != profile["stock"][name]["sha256"]):
            raise ValueError(f"{profile_id}: V040 순정 입력 지문 불일치 {name}")
