"""후보의 정상 QEMU 세션·화면·안내음·콜백 회귀를 단독 실행한다."""
import argparse
import os
from pathlib import Path
import sys


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive",type=Path,default=os.environ.get("DANPUNG_CP_TEST_ARCHIVE"))
    parser.add_argument("--chain",type=Path,default=os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"))
    args=parser.parse_args()
    if not args.archive or not args.chain:
        parser.error("--archive와 --chain 또는 해당 후보 시험 환경 변수가 필요합니다")
    os.environ["DANPUNG_HISTORY_CHAIN_OUT"]=str(args.chain)
    sys.path.insert(0,str(Path(__file__).resolve().parents[2]))
    from tests.core.carplay_guest_fixture import run_guest
    for mode in ("screen-replay","cp35-fallback","arm-queue-stale","arm-queue-expiry","arm-f08-numeric"):
        run_guest(args.archive,mode)


if __name__=="__main__":
    main()
