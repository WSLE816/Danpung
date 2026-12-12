"""빌드된 DiPO 소유자 smali에서 0x11과 실제 세션 종료의 분리를 검사한다."""

import argparse
from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))
from tools.build import built_smali_dir


def require(condition, message):
    if not condition:
        raise ValueError(message)


def method_lines(source, name):
    methods = re.findall(r"^\.method (?:\w+ )*" + name + r"\([^\n]+\n(.*?)^\.end method", source, re.M | re.S)
    require(len(methods) == 1, f"{name} 메서드를 하나로 결정할 수 없음")
    return [line.strip() for line in methods[0].splitlines()
            if line.strip() and not line.lstrip().startswith((".", "#"))]


def single(lines, pattern):
    hits = [i for i, line in enumerate(lines) if re.search(pattern, line)]
    require(len(hits) == 1, f"패턴 {pattern}의 예상 개수 1, 실제 {len(hits)}")
    return hits[0]


def return_gate(lines):
    """동일한 네이티브 반환값 레지스터와 0x11을 비교하는 분기의 두 경로를 찾는다."""
    rc_at = single(lines, r"->code\(L[^;]+/CarPlayReturn;\)I$")
    rc = re.fullmatch(r"move-result (\w+)", lines[rc_at + 1])
    compare_at = single(lines, r"^const/16 \w+, 0x11$")
    literal = lines[compare_at].split()[1].strip(",")
    gate = re.fullmatch(r"if-ne (\w+), (\w+), (:\w+)", lines[compare_at + 1])
    require(rc and gate and rc_at < compare_at and {gate[1], gate[2]} == {rc[1], literal},
            "네이티브 결과와 0x11의 비교를 확인할 수 없음")
    return compare_at + 2, lines.index(gate[3])


def check(source):
    explicit = method_lines(source, "disconnect")
    automatic = method_lines(source, "abortUnsolicitedAa")
    finalized = method_lines(source, "finalized")
    deadline = method_lines(source, "stopDeadline")
    send = r"->stopDipoFallback\(\)I$"

    yes, other = return_gate(explicit)
    fallback = single(explicit, send)
    require(yes < other < fallback, "명시적 요청의 0x11 선택 구간이 달라짐")
    single(explicit[yes:other], r"^iput-object .*->stopPeer:")
    single(explicit[yes:other], r"^iput-wide .*->stopGen:J$")
    guard = re.fullmatch(r"if-eqz (\w+), (:\w+)", explicit[fallback - 1])
    require(guard and explicit.index(guard[2]) > fallback, "정지 요청 선택 플래그가 없음")
    single(explicit[yes:other], rf"^const/4 {guard[1]}, 0x1$")
    require(f"const/4 {guard[1]}, 0x0" in explicit[other:fallback], "다른 결과의 기본 경로가 달라짐")
    print("명시적 종료: 네이티브 결과가 0x11이면 대상과 세대를 기록하고 대체 정지 요청을 선택")

    result = re.fullmatch(r"move-result (\w+)", explicit[fallback + 1])
    require(result, "대체 정지 요청의 결과가 없음")
    tail = explicit[fallback:explicit.index(guard[2])]
    decision = single(tail, rf"^if-nez {result[1]}, :\w+$")
    failed_at = tail.index(tail[decision].split()[-1])
    require(failed_at > decision, "대체 정지 요청 실패 분기 위치가 달라짐")
    delay_at = single(tail[decision + 1:failed_at], r"->postDelayed\(") + decision + 1
    args = re.search(r"\{\w+, (\w+), \w+, (\w+), \w+\}", tail[delay_at])
    require(args and f"const/16 {args[1]}, 0xd" in explicit[other:fallback]
            and f"const-wide/16 {args[2]}, 0xbb8" in explicit[other:fallback], "시한 작업 번호 또는 3000 ms가 달라짐")
    single(tail[failed_at:], r"->stopClearLocked\(\)V$")
    print("대체 정지 결과: 0이면 시한 작업 13을 3000 ms 뒤에 예약, 실패 분기에는 대기 해제가 존재")

    yes, other = return_gate(automatic)
    auto_stop = single(automatic, send)
    require(yes < auto_stop < other, "자동 접속 차단 경로가 0x11 이외의 결과에도 진행될 수 있음")
    for field in ("sUsb", "nativeWired", "nativeFinalized"):
        require(any(f"->{field}:Z" in line for line in automatic[yes:auto_stop]), f"자동 접속 경로에 {field} 검사 없음")
    print("요청 없는 무선 접속: 0x11 이외의 결과는 대체 정지 호출을 건너뜀")

    require(any("->stopClearLocked()V" in line for line in deadline), "시한 경과 후 대기 해제 없음")
    for body in (explicit, automatic, deadline):
        require(not any("->finalized(" in line or (line.startswith("iput-") and "->nativeFinalized:" in line)
                        for line in body), "정지 요청 또는 시한 경로에서 실제 종료 처리를 발견함")
    final_state = single(finalized, r"^iput-boolean .*->nativeFinalized:Z$")
    clear = single(finalized, r"->stopClearLocked\(\)V$")
    require(final_state < clear, "실제 종료 기록과 대기 해제 순서가 달라짐")
    print("실제 종료: 요청·시한 분기에 종료 통지를 합성하는 코드가 없고 finalized 경로에서 상태 기록 후 대기를 해제")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT, help="검사할 단풍 소스 루트")
    args = parser.parse_args()
    try:
        owner = built_smali_dir("kr-projection-owner", args.repo) / "com/ev6/cpwl/DanpungProjectionOwner.smali"
        check(owner.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        parser.exit(1, f"검사 실패: {error}\n")
