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
    "carplay-core": ("libCarPlayCore.so", "0bdd9dc1cf9f048365bed4a0eb9b5884d8d7ecc435c0f0c3bfd71f9ef80e0359",
                     {"src/kr-cpclimate/native/seg.S": "2ff9981d3e2d69b99ace3108e1e0df4981224a183bde653ec8901d1acdd208d5",
                      "src/kr-cpclimate/native/cpc.h": "e2250ec67455cf18fd66ccc277dd3b6a1cb77fc044248fc1f198df365122c6b8",
                      "src/kr-cpclimate/native/link_seg.inc": "c63d076839bdc6694405803727cfd1d1dc1e05e78612dcefea514d8bfeb4b660",
                      "src/d-native/include/d_micro_abi_v2.h": "b77c773f091c4f1079c5de172f52438ff3a1ca73c65d3377f157d2a7a680b5b5"}),
    "iap2-session": ("libiap2session.so", "2797c761d16796c2333075f23d166490fd30b5d0fa72a843d58cc4d0b3067ce3",
                     {"src/kr-cptheme/native/seg.S": "e740814385f2f1125927fe776312676fcc426fa8427233bb55852d2d818ee5ed",
                      "src/kr-cptheme/native/theme.h": "ecedcda82768676fce1b83f0820acd0584f4389d03332452e3192a358e9e6c86",
                      "src/kr-cptheme/native/item_span.rs": "8a29072609fdf23068a65a58be60e9c6aca1bec0a6edd2b235a04e751ec146b1",
                      "src/kr-cptheme/native/item_span.h": "45a1c7ef56bdc95f76f81333fe38b9dfb95f12fb31aef53a59b20a8c3388d1f3",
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
