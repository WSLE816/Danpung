"""빌드된 DiPO 소유자 smali에서 0x11과 실제 세션 종료의 분리를 검사한다."""

import argparse
from pathlib import Path
import re
import sys
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[3]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def method_lines(source, name):
    methods = re.findall(r"^\.method (?:[\w-]+ )*" + name + r"\([^\n]+\n(.*?)^\.end method", source, re.M | re.S)
    require(len(methods) == 1, f"{name} 메서드를 하나로 결정할 수 없음")
    return [line.strip() for line in methods[0].splitlines()
            if line.strip() and not line.lstrip().startswith((".", "#"))]


def single(lines, pattern):
    hits = [i for i, line in enumerate(lines) if re.search(pattern, line)]
    require(len(hits) == 1, f"패턴 {pattern}의 예상 개수 1, 실제 {len(hits)}")
    return hits[0]


def return_gate(lines, *, automatic):
    """순정 반환값 → stopStep의 code 인자 → 계획 2 전용 분기를 같은 레지스터로 추적한다."""
    rc_at = single(lines, r"->code\(L[^;]+/CarPlayReturn;\)I$")
    call = next(i for i in range(rc_at, len(lines)) if "->stopStep(" in lines[i])
    first = int(re.search(r"\{v(\d+) \.\.", lines[call])[1])
    rc = re.fullmatch(r"move-result (\w+)", lines[rc_at + 1])[1]
    copies = {rc}
    for line in lines[rc_at + 2:call]:
        move = re.fullmatch(r"move(?:/\w+)? (\w+), (\w+)", line)
        if move and move[2] in copies:
            copies.add(move[1])
        elif write := re.match(r"(?:move|const|[ais]get)\S* (\w+)", line):
            copies.discard(write[1])
    require(f"v{first+2}" in copies, "정지 정책에 순정 반환값이 전달되지 않음")
    event = 8 if automatic else 0
    single(lines[call-5:call], rf"^const/(?:4|16) v{first+1}, 0x{event:x}$")
    plan = re.fullmatch(r"move-result (\w+)", lines[call + 1])[1]
    action = single(lines, r"->stopDipoFallback\(\)I$" if automatic else r"->stopStock\(")
    gate = next(re.fullmatch(rf"if-ne {plan}, (\w+), (:\w+)", line)
                for line in reversed(lines[call:action]) if line.startswith(f"if-ne {plan}, "))
    require(gate and lines.index(gate[2]) > action, "계획 2 이외의 경로가 정지 요청을 건너뛰지 않음")
    literals = [line for line in lines[:action] if re.match(rf"^const/\w+ {gate[1]}, ", line)]
    require(literals and literals[-1].endswith(", 0x2"), "대체 정지 계획 번호가 달라짐")
    return call, action


def phases(lines):
    """Follow the actual event argument of each phase(event, flags, profile, time) call."""
    events = []
    for i, line in enumerate(lines):
        if "->phase(IIIJ)I" not in line:
            continue
        call = re.search(r"\{v(\d+) \.\. v\d+\}", line)
        require(call, "세션 이벤트 전달 범위를 읽을 수 없음")
        event = f"v{int(call[1]) + 1}"
        write = next(op for op in reversed(lines[:i])
                     if re.match(rf"^(?:const|move|[ais]get)\S* {event}(?:,|$)", op))
        value = re.fullmatch(rf"const/(?:4|16) {event}, (0x[0-9a-f]+)", write)
        require(value, "세션 이벤트가 상수가 아님")
        events.append(int(value[1], 16))
    return events


def check(source):
    explicit = method_lines(source, "disconnect")
    automatic = method_lines(source, "abortUnsolicitedAa")
    stock = method_lines(source, "stopStock")
    deadline = method_lines(source, "stopDeadline")
    finalized = method_lines(source, "finalized")
    bridge = method_lines(source, "stopStep")
    single(bridge, r"^const/16 \w+, 0x294$")
    single(bridge, r"WirelessPolicy;->evaluate\(IIII\[IJJ\)J$")
    single(method_lines(source, "stopDipoFallback"), r"^const/16 \w+, 0x1c$")
    call, action = return_gate(explicit, automatic=False)
    for field in ("stopPeer", "stopGen", "stopBind", "stopAt"):
        single(explicit[call:action], rf"^iput-\S+ .*->{field}:")
    job = single(explicit[action:], r"->stopStep\(") + action
    single(explicit[action:job], r"->stopLiveLocked\(")
    # Work carries the specific stop receipt. Direct Handler scheduling
    # replaced the old helper that only checked the session generation.
    ctor = single(explicit[job:], r"\$Work;-><init>\([^)]*I\[I\)V$") + job
    post = single(explicit[ctor:], r"Handler;->postDelayed\(Ljava/lang/Runnable;J\)Z$") + ctor
    delayed = single(explicit[post:], r"->stopDeadline\([^)]*\[I\)V$") + post
    result = re.fullmatch(r"move-result (\w+)", explicit[job+1])[1]
    single(explicit[job:ctor], rf"^and-int/lit16 \w+, {result}, 0xff$")
    single(explicit[ctor:post], rf"^ushr-int/lit8 \w+, {result}, 0x8$")
    live = single(explicit[action:job], r"->stopLiveLocked\(") + action
    guard = single(explicit[action:live], r"->stopReceipt:\[I$") + action
    receipt = re.match(r"iget-object (\w+),", explicit[guard])[1]
    ticket = re.fullmatch(rf"if-ne (\w+), {receipt}, :\w+", explicit[guard+1])[1]
    first = int(re.search(r"\{v(\d+) \.\.", explicit[ctor])[1])
    single(explicit[job:ctor], rf"^move-object(?:/from16)? v{first+7}, {ticket}$")
    require(f", {ticket}}}" in explicit[delayed], "시한 경로에서 이전 연결의 작업을 구분하지 않음")
    accepted = re.fullmatch(r"move-result (\w+)", explicit[post+1])[1]
    resume = re.fullmatch(rf"if-nez {accepted}, (:\w+)", explicit[post+2])[1]
    require(explicit.index(resume) > delayed, "예약 성공 후 시한 처리 중복")
    single(explicit[post:delayed], r"^const/16 \w+, 0xd$")
    send = single(stock, r"->stopDipoFallback\(\)I$")
    single(stock[:send], r"->stopAuthorized\(")
    result = re.fullmatch(r"move-result (\w+)", stock[send+1])
    branch = single(stock, rf"^if-nez {result[1]}, :\w+$")
    failure = stock.index(stock[branch].split()[-1])
    single(stock[branch:failure], r"^return \w+$")
    retire = method_lines(source, "retireStop")
    single(stock[failure:], r"->retireStop\(\[I")
    single(deadline, r"->retireStop\(\[I")
    clear = single(retire, r"->stopClearLocked\(\)V$")
    for proof in ("->stopReceipt:[I", "->stopPeer:", "->validLocked(J)Z"):
        require(any(proof in line for line in retire[:clear]), "정지 해제 근거 누락 " + proof)
    require(phases(retire[:clear]) == [33], "정지 취소 이외의 수명 전환")
    call, action = return_gate(automatic, automatic=True)
    single(automatic[:call], r"->sUsb:Z$")
    single(automatic[:call], r"->bits\(ZZZZZZ\)I$")
    checks = [i for i, line in enumerate(automatic[:call]) if "->has(I)Z" in line]
    require(len(checks) == 2, "유선·종료 여부 확인 누락")
    for idx, mask in zip(checks, (4, 8)):
        register = re.search(r"\{p0, (\w+)\}", automatic[idx])[1]
        require(re.fullmatch(rf"const/(?:4|16) {register}, 0x{mask:x}", automatic[idx-1]),
                f"유선·종료 확인 비트 {mask} 누락")
    single(automatic[call:action], r"->aaAbortAllowed\(")
    for body in (explicit, automatic, stock, deadline, retire):
        require(all(event == 33 for event in phases(body)), "정지 요청 중 임의 세션 전환")
        require(not any("->finalized(" in line or "->releaseLocked(" in line or
                        (line.startswith("iput-") and "->link:" in line)
                        for line in body), "정지 요청 또는 시한 경로에서 종료를 합성함")
    release = single(finalized, r"->releaseLocked\(")
    single(finalized[release:], r"->deliverEnd\(")
    phase = method_lines(source, "phase")
    single(phase, r"^const/16 \w+, 0x42$")
    single(phase, r"->link:\[I$")
    single(phase, r"WirelessPolicy;->evaluate\(IIII\[IJJ\)J$")
    require(phases(method_lines(source, "requestStopLocked")) == [32], "정지 요청 경로 없음")
    require(phases(method_lines(source, "releaseLocked")) == [40, 27], "실제 종료 이벤트 전달 누락")
    deliver = method_lines(source, "deliverEnd")
    clear = single(deliver, r"->stopClearLocked\(")
    require(any("->stopReceipt:" in line for line in deliver[:clear]), "이전 종료 요청을 구분하지 않음")
    print("생성 DEX에서 명시적 요청과 자동 접속 거절의 정지 분기, 실제 종료 이벤트를 구분했습니다.")


def exercise(repo):
    """반환값 판정과 지연값은 Java 상수 대신 해당 체크아웃의 Rust JNI에 입력한다."""
    with tempfile.TemporaryDirectory() as name:
        tmp = Path(name)
        witness = tmp / "StopProbe.java"
        witness.write_text("""
import kr.danpung.usbexisting.WirelessPolicy;
public final class StopProbe {
    public static void main(String[] args) {
        for (int rc=-1; rc<=255; ++rc) {
            int[] r = new int[3];
            long exp = WirelessPolicy.evaluate(660,0,rc,7,r,9,9);
            long auto = WirelessPolicy.evaluate(660,8,rc,1,new int[3],9,0);
            if (exp != (rc==17 ? 2 : rc==15 ? 1 : 0) || auto != (rc==17 ? 2 : rc==0 ? 1 : 0))
                throw new AssertionError(rc);
            if (rc==17 && (WirelessPolicy.evaluate(660,5,0,0,r,9,9) != (3000<<8|13)
                    || WirelessPolicy.evaluate(660,5,1,0,r,9,9)!=0))
                throw new AssertionError("deadline");
        }
        // Both transports, with and without a posted end or a live service.
        for (int state=0; state<2048; state++) {
            int[] link = {-1,-1,-1,-1,0,0,0,0,0,0,0,0,state,0,0,0,0};
            if (WirelessPolicy.evaluate(66,32,0,0,link,0,0)!=1 || link[12]!=(state|128))
                throw new AssertionError("request "+state);
            if (WirelessPolicy.evaluate(66,33,0,0,link,0,0)!=1 || link[12]!=(state&~128))
                throw new AssertionError("cancel "+state);
            if (WirelessPolicy.evaluate(66,27,0,0,link,0,0)<0 || (link[12]&31)!=8)
                throw new AssertionError("final "+state);
        }
        if (WirelessPolicy.evaluate(660,0,17,7,new int[3],9,8)!=0
                || WirelessPolicy.evaluate(660,8,17,3,new int[3],9,0)!=0)
            throw new AssertionError("owner");
    }
}
""", encoding="utf-8")
        compile_java([repo / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", witness], tmp)
        ensure_wireless_host()
        subprocess.run([jdk("java"), "-Xcheck:jni", "-cp", tmp, "StopProbe"], check=True)
    print("Rust JNI에서 두 경로의 반환 코드 257종과 대체 정지 0x11, 3초 시한, 이전 연결 거절을 확인했습니다.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT, help="검사할 단풍 소스 루트")
    args = parser.parse_args()
    args.repo = args.repo.resolve()
    sys.path.insert(0, str(args.repo))
    from tools.build import built_smali_dir, compile_java, ensure_wireless_host, jdk
    try:
        owner = built_smali_dir("kr-projection-owner", args.repo) / "com/ev6/cpwl/DanpungProjectionOwner.smali"
        check(owner.read_text(encoding="utf-8"))
        exercise(args.repo)
    except (OSError, ValueError, StopIteration, IndexError, TypeError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"검사 실패: {error}\n")
