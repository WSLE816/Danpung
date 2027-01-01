"""외부 AP 제공자(ProviderMain)의 실제 정리 메서드와 합성 KitKat API로 호스트 운영체제 FD를 검사한다.

저장소 루트에서 python -B docs/technical/examples/connection_fd_check.py 를 실행한다.
Python 3과 JDK 17 이상이 필요하다. 기기, Android SDK 또는 외부 패키지는 사용하지 않는다.
"""
import argparse
from pathlib import Path
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tools"))
from build import jdk

SOURCE = Path("src/dp-usbwifi/kr/danpung/grt/ProviderMain.java")

# 운영체제가 할당한 실제 FD를 닫는다. 모드별로 Android 내부 API의 성공·실패만 대역으로 제공한다.
IO_UTILS = """
package libcore.io;
import java.io.*;
public class IoUtils {
    public static int calls;
    public static boolean ignore;
    public static void closeQuietly(FileDescriptor fd) throws IOException {
        calls++;
        if (!ignore) new FileInputStream(fd).close();
    }
}
"""
OS_INTERFACE = """
package libcore.io;
public interface Os {
    void close(java.io.FileDescriptor fd) throws java.io.IOException;
}
"""
LIBCORE = """
package libcore.io;
import java.io.*;
public class Libcore {
    public static final Os os = new Os();
    public static class Os implements libcore.io.Os {
        public int calls;
        public boolean ignore;
        public void close(FileDescriptor fd) throws IOException {
            calls++;
            if (!ignore) new FileInputStream(fd).close();
        }
    }
}
"""
HARNESS = """
import java.io.*;
import kr.danpung.usbexisting.WirelessPolicy;
import libcore.io.*;

public class FdCheck {
    // 실제 ProviderMain.closeAccepted()와 단풍의 공용 FD 처리 코드를 함께 실행한다.
    /* PRODUCTION */

    enum Close { NORMAL, DETACH, THROW }
    static class LocalSocket {
        FileDescriptor fd;
        final Close mode;
        int closeCount;
        LocalSocket(FileDescriptor fd, Close mode) { this.fd = fd; this.mode = mode; }
        public FileDescriptor getFileDescriptor() { return fd; }
        public void close() throws IOException {
            closeCount++;
            FileDescriptor saved = fd;
            fd = null;
            if (mode == Close.NORMAL) new FileInputStream(saved).close();
            if (mode == Close.THROW) throw new IOException("modeled close failure");
        }
    }

    static void require(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    static void scenario(File file, Close mode, boolean skipFirst, boolean skipLast,
                         int firstCalls, int lastCalls, boolean remainsOpen) throws IOException {
        IoUtils.calls = 0; Libcore.os.calls = 0;
        IoUtils.ignore = skipFirst; Libcore.os.ignore = skipLast;
        try (FileInputStream owner = new FileInputStream(file)) {
            FileDescriptor fd = owner.getFD();
            require(fd.valid(), "test input FD unavailable");
            LocalSocket socket = new LocalSocket(fd, mode);
            closeAccepted(socket);
            require(socket.closeCount == 1 && socket.fd == null, "socket close order");
            require(fd.valid() == remainsOpen, "OS FD state");
            require(IoUtils.calls == firstCalls && Libcore.os.calls == lastCalls, "fallback calls");
            if (!remainsOpen) {
                WirelessPolicy.finishSocketClose(fd);
                require(IoUtils.calls == firstCalls && Libcore.os.calls == lastCalls, "double close");
            }
        }
    }
    public static void main(String[] args) throws IOException {
        File file = new File(args[0]);
        WirelessPolicy.finishSocketClose(null); closeAccepted(null);
        require(IoUtils.calls == 0 && Libcore.os.calls == 0, "null FD");
        scenario(file, Close.NORMAL, false, false, 0, 0, false);
        scenario(file, Close.DETACH, false, false, 1, 0, false);
        scenario(file, Close.THROW, false, false, 1, 0, false);
        scenario(file, Close.DETACH, true, false, 1, 1, false);
        scenario(file, Close.DETACH, true, true, 1, 1, true);
        for (int i = 0; i < 256; i++) scenario(file, Close.DETACH, false, false, 1, 0, false);
        System.out.println("정상·참조 소실·예외·대체 닫기·두 API 실패·빈 참조·이미 닫힘 확인");
        System.out.println("참조가 끊긴 디스크립터 256개 중 256개 정리 확인");
    }
}
"""


def production_section(source):
    method = "    static void closeAccepted(LocalSocket socket) {"
    if source.count(method) != 1:
        raise ValueError("ProviderMain 정리 코드 구성이 바뀌었습니다. 예제의 소스 범위를 확인하세요.")
    region = source[source.index(method):]
    end = region.index("\n    }") + len("\n    }")
    return region[:end]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT, help="검사할 공개 저장소 루트")
    args = parser.parse_args()
    product = production_section((args.repo / SOURCE).read_text(encoding="utf-8"))
    with tempfile.TemporaryDirectory(prefix="danpung-fd-") as directory:
        work = Path(directory)
        files = {
            "libcore/io/IoUtils.java": IO_UTILS,
            "libcore/io/Os.java": OS_INTERFACE,
            "libcore/io/Libcore.java": LIBCORE,
            "kr/danpung/usbexisting/WirelessPolicy.java": (
                args.repo / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"
            ).read_text(encoding="utf-8"),
            "FdCheck.java": HARNESS.replace("/* PRODUCTION */", product),
        }
        for name, text in files.items():
            target = work / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text, encoding="utf-8", newline="\n")
        sample = work / "sample"
        sample.write_bytes(b"fd-check")
        subprocess.run([jdk("javac"), "--release", "8", "-Xlint:-options", "-encoding", "UTF-8",
                        "-d", str(work), *files], cwd=work, check=True)
        result = subprocess.run([jdk("java"), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                                 "-cp", str(work), "FdCheck", str(sample)], cwd=work,
                                stdout=subprocess.PIPE, encoding="utf-8", check=True)
        print(result.stdout, end="")
    print("검사 범위: 실제 ProviderMain 정리 메서드 + JVM의 파일 FD + Android API 대역. 차량 장시간 실험은 별도입니다.")


if __name__ == "__main__":
    main()
