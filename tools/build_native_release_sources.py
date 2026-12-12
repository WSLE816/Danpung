"""단풍 V039 세 완성 기능을 순정과 소스에서 비공개 폴더로 재생성한다."""
import argparse
from pathlib import Path
import shutil
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
from common import ToolEnv, require
from native_stages import build_wired_aa_base, run_aanav_native, run_cpcore_native, run_iap2_native
from projection_source_plans import TARGETS, sha
from private_vault import native_plans_dir


def upstream(recipe):
    rows = recipe.read_text(encoding="utf-8").splitlines()
    require("id aa-tbt-48ee793a" in rows and "file /system/lib/libautoreceiver_infobank.so" in rows,
            "wrong upstream navigation feature")
    segments = [line.split() for line in rows if line.startswith("segment ")]
    require(len(segments) == 1 and len(segments[0]) == 3 and segments[0][1] == "0x1c4120",
            "unexpected upstream navigation segment")
    return bytes.fromhex(segments[0][2])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stock", required=True, type=Path, help="해당 차량의 순정 system")
    parser.add_argument("--upstream-aa-recipe", type=Path, help="검토된 Open-HMG V039 TBT 원본 recipe")
    parser.add_argument("--output", required=True, type=Path, help="새 비공개 출력 디렉터리")
    parser.add_argument("--cache", type=Path, default=Path.home()/".cache/danpung")
    args = parser.parse_args()
    if args.output.exists() or args.output.resolve().is_relative_to(ROOT):
        parser.error("공개 개발 트리 밖의 새 비공개 출력 폴더를 지정하세요.")
    if args.upstream_aa_recipe:
        helper = upstream(args.upstream_aa_recipe)
    else:
        helper = (native_plans_dir() / "upstream/tbt-v039.thumb").read_bytes()
    tools = ToolEnv(args.cache)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as temp:
        work = Path(temp)
        ready = work/"deliver"
        ready.mkdir()
        (ready/"upstream").mkdir()
        (ready/"upstream/tbt-v039.thumb").write_bytes(helper)
        raw = (args.stock/"lib/libautoreceiver_infobank.so").read_bytes()
        wired = work/"wired.so"
        wired.write_bytes(build_wired_aa_base(raw, upstream_segment=helper))
        run_aanav_native(tools, args.stock, wired, work/"aa-receiver", None)
        run_cpcore_native(tools, args.stock, work/"carplay-core", None)
        run_iap2_native(tools, args.stock, work/"iap2-session", None)
        for feature, (_, expected, _) in TARGETS.items():
            plan = work/feature/"plan"
            require(sha((plan/"source_plan.json").read_bytes()) == expected,
                    f"{feature} source build differs from approved release")
            shutil.copytree(plan, ready/feature)
        ready.rename(args.output)
    print(args.output)


if __name__ == "__main__":
    main()
