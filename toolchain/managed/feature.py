"""관리 코드 빌더에 기능별 단풍 Java 소스 목록을 전달한다."""
import argparse
from pathlib import Path
import subprocess
import sys


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SOURCES = {
    "lanes": ("src/kr-lanes/*.java",),
    "carplay": ("src/kr-projection-owner/*.java", "src/kr-cpclimate/java/**/*.java", "src/kr-cptheme/java/**/*.java"),
    "peer-removal": ("src/kr-projection-delete/*.java",),
    "wifi-client": ("src/kr-usbwifi-existing/kr/**/*.java",),
}


def main():
    parser = argparse.ArgumentParser(description=__doc__, usage="%(prog)s 기능 [--list] [-- 관리코드_빌드_옵션...]")
    parser.add_argument("feature", choices=sorted(SOURCES))
    parser.add_argument("--list", action="store_true", help="선택한 기능의 소스 경로를 출력한다")
    split = sys.argv.index("--") if "--" in sys.argv else len(sys.argv)
    args = parser.parse_args(sys.argv[1:split])
    files = [path for pattern in SOURCES[args.feature] for path in sorted(ROOT.glob(pattern))]
    if not files:
        parser.error("기능의 소스 파일이 없습니다")
    if args.list:
        for path in files:
            print(path.relative_to(ROOT).as_posix())
        return 0
    command = [sys.executable, str(HERE / "build.py")]
    for path in files:
        command.extend(["--java-source", str(path)])
    return subprocess.run(command + sys.argv[split + 1:]).returncode


if __name__ == "__main__":
    raise SystemExit(main())
