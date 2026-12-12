"""합성 패킷 설명의 숫자를 저장소 소스에서 재현한다. Python 3.10 이상과 JDK가 필요하다."""
import argparse
import base64
import json
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import SRC, compile_java, domain_sources, jdk


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--public-samples", type=Path, help="open-android-auto 공개 표본의 captures 폴더")
    args = cli.parse_args()
    android_only = {"DanpungAaClimateClient", "DanpungAutoProjection", "DanpungCarControl", "DanpungCcProto"}
    files = list(domain_sources())
    files.extend(p for p in (SRC / "kr-lanes").glob("*.java") if p.stem not in android_only)
    files.extend((ROOT / "tests/lanes").rglob("*.java"))
    files.append(HERE / "PacketWalkthrough.java")
    with tempfile.TemporaryDirectory() as temporary:
        out = Path(temporary) / "classes"
        compile_java(files, out)
        java = [jdk("java"), "-cp", str(out), "kr.danpung.PacketWalkthrough"]
        subprocess.run(java, cwd=temporary, check=True)
        if args.public_samples:
            for label, relative in (
                ("VW", "oem-vw-mib3oi-2026-04-06/messages.jsonl"),
                ("DHU", "active-navigation/aa_messages_active-navigation.jsonl"),
            ):
                path = args.public_samples / relative
                rows = []
                nav_channels = set()
                if label == "DHU":
                    config = json.loads((path.parent / "channel_map_active-navigation.json").read_bytes())
                    nav_channels = {int(k) for k, channel in config.items() if channel["service_type"] == "navigation"}
                with path.open(encoding="utf-8") as stream:
                    for line in stream:
                        event = json.loads(line)
                        if label == "VW":
                            if event["msg_type"] != 0x8006 or event["direction"] != "out":
                                continue
                            data = base64.b64decode(event["payload_b64"], validate=True)[:event["payload_len"]]
                        else:
                            if event["channel_id"] not in nav_channels:
                                continue
                            data = bytes.fromhex(event["payload_hex"])
                        if data[:2] == b"\x80\x06":
                            rows.append(data[2:].hex())
                print(label, end="  ", flush=True)
                subprocess.run([*java, "study"], input="".join(row + "\n" for row in rows),
                               text=True, cwd=temporary, check=True)


if __name__ == "__main__":
    main()
