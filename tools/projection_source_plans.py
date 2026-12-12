"""Read the three approved r5 projection builds from the private companion vault."""
import hashlib
import json
from pathlib import Path
from aa_pic import pack_feature
from private_vault import native_plans_dir

from vehicle_port import ROOT


TARGETS = {
    "aa-receiver": ("libautoreceiver_infobank.so", "05e9be456b5db0c4ed10ef70c184a6c1e4a684ac3b8231c141fef7bb5dc89306",
                    {"src/kr-aanav/transport.S": "81a91078f4392ccf9a116576fff4a7a64e80680f4d71c0eb1786ebfca752d8ed",
                     "src/kr-wired/utf8_prefix.S": "59dccb12139d0b4470340e79a5a423cf6e7ce95eebbc05ce293152b3fa441e29"}),
    "carplay-core": ("libCarPlayCore.so", "b3d6e564e01843b758a995116f237e255a6bf2e5e776a613591ff148bb57023a",
                     {"src/kr-cpclimate/native/seg.S": "2ff9981d3e2d69b99ace3108e1e0df4981224a183bde653ec8901d1acdd208d5",
                      "src/kr-cpclimate/native/cpc.h": "e2250ec67455cf18fd66ccc277dd3b6a1cb77fc044248fc1f198df365122c6b8",
                      "src/kr-cpclimate/native/link_seg.inc": "3126c40070296cbda838a27fef2dd066b212978de0f83a815fa0a8012c13444e",
                      "src/d-native/include/d_micro_abi_v2.h": "b77c773f091c4f1079c5de172f52438ff3a1ca73c65d3377f157d2a7a680b5b5"}),
    "iap2-session": ("libiap2session.so", "2f299be06604f9fdbb57e5504218c39cb2cdcd3d9e64a11946248a1d474f43a6",
                     {"src/kr-cptheme/native/seg.S": "c72c90c396f34cee09565cac71f0cb69efd435719e3b4c9cafa2b104bc0c39e6",
                      "src/kr-cptheme/native/theme.h": "ecedcda82768676fce1b83f0820acd0584f4389d03332452e3192a358e9e6c86",
                      "src/kr-cptheme/native/item_span.c": "0d5bea88c9e2ae7e8afec6107275257e631f4dc5953d87ed10a2368b56448523",
                      "src/kr-cptheme/native/item_span.h": "743aeefbfff48fd42ae4e967e6c66a24bb084722d0fe87240c6465ab7351687e",
                      "src/d-native/include/d_micro_abi_v2.h": "b77c773f091c4f1079c5de172f52438ff3a1ca73c65d3377f157d2a7a680b5b5"}),
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def bundle(feature, *, folder=None):
    if folder is None:
        folder = native_plans_dir() / feature
    name, approved, sources = TARGETS[feature]
    raw = (folder / "source_plan.json").read_bytes()
    if sha(raw) != approved:
        raise ValueError(f"{feature}: 승인된 소스 재빌드 명세 지문 불일치")
    plan = json.loads(raw)
    data = (folder / "feature.bin").read_bytes()
    if (plan["soname"] != name or plan["feature"] != feature or sha(data) != plan["payload_sha256"]
            or len(data) + plan["payload_offset"] != plan["output_size"]):
        raise ValueError(f"{feature}: 링크 산출물과 소스 영수증 불일치")
    spec = (ROOT / "toolchain/native-recipes" / feature / "recipe.json").read_bytes()
    contract = json.loads(spec)
    if feature == "aa-receiver":
        data = pack_feature(data, contract)
    if (contract["soname"], contract["feature"], contract["payload_sha256"]) != (name, feature, sha(data)):
        raise ValueError("구조 명세와 기능 페이로드가 일치하지 않습니다.")
    fp = (sha(spec) + "\n").encode("ascii")
    prefix = f"files/native-porter/{feature}/"
    members = {prefix+"recipe.json": spec, prefix+"fragment.fp": fp, prefix+"feature.bin": data}
    for path, expected in sources.items():
        source = (ROOT / path).read_bytes()
        if sha(source) != expected:
            raise ValueError(f"{feature}: 패키지에 넣을 소스와 검증한 릴리스 소스가 다릅니다: {path}")
        members[prefix + Path(path).name] = source
    return members, f"asmfrag|{name}|{feature}|{sha(fp)}\n".encode("ascii")
