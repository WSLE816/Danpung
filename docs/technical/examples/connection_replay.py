"""공개 Rust·Java 소스로 휴대전화 선택·종료 경쟁 조건을 재생한다. Python 3.10 이상, Cargo와 JDK가 필요하다."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import SRC, compile_java, ensure_wireless_host, jdk

# 0.9.7-r5: 방금 페어링한 iPhone(BONDING -> BONDED)의 무선 CarPlay가 status 3에 이르면 PhoneProjection이 다른 휴대전화의
# 활성 무선 AA를 명시 탭(aaFirst)과 같은 disconnectPP로 1회 종료한다. 순수 판정(SwitchCore.freshTakeover)과
# HolderTable 요청 창을 네 장면으로, status 3이 본딩 방송보다 먼저 도착하는 수신 순서 역전(SwitchCore.parkEarlyCp·freshLateBond)을
# 다섯째 장면으로 재생한다.
FRESH_BOND_REPLAY = """package kr.danpung.usbexisting;
public final class FreshBondReplay {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }
    static final String IPHONE = "AA:BB:CC:DD:EE:01", AA_PHONE = "AA:BB:CC:DD:EE:02", EARBUDS = "AA:BB:CC:DD:EE:03";
    static SwitchCore.Peer cp(String a) { return new SwitchCore.Peer(a, "", 1, 1, 0); }
    static SwitchCore.Peer aa(String a) { return new SwitchCore.Peer(a, "", 2, 1, 0); }
    public static void main(String[] args) {
        long bondAt = 1000L, now = bondAt + 15000L;
        SwitchCore.Peer live = aa(AA_PHONE);
        // 1) AA 미활성 + 신규 iPhone: 끝낼 AA가 없으므로 CarPlay만 진행한다.
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, false, null, 1, 1, 0) == 4, "1 no aa");
        // 2) AA 활성 + 신규 iPhone status 3: AA 1회 종료(같은 epoch 재보고는 OTHER_END_MS 안에서 다시 묻지 않음).
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, false, live, 0, 3, 6) == 0, "2 end aa");
        HolderTable h = new HolderTable();
        h.report(live, 3, bondAt);
        HolderTable.Entry e = h.get(2);
        check(h.mayAsk(2, e.epoch, now), "2 first ask");
        h.asked(2, e.epoch, now);
        check(!h.mayAsk(2, e.epoch, now + 500L), "2 status 3 re-report does not end aa twice");
        check(SwitchCore.freshTakeover(cp(IPHONE), 2, IPHONE, bondAt, now, false, live, 0, 3, 6) == 1, "2 waits for status 3");
        // 3) AA 활성 + 기존 페어링 iPhone(신규 본딩 없음·90 s 경과·다른 기기 본딩): AA 유지.
        check(SwitchCore.freshArmSpent(0, 0) && SwitchCore.freshArmSpent(4, 1) && SwitchCore.freshArmSpent(4, 7)
                && !SwitchCore.freshArmSpent(4, 3) && !SwitchCore.freshArmSpent(4, 11)
                && !SwitchCore.freshArmSpent(1, 0) && !SwitchCore.freshArmSpent(2, 0),
                "1 first status 3 with no AA spends the arm: a later AA is never ended by a re-report");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, null, -1L, now, false, live, 0, 3, 6) == 2, "3 no bond");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, bondAt + SwitchCore.FRESH_BOND_MS + 1L, false,
                live, 0, 3, 6) == 2, "3 expired");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, true, live, 0, 3, 6) == 3,
                "3 a user selection owns the handover");
        // 4) AA 활성 + 비-CP 신규 BT 기기(이어폰·Android): CarPlay status 3이 없거나 다른 휴대전화의 것이므로 AA 유지.
        check(SwitchCore.freshTakeover(aa(EARBUDS), 3, EARBUDS, bondAt, now, false, live, 0, 3, 6) == 1, "4 aa status");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, EARBUDS, bondAt, now, false, live, 0, 3, 6) == 2, "4 other bond");
        // 검증되지 않은 AA 보유자(why/holders/GPM)나 같은 휴대전화는 끝내지 않는다.
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, false, live, 6, 3, 6) == 4, "live why");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, false, live, 0, 1, 6) == 4, "holders");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, false, live, 0, 3, 5) == 4, "gpm");
        check(SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, bondAt, now, false, aa(IPHONE), 0, 3, 6) == 5, "same");
        // 5) 수신 순서 역전: DiPO status 3이 PhoneProjection의 BONDING -> BONDED 방송보다 먼저 오면 status 3을 보류하고,
        //    FRESH_ORDER_MS 안에 같은 주소의 신규 본딩이 도착한 쪽(늦은 쪽)이 같은 1회 판정을 실행한다.
        long statusAt = 5000L;
        check(SwitchCore.parkEarlyCp(cp(IPHONE), 3, null) && SwitchCore.parkEarlyCp(cp(IPHONE), 3, EARBUDS),
                "5 status 3 without its own bond is parked");
        check(!SwitchCore.parkEarlyCp(cp(IPHONE), 3, IPHONE) && !SwitchCore.parkEarlyCp(cp(IPHONE), 2, null)
                && !SwitchCore.parkEarlyCp(aa(AA_PHONE), 3, null), "5 bonded-first, non-3 and AA statuses are not parked");
        check(SwitchCore.freshLateBond(cp(IPHONE), statusAt, IPHONE, statusAt + 300L)
                && SwitchCore.freshTakeover(cp(IPHONE), 3, IPHONE, statusAt + 300L, statusAt + 300L, false, live, 0, 3, 6) == 0,
                "5 late bond of the parked iPhone ends AA once");
        check(!SwitchCore.freshLateBond(cp(IPHONE), statusAt, EARBUDS, statusAt + 300L), "5 another device's bond");
        check(!SwitchCore.freshLateBond(cp(IPHONE), statusAt, IPHONE, statusAt + SwitchCore.FRESH_ORDER_MS + 1L),
                "5 an old status of an already paired phone");
        check(SwitchCore.freshLateBond(cp(IPHONE), statusAt, IPHONE, statusAt - 5L),
                "5 simultaneous arrival: a bond stamped just before the parked status still matches");
        System.out.println("fresh bond takeover: 5 scenarios, " + checks + " checks");
    }
}
"""


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-jar", type=Path, help="실제 PhoneProjection 어댑터까지 컴파일할 Android API 18 android.jar")
    args = parser.parse_args(argv)
    android = args.android_jar.resolve() if args.android_jar else None
    if android and not android.is_file():
        parser.error("지정한 android.jar 파일을 찾을 수 없습니다.")

    ensure_wireless_host()
    source = SRC / "kr-usbwifi-existing/kr/danpung/usbexisting"
    examples = HERE / "connection"
    files = [examples / "ConnectionReplay.java"]
    mains = ["ConnectionReplay"]
    if android:
        files.extend(sorted(source.glob("*.java")))
        files.extend([examples / "Message.java", examples / "BarrierReplay.java",
                      SRC.parent / "tests/wifi/android/SwitchFixture.java"])
        mains.append("BarrierReplay")
    else:
        files.extend([source / "WirelessPolicy.java", source / "SwitchCore.java", source / "HolderTable.java"])
    mains.append("FreshBondReplay")
    with tempfile.TemporaryDirectory() as temp:
        fresh = Path(temp) / "FreshBondReplay.java"
        fresh.write_text(FRESH_BOND_REPLAY, encoding="utf-8", newline="\n")
        files.append(fresh)
        classes = Path(temp) / "classes"
        compile_java(files, classes, [android] if android else None)
        classpath = os.pathsep.join(map(str, [classes, android] if android else [classes]))
        for name in mains:
            result = subprocess.run([jdk("java"), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                                     "-cp", classpath, "kr.danpung.usbexisting." + name],
                                    stdout=subprocess.PIPE, encoding="utf-8", check=True)
            print(result.stdout, end="")


if __name__ == "__main__":
    main()
