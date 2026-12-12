"""Read only the original r1 failure cases used by the comparison tests."""
import hashlib
from pathlib import Path

FIXTURES = Path(__file__).resolve().parents[1] / "fixtures/097r1/dp-manager"
SHA256 = {
    "common.sh": "ccfcceec4414da7c48ffcfe05135418bf4f53c40098f69a21a6489d3a9045c3e",
    "control.sh": "1bd1f48f83011a4ce08acb6ef7bffe60b272297a925ac5c66380ffc29fe04aba",
    "detailfilter.sh": "826d7714417942c8717e9de010c1bf11e38b6e88e5dfbbedf75f7da0dc25d8ab",
    "logd.sh": "ebca08b9807e4efedfb73ba27701aafd4179d84236aa055867ab03d6955c15a8",
    "logfilter.sh": "3dfbabd8067dcd397ddc2b1b9e872754c4ceb05b00610a02fc1c7488de904717",
    "native-health.sh": "b860d4c08b9b19bc892b3d29d00d8e139ba27e8424d893f4d637989bc60f59da",
    "settings.sh": "fd8fd7e702c56acbe6ce221b40e30447089c19f84942699b1ba216a0deda8ca8"
}


def read_script(name: str) -> bytes:
    expected = SHA256[name]
    data = (FIXTURES / name).read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"r1 비교 스크립트 지문 불일치: {name}")
    return data
