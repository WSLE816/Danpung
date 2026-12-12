"""호스트에서 비공개 빌드 입력을 찾는다. 보관소 이름과 경로는 배포 입력에 포함하지 않는다."""
import os
from pathlib import Path


def _repo_parents():
    root = Path(__file__).resolve().parents[1]
    yield root.parent
    dot_git = root / ".git"
    if dot_git.is_file():
        try:
            raw = dot_git.read_text(encoding="utf-8").strip().removeprefix("gitdir: ").strip()
            if os.name != "nt" and len(raw) > 1 and raw[1] == ":":
                raw = "/mnt/" + raw[0].lower() + "/" + raw[2:].replace("\\", "/").lstrip("/")
            git_dir = (root / raw).resolve()
            commondir = git_dir / "commondir"
            common = (git_dir / commondir.read_text(encoding="utf-8").strip()).resolve() if commondir.is_file() else git_dir.parents[1]
            if common.parents[1] != root.parent:
                yield common.parents[1]
        except OSError:
            pass


def find_private_vault(parent=None, *, test=False):
    """명시한 경로를 우선 사용하고, 형식이 일치하는 동반 디렉터리가 하나면 사용한다."""
    configured = (os.getenv("DANPUNG_TEST_VAULT") if test else None) or os.getenv("DANPUNG_PRIVATE")
    if configured:
        return Path(configured).expanduser()
    parents = (Path(parent),) if parent is not None else tuple(_repo_parents())
    for candidate_parent in parents:
        if not candidate_parent.is_dir():
            continue
        matches = {entry.resolve() for entry in candidate_parent.iterdir()
                   if (entry / "stock/hyundai").is_dir() and (entry / "withheld").is_dir()}
        if len(matches) > 1:
            raise ValueError("동반 보관소가 여러 개입니다. DANPUNG_PRIVATE로 하나를 지정하세요.")
        if matches:
            return next(iter(matches))
    return None


def native_plans_dir():
    configured = os.getenv("DANPUNG_NATIVE_PLANS")
    if configured:
        return Path(configured)
    local = Path(__file__).resolve().parents[1] / "build/native-source-plans"
    if (local / "aa-receiver/source_plan.json").is_file():
        return local
    vault = find_private_vault()
    if vault is None:
        raise FileNotFoundError("네이티브 입력 경로를 DANPUNG_NATIVE_PLANS 또는 DANPUNG_PRIVATE로 지정하세요.")
    return vault / "withheld/096r1-native-source-plans"
