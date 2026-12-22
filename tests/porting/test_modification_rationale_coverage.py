#!/usr/bin/env python3
"""Enforce 100% 1-to-1 engineering rationale coverage in docs/technical/modifications/.

Standard-library unittest gate verifying that every stock reference fingerprint,
LivePatch slot, native ELF stage & patch site, managed/USB-Wi-Fi/Bluetooth smali
hook, .smali.inc fragment, top-level standalone .smali class, permission XML slot
& MD5, persistent system property, DEPENDS conflict entry, generated descriptor/
integrity file, packaging/files.json entry, safemode kit file, and src/* module
is explicitly documented inside backtick spans in the 3 rationale ledgers
(excluding index README.md), and that all ledger markdown files maintain LF-only
UTF-8 (no BOM) hygiene, valid relative links, valid #heading anchors, and zero
#L... line anchors on Markdown targets.
"""

from __future__ import annotations

from collections import Counter
import hashlib
import json
import re
import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import unquote

ROOT = Path(__file__).resolve().parents[2]
TOOLS_DIR = ROOT / "tools"
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import package_format as fmt  # noqa: E402

MODS_DIR = ROOT / "docs" / "technical" / "modifications"
PROFILE_DIR = ROOT / "profiles" / "hyundai" / "neev" / "kor" / "260902"
AX1_PROFILE_PATH = ROOT / "profiles" / "hyundai" / "ax1" / "kor" / "260902" / "profile.json"
COMPACT_GPM_IDS = frozenset({
    "lanes.gpm-aa-side-res1080",
    "lanes.gpm-aa-compact-surface",
    "lanes.gpm-aa-compact-fallback",
    "lanes.gpm-aa-compact-touch-reg",
    "lanes.gpm-aa-compact-vcfg",
    "lanes.gpm-aa-compact-touch-scale",
})
COMPACT_GPM_FRAGMENTS = frozenset({
    "gpm-aa-side-res1080.smali.inc",
    "gpm-aa-compact-surface.smali.inc",
    "gpm-aa-compact-fallback.smali.inc",
    "gpm-aa-compact-touch-reg.smali.inc",
    "gpm-aa-compact-vcfg.smali.inc",
    "gpm-aa-compact-touch-scale.smali.inc",
})

RATIONALE_LEDGER_FILES = (
    "gpm-and-dipo-hooks.md",
    "navi-iap2-pp-bt-hooks.md",
    "native-config-and-runtime.md",
)
EXPECTED_LEDGER_FILES = ("README.md",) + RATIONALE_LEDGER_FILES

EXPECTED_FILE_SLOTS = tuple(f"[file.{i}]" for i in range(1, 10))
AA_CLINIT_HOOKS = {f"lanes.gpm-aa-clinit-{kind}": f"gpm-aa-clinit-{kind}.smali.inc"
                   for kind in ("gal", "usb", "wifi")}
EXPECTED_PROPS = (
    "persist.ium.support",
    "persist.sys.iap2.wifi",
    "persist.iap2.iden.wireless",
    "persist.wifi.state",
)
STANDALONE_SMALI = "src/kr-pr95/LeafiaRgRestart.smali"
EXPECTED_GENERATED_MEMBERS = (
    "NEMESIS.data",
    "bin/DCore",
    "files/lib/<build8>/libDLanes.so",
    "files/lib/<build8>/libDCarPlay.so",
    "files/lib/<build8>/libDAA.so",
    "files/lib/<build8>/libDWireless.so",
    "dp-manager/livepatch-targets.txt",
    "files/lp/manifest-dex.txt",
    "files/lp/manifest-native.txt",
)
EXPECTED_SAFEMODE_FILES = (
    "packaging/safemode/NEMESIS.sh",
    "packaging/safemode/NEMESIS.data",
    "packaging/safemode/NEMESIS.emergency",
    "packaging/safemode/README_KO.txt",
)
EXPECTED_STOCK_EXTRACT_FILES = (
    "packaging/stock-extract/NEMESIS.sh",
    "packaging/stock-extract/NEMESIS.data",
    "packaging/stock-extract/DANPUNG-STOCK-EXTRACT",
    "packaging/stock-extract/README_KO.txt",
)

_FENCE_RE = re.compile(r"```.*?```", re.DOTALL)
_INLINE_CODE_RE = re.compile(r"`[^`\n]+`")
_BACKTICK_SPAN_RE = re.compile(r"`([^`\n]+)`")
_LINK_RE = re.compile(r"!?\[[^\]]*\]\(([^)]+)\)")
_HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)\s*#*\s*$", re.MULTILINE)
_MD_LINE_ANCHOR_RE = re.compile(r"^L\d+(?:-L?\d+)?$")
_MD_LINK_INLINE_RE = re.compile(r"\[([^\]]+)\]\([^)]+\)")


def _load_json(path: Path) -> object:
    return json.loads(path.read_text(encoding="utf-8"))


def _canonical_hash(value: object) -> str:
    encoded = json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def _read_rationale_backtick_spans() -> list[str]:
    spans: list[str] = []
    for name in RATIONALE_LEDGER_FILES:
        path = MODS_DIR / name
        if not path.is_file():
            continue
        text = _FENCE_RE.sub("", path.read_text(encoding="utf-8"))
        spans.extend(_BACKTICK_SPAN_RE.findall(text))
    return spans


def _gfm_slug(heading: str) -> str:
    text = _MD_LINK_INLINE_RE.sub(r"\1", heading)
    text = text.replace("`", "").replace("**", "").replace("*", "")
    text = text.strip().lower()
    text = re.sub(r"[^\w\s-]", "", text)
    return text.replace(" ", "-")


def _heading_slugs(md_path: Path) -> set[str]:
    text = _FENCE_RE.sub("", md_path.read_text(encoding="utf-8"))
    counts: dict[str, int] = {}
    slugs: set[str] = set()
    for match in _HEADING_RE.finditer(text):
        base = _gfm_slug(match.group(2))
        if not base:
            continue
        seen = counts.get(base, 0)
        counts[base] = seen + 1
        slugs.add(base if seen == 0 else f"{base}-{seen}")
    return slugs


class ModificationRationaleCoverageTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.backtick_spans = _read_rationale_backtick_spans()
        cls.backtick_exact = set(cls.backtick_spans)
        cls._slug_cache: dict[Path, set[str]] = {}
        native_doc = MODS_DIR / "native-config-and-runtime.md"
        first_line = native_doc.read_text(encoding="utf-8").splitlines()[0] if native_doc.is_file() else ""
        cls.is_094r1_ledger = "0.9.4-r1" in first_line

    def _has_backtick_token(self, token: str) -> bool:
        if token in self.backtick_exact:
            return True
        pattern = re.compile(
            r"(?<![A-Za-z0-9_/-])" + re.escape(token) + r"(?![A-Za-z0-9_-]|\.[A-Za-z0-9_-])"
        )
        return any(pattern.search(span) for span in self.backtick_spans)

    def _assert_all_present(self, items: list[str], label: str) -> None:
        missing = sorted({item for item in items if not self._has_backtick_token(item)})
        self.assertEqual(
            missing,
            [],
            f"Missing {len(missing)} {label} backtick-delimited entries in rationale ledgers "
            f"{RATIONALE_LEDGER_FILES}: {missing}",
        )

    def _slugs_for(self, md_path: Path) -> set[str]:
        if md_path not in self._slug_cache:
            self._slug_cache[md_path] = _heading_slugs(md_path)
        return self._slug_cache[md_path]

    def test_profile_stock_and_patches_covered(self) -> None:
        profile = _load_json(PROFILE_DIR / "profile.json")
        assert isinstance(profile, dict)

        stock_keys = list(profile["stock"].keys())
        self.assertEqual(len(stock_keys), 22)
        self._assert_all_present(stock_keys, "profile.json stock")

        patches = profile["patches"]
        self.assertEqual(len(patches), 13)
        patch_keys = [p["key"] for p in patches]
        patch_targets = [p["target"] for p in patches]
        patch_slots = [f"[patch.{p['index']}]" for p in patches]
        self._assert_all_present(patch_keys, "profile.json patches[].key")
        self._assert_all_present(patch_targets, "profile.json patches[].target")
        self._assert_all_present(patch_slots, "profile.json [patch.N]")

    def test_native_interfaces_stages_and_sites_covered(self) -> None:
        native_dir = PROFILE_DIR / "native-interfaces"
        json_files = sorted(native_dir.glob("*.json"))
        self.assertEqual(len(json_files), 4)

        stage_ids: list[str] = []
        site_ids: list[str] = []
        site_offsets: list[str] = []
        for jf in json_files:
            data = _load_json(jf)
            assert isinstance(data, dict)
            stage_ids.extend(s["id"] for s in data.get("stages", []))
            sites = data.get("sites", [])
            if jf.name == "libCarPlayAudio.so.json":
                upstream = [s for s in sites if s["stage"] == "upstream.carplay_audio_formats"]
                self.assertEqual(len(upstream), 7)
                self.assertEqual(sum(s["changed_bytes"] for s in upstream), 178)
                new = [s for s in sites if s["id"] == "cpa.nav.compatibility"]
                self.assertEqual([(s["len"],s["changed_bytes"]) for s in new], [(320,290)])
            for site in sites:
                site_ids.append(site["id"])
                site_offsets.append(site["file_off"])

        self.assertIn("danpung.cp_climate_layout_095r1", stage_ids)
        self.assertIn("danpung.cp_seat_fan_level_095r4", stage_ids)
        self.assertEqual(stage_ids.count("danpung.cp_nav_audio_095r5"), 2)
        self.assertEqual(stage_ids.count("danpung.cp_nav_audio_auto_095r5"), 2)
        self.assertEqual(stage_ids.count("danpung.cp_screen_link_095r5"), 1)
        self.assertEqual(stage_ids.count("danpung.cp_appearance_096r0"), 1)
        self.assertEqual(stage_ids.count("danpung.cp_nav_pcm_096r0"), 1)
        self.assertEqual(stage_ids.count("danpung.cp_display_delivery"), 1)
        self.assertEqual(stage_ids.count("danpung.cp_nav_pcm_supply"), 1)
        self.assertEqual(stage_ids.count("danpung.cp_carplay_micro_abi_v2"), 1)
        self.assertEqual(stage_ids.count("danpung.iap2_micro_abi_v2"), 1)
        self.assertEqual(len(stage_ids), 30)
        self.assertEqual(len(site_ids), 69)
        self._assert_all_present(stage_ids, "native-interfaces stage ID")
        self._assert_all_present(site_ids, "native-interfaces site ID")
        self._assert_all_present(site_offsets, "native-interfaces site file_off")

    def test_packaging_files_src_modules_file_slots_props_depends_and_safemode_covered(self) -> None:
        pkg_files = _load_json(ROOT / "packaging" / "files.json")
        assert isinstance(pkg_files, dict)
        pkg_keys = list(pkg_files.keys())
        self.assertEqual(len(pkg_keys), 23)
        self.assertEqual(pkg_files["dp-manager/DClimateBinder.jar"],
                         "packaging/runtime/dp-manager/DClimateBinder.jar")
        self.assertEqual(pkg_files["dp-manager/DTbtBinder.jar"],
                         "packaging/runtime/dp-manager/DTbtBinder.jar")
        self.assertNotIn("dp-usbwifi/danpung-netlink-ap", pkg_keys)
        self.assertIn("dp-manager/native-health.sh", pkg_keys)
        self.assertIn("dp-manager/climate.sh", pkg_keys)
        self._assert_all_present(pkg_keys, "packaging/files.json key")

        src_dirs = sorted(p.name for p in (ROOT / "src").iterdir() if p.is_dir())
        self.assertEqual(len(src_dirs), 19)
        self.assertIn("dp-climate-binder", src_dirs)
        self.assertIn("dp-tbt-binder", src_dirs)
        self._assert_all_present(src_dirs, "src/* directory")

        self._assert_all_present(list(EXPECTED_FILE_SLOTS), "LivePatch [file.N] slot")
        perm_md5s = [expected for _, _, expected in fmt.PERMISSION_SPECS]
        self.assertEqual(len(perm_md5s), 4)
        self._assert_all_present(perm_md5s, "PERMISSION_SPECS MD5")

        self._assert_all_present(list(EXPECTED_PROPS), "LivePatch [prop.N] property")

        depends = list(fmt.DEPENDS)
        self.assertEqual(len(depends), 21)
        self.assertEqual(depends[0], "usb-handler@>=1.17.2")
        if self.is_094r1_ledger:
            self._assert_all_present(depends, "package_format.DEPENDS entry")
        else:
            self._assert_all_present(depends[1:], "package_format.DEPENDS !conflict entry")
            self.assertTrue(
                self._has_backtick_token("usb-handler@>=1.17.2")
                or self._has_backtick_token("usb-handler@>=1.17.1"),
                "Missing usb-handler dependency entry in rationale ledgers",
            )

        self._assert_all_present(list(EXPECTED_GENERATED_MEMBERS), "generated package member")
        self._assert_all_present(["DANPUNG_LP_MANIFEST_V2", "farmed_file_bindings"], "runtime contract")

        safemode_files = sorted(
            p.relative_to(ROOT).as_posix()
            for p in (ROOT / "packaging" / "safemode").iterdir()
            if p.is_file()
        )
        self.assertEqual(safemode_files, sorted(EXPECTED_SAFEMODE_FILES))
        self._assert_all_present(safemode_files, "packaging/safemode/* file")

        stock_extract_files = sorted(
            p.relative_to(ROOT).as_posix()
            for p in (ROOT / "packaging" / "stock-extract").iterdir()
            if p.is_file()
        )
        self.assertEqual(stock_extract_files, sorted(EXPECTED_STOCK_EXTRACT_FILES))
        self._assert_all_present(stock_extract_files, "packaging/stock-extract/* file")

        base_deltas = sorted(
            "base-deltas/" + p.name
            for p in (PROFILE_DIR / "base-deltas").glob("*.lpd")
        )
        self.assertEqual(len(base_deltas), 6)
        self._assert_all_present(base_deltas, "profile base-deltas/*.lpd")

        chain_specs = sorted(
            "chain-specs/" + p.name
            for p in (PROFILE_DIR / "chain-specs").glob("*.json")
        )
        self.assertEqual(len(chain_specs), 3)
        self._assert_all_present(chain_specs, "profile chain-specs/*.json")

    def test_managed_methods_covered(self) -> None:
        mm = _load_json(PROFILE_DIR / "managed-methods.json")
        assert isinstance(mm, dict)

        ids: list[str] = []
        fragments: list[str] = []
        for entries in mm.values():
            for entry in entries:
                ids.append(entry["id"])
                fragments.append(Path(entry["fragment"]).name)

        # Pin the original comparison after removing sendLanes and updating the
        # Casper surface method. The three newer clinit hooks are checked below.
        prior = {app: [e for e in entries if e["id"] not in AA_CLINIT_HOOKS]
                 for app, entries in mm.items()}
        self.assertEqual(_canonical_hash(prior),
                         "4c06a454bb63ea92b3cab5bbb96cab3645b273538708ddf46f3bc74b64f88e36")
        self.assertNotIn("lanes.gpm-sendLanes", ids)
        self._assert_all_present([
            "az()V",
            "sendTouchEvent(Landroid/view/MotionEvent;)V",
            "aaTouch(I)V",
            "onTouchScreen(FFZ)Lcom/daudio/app/dipo/telechips/CarPlayReturn;",
            "cpTouch(Z)V",
            "onTouchPad(III)Lcom/daudio/app/dipo/telechips/CarPlayReturn;",
            "cpTouchPad(I)V",
            "l(Lcom/daudio/app/dipo/service/DipoService;I)V",
            "ScanPreviousTrack",
            "cpPhysicalKey(Z)V",
            "d-danpung-cp",
            "chacha_poly.rs",
            "usbwifi/netlink_ap.rs",
        ], "0.9.7-r3 media hooks, Casper az()V, d-danpung-cp, and DCore netlink-ap rationale")
        added = [entry for entry in mm["HKMC_GPM"] if entry["id"] in AA_CLINIT_HOOKS]
        self.assertEqual({e["id"]: e["fragment"] for e in added}, AA_CLINIT_HOOKS)
        self.assertTrue(all(e["method"] == "<clinit>()V" for e in added))
        self.assertEqual(len(ids), 112)
        self.assertTrue(COMPACT_GPM_IDS.issubset(set(ids)), "Missing 0.9.4-r1 compact GPM hook IDs in managed-methods.json")
        if self.is_094r1_ledger:
            self._assert_all_present(ids, "managed-methods.json id")
            self._assert_all_present(fragments, "managed-methods.json fragment basename")
        else:
            base_ids = [i for i in ids if i not in COMPACT_GPM_IDS]
            base_frags = [f for f in fragments if f not in COMPACT_GPM_FRAGMENTS]
            self.assertEqual(len(base_ids), 106)
            self._assert_all_present(base_ids, "managed-methods.json baseline id")
            self._assert_all_present(base_frags, "managed-methods.json baseline fragment basename")

    def test_usbwifi_existing_hooks_covered(self) -> None:
        data = _load_json(ROOT / "src" / "kr-usbwifi-existing" / "hooks.json")
        assert isinstance(data, dict)
        hooks = data["hooks"]
        self.assertEqual(Counter(h["app"] for h in hooks),
                         {"HKMC_GPM": 30, "PhoneProjection": 30, "HKMC_DiPO": 3, "Iap2ServerApp": 3})

        for idx, hook in enumerate(hooks):
            self.assertIn("fragment", hook, f"Missing fragment in hooks[{idx}]")
            self.assertTrue(hook["fragment"], f"Empty fragment in hooks[{idx}]")

        fragments = [Path(h["fragment"]).name for h in hooks]
        self.assertEqual(len(set(fragments)), 65)
        self.assertFalse({"gpm-ip.smali.inc", "gpm-bssid.smali.inc"} & set(fragments))
        self.assertIn("gpm-fill.smali.inc", fragments)
        self.assertFalse({"pp-spp-before.smali.inc", "pp-spp-result.smali.inc"} & set(fragments))
        self.assertIn("pp-spp-request.smali.inc", fragments)
        self._assert_all_present(fragments, "kr-usbwifi-existing hooks.json fragment basename")

        ids = [h["id"] for h in hooks if "id" in h]
        if ids:
            self.assertEqual(len(ids), len(hooks))
            self._assert_all_present(ids, "kr-usbwifi-existing hooks.json id")

    def test_bluetooth_hooks_covered(self) -> None:
        data = _load_json(ROOT / "src" / "kr-bluetooth" / "hooks.json")
        assert isinstance(data, dict)
        hooks = data["hooks"]
        # Canonical hash of the original hooks minus the two retired listeners.
        self.assertEqual(_canonical_hash(hooks),
                         "d03d12e7f6ab3332fcdb3c6b2f332ca7845c6b5977144ecd0dd13cb9bad621c8")
        retired = {"bt.relisten-spp-connect", "bt.relisten-spp-disconnect"}
        self.assertFalse(retired & {h["id"] for h in hooks})

        ids = [h["id"] for h in hooks]
        fragments = [Path(h["fragment"]).name for h in hooks]
        self._assert_all_present(ids, "kr-bluetooth hooks.json id")
        self._assert_all_present(fragments, "kr-bluetooth hooks.json fragment basename")

    def test_all_smali_inc_and_standalone_smali_covered(self) -> None:
        smali_incs = sorted((ROOT / "src").rglob("*.smali.inc"))
        basenames = [p.name for p in smali_incs]
        retired = {"src/kr-bluetooth/hooks/bt-relisten-spp-connect.smali.inc",
                   "src/kr-bluetooth/hooks/bt-relisten-spp-disconnect.smali.inc",
                   "src/kr-usbwifi-existing/hooks/gpm-ip.smali.inc",
                   "src/kr-usbwifi-existing/hooks/gpm-bssid.smali.inc",
                   "src/kr-usbwifi-existing/hooks/pp-spp-before.smali.inc",
                   "src/kr-usbwifi-existing/hooks/pp-spp-result.smali.inc",
                   "src/kr-lanes/hooks/gpm-sendLanes.smali.inc"}
        active = {p.relative_to(ROOT).as_posix() for p in smali_incs}
        self.assertFalse(active & retired)
        # r1 Git 트리에 있던 196개 경로를 복원한다. 개수가 같은 경로 교체도 검출한다.
        added = {"src/kr-lanes/hooks/" + name for name in AA_CLINIT_HOOKS.values()}
        self.assertTrue(added <= active)
        inventory = ("\n".join(sorted((active - added) | retired)) + "\n").encode("utf-8")
        self.assertEqual(hashlib.sha256(inventory).hexdigest(),
                         "b7fa8a1925dae2134a37e574c22c0950b4c11e49025b2e3018da39790c0b2104")
        if self.is_094r1_ledger:
            self._assert_all_present(basenames, "src/**/*.smali.inc basename")
        else:
            base_names = [b for b in basenames if b not in COMPACT_GPM_FRAGMENTS]
            self._assert_all_present(base_names, "src/**/*.smali.inc baseline basename")

        standalone = sorted(p.relative_to(ROOT).as_posix() for p in (ROOT / "src").rglob("*.smali"))
        self.assertEqual(standalone, [STANDALONE_SMALI])
        self._assert_all_present([Path(STANDALONE_SMALI).name], "handwritten smali")
        for module, name in (("kr-projection-delete", "DanpungProjectionDelete"),
                             ("kr-projection-owner", "DanpungProjectionOwner")):
            source = ROOT / "src" / module / (name + ".java")
            self.assertTrue(source.is_file(), source)
            self._assert_all_present([source.name], "generated smali source")

    def test_r1_failure_fixtures_are_exact_and_isolated(self) -> None:
        from tests.core import r1_oracle
        fixtures = r1_oracle.FIXTURES
        names = {name + ".sh" for name in (
            "common", "control", "detailfilter", "logd", "logfilter", "native-health", "settings",
        )}
        self.assertEqual(set(r1_oracle.SHA256), names)
        self.assertEqual({path.name for path in fixtures.iterdir()}, names)
        for name in sorted(names):
            self.assertTrue(r1_oracle.read_script(name), name)

    def test_libcarplayaudio_factual_fixes(self) -> None:
        data = _load_json(PROFILE_DIR / "native-interfaces" / "libCarPlayAudio.so.json")
        assert isinstance(data, dict)
        raw_text = json.dumps(data, ensure_ascii=False)
        self.assertNotIn("+0x1b0", raw_text)
        self.assertIn("+0xb0", raw_text)

        sites = {s["file_off"]: s for s in data["sites"]}
        self.assertEqual(sites["0x3c32"]["kind"], "insn-replace")
        self.assertIn("0x89e0", sites["0x3c32"]["role"])
        self.assertEqual(sites["0x3f52"]["kind"], "insn-replace")
        self.assertIn("CreateAudioFormatDictionary", sites["0x3f52"]["role"])
        self.assertIn("GetSupportedInputFormats", sites["0x3d00"]["role"])
        self.assertIn("0x70000000", sites["0x3d00"]["role"])
        self.assertIn("GetSupportedOutputFormats", sites["0x3d0e"]["role"])
        self.assertIn("0x40000000", sites["0x3d0e"]["role"])

    def test_ax1_profile_and_v13_porter_contract(self) -> None:
        self.assertTrue(AX1_PROFILE_PATH.is_file(), f"Missing Casper AX1 profile: {AX1_PROFILE_PATH}")
        ax1 = _load_json(AX1_PROFILE_PATH)
        assert isinstance(ax1, dict)
        self.assertEqual(ax1["id"], "hyundai/ax1/kor/260902")
        self.assertEqual(ax1["model"], "ax1_kr")
        self.assertEqual(len(ax1["stock"]), 22)
        self.assertEqual(len(ax1["patches"]), 13)
        iap2 = next(p for p in ax1["patches"] if p["key"] == "libiap2session.so")
        version = _load_json(PROFILE_DIR / "porter-pins.json")["package_version"]
        expected = _load_json(ROOT / "tests/fixtures/iap2_outputs.json")[version]
        self.assertEqual(iap2["out_md5"], expected["md5"])
        self.assertEqual(iap2["output_sha256"], expected["sha256"])
        for pos, (name, feature) in fmt.NATIVE_TARGETS.items():
            row = next(p for p in ax1["patches"] if p["index"] == pos)
            self.assertEqual((row["key"], row["native_recipe"]), (name, feature))
            self.assertIsNone(row["pkg_delta"])
            self.assertIsNone(row["delta_sha256"])

        # Development sources advance together, while the signed APK and V039/V040 packs stay paired.
        manifest = ET.parse(ROOT / "toolchain/manager/app/AndroidManifest.xml").getroot()
        self.assertEqual(fmt.VERSION, manifest.get("{http://schemas.android.com/apk/res/android}versionName"))
        release = _load_json(ROOT / "toolchain" / "manager" / "release.json")
        self.assertEqual((release["versionCode"], release["versionName"]), (80, "1.0.3-r4"))
        self.assertEqual(fmt.VERSION, release["versionName"])
        self.assertEqual(fmt.PACKAGE_VERSION, "1.0.3.4")
        # The climate revision keeps the r3 display name and installs new DEX
        # packs. Never reuse the original r3 cache key for either generation.
        original = fmt.VERSION.replace("-r", ".")
        self.assertEqual(fmt.PACKAGE_VERSION, original + ".1" if fmt.VERSION in ("0.9.9-r3","0.9.9-r4") else original)
        approved = _load_json(ROOT / "packaging" / "binary-pins.json")
        r3_packs = {
            "260902": "65a14ef63124a9f6a119a9a1843ea871bca5292e05cd8e8382d0aac29519554b",
            "261103": "140b94652c515cda6545aad320f9f503db1961228b3e2d7e2113329c63eac006",
        }
        r3_climate_packs = {
            "260902": "f1cb06f0723e67f874594d07d5c6dda8fa16ea38455c11599217b0e4505ba387",
            "261103": "1d8b5e8f3ae8b4780162f7fa8019d1780a4027ca65bb2c40946880ad6adf341d",
        }
        r4_packs = {
            "260902": "137213fe6fab0fcaca271b02a0034c74dd5ce78d1ca3095bbdad93374cf5efdf",
            "261103": "7d4d4226a9b78a7a72e60873167478f962c257b7d5a949083b6c99fc71cc461c",
        }
        video_packs = {
            "260902": "cb9b3e1c6d1a9e51b08164dd681c926fc190d43ff4ba6a5877d2d008759fd90e",
            "261103": "c3a58ca097d12ab2e6c88e2524f33c1ce3ec528404fd44fc150a175dc31e5fb4",
        }
        r5_packs = {
            "260902": "e8542002f14b34ac4ca41ab0c9795cc6425db14a7e0ac2476df57400bb19ed6e",
            "261103": "6336980d1d6cc0c737eed490ea11532dafe7ce8d88a0002c5028922b01db0453",
        }
        # During development the published pin set stays intact. Only that
        # precise set may still use the previous version. Candidate packs must
        # match the current source version and preserve the previous locks.
        published = hashlib.sha256((ROOT / "packaging/binary-pins.json").read_bytes()).hexdigest() == (
            "39269acd1cfad1bd66d495e3df059c7717247ecfb3cc32c416f107908d5d5e1d"
        )
        r7_packs = {
            "260902": "24e40aa972c75a6d439daab4ede746d09d7e3eb5e7286b62fab814c7bca47e2b",
            "261103": "f6d27f9c3512f434332ca9457e69edbf461b8a08e468ddc4ba23b3602f42533e",
        }
        expected_version = "1.0.2.7" if published else fmt.PACKAGE_VERSION
        for folder in (PROFILE_DIR, PROFILE_DIR.parent / "261103"):
            path = folder / "porter-pins.json"
            self.assertEqual(approved[path.relative_to(ROOT).as_posix()],
                             hashlib.sha256(path.read_bytes()).hexdigest())
            pack = _load_json(path)
            locks = pack["locked_package_versions"]
            self.assertEqual(locks["0.9.9.3"], r3_packs[folder.name])
            self.assertEqual(locks["0.9.9.3.1"], r3_climate_packs[folder.name])
            self.assertEqual(locks["1.0.2.7"], r7_packs[folder.name])
            self.assertEqual(pack["package_version"], expected_version)
            self.assertEqual(locks[expected_version], pack["pack_sha256"])
            self.assertEqual(locks["0.9.9.5"], r5_packs[folder.name])
            self.assertNotEqual(locks[expected_version], locks["0.9.9.5"])
            self.assertEqual(locks["0.9.9.4"], r4_packs[folder.name])
            self.assertEqual(locks["0.9.9.4.1"], video_packs[folder.name])
            self.assertNotIn(locks["0.9.9.5"], (locks["0.9.9.3"], locks["0.9.9.3.1"],
                                             locks["0.9.9.4"], locks["0.9.9.4.1"]))
        pins = _load_json(PROFILE_DIR / "porter-pins.json")
        self.assertEqual(pins["locked_package_versions"]["0.9.7.2"], "98955799dc8128902c71923beb987a23f75c7b83e4967dc13f793d1e09ee9496")
        self.assertEqual(pins["locked_package_versions"]["0.9.6.4"],
                         "b330ffb881407236a5d53518d88b263a6bf012cdb3b84e032ac2dc2e738eb41c")
        self.assertEqual(pins["locked_package_versions"][pins["package_version"]], pins["pack_sha256"])
        test_pins = _load_json(PROFILE_DIR.parent / "261103/porter-pins.json")
        self.assertEqual(test_pins["package_version"], pins["package_version"])
        self.assertEqual(test_pins["package_version"],
                         _load_json(PROFILE_DIR.parent / "261103/profile.json")["package_version"])
        self.assertEqual(test_pins["locked_package_versions"][test_pins["package_version"]], test_pins["pack_sha256"])
        self.assertEqual(pins["locked_package_versions"]["0.9.6.0"],
                         "79400ca0f8ffb5e5deaa9c695c2281b031a691264dfc9d994c68ef91c3b0f608")
        self.assertEqual(pins["locked_package_versions"]["0.9.6.1"],
                         "17f5cd8b82ea8c6fb7f6d37bdd79462598e3fb6e14e6a06dd617339a15dd6b9b")
        self.assertEqual(fmt.MULTI_VEHICLE_MODELS, "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr")
        self.assertEqual(len(fmt.MULTI_VEHICLE_SELECTORS), 32)
        self.assertTrue({"CEEV.KOR.0000.V040.001.261103", "CEEV.KOR.S5W_M.V040.001.261103",
                         "ECOHMCSE.KOR.0000.V040.001.261103", "ECOHMCSE.KOR.S5W_M.V040.001.261103"}
                        <= set(fmt.MULTI_VEHICLE_SELECTORS))
        self.assertEqual(fmt.UNIVERSAL_MODELS, "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr")
        self.assertEqual(len(fmt.UNIVERSAL_SELECTORS), 16)
        self.assertTrue((ROOT / "toolchain" / "chain" / "dalvik_verify.py").is_file())
        porter_java = sorted((ROOT / "toolchain" / "chain" / "porter" / "src" / "porter").glob("*.java"))
        self.assertEqual(len(porter_java), 13)

    def test_modifications_docs_exist_hygiene_and_relative_links(self) -> None:
        self.assertTrue(MODS_DIR.is_dir(), f"Missing directory: {MODS_DIR}")
        for name in EXPECTED_LEDGER_FILES:
            self.assertTrue(
                (MODS_DIR / name).is_file(),
                f"Expected rationale ledger file missing: docs/technical/modifications/{name}",
            )

        broken_links: list[str] = []
        bad_anchors: list[str] = []
        for md in sorted(MODS_DIR.glob("*.md")):
            raw = md.read_bytes()
            self.assertFalse(
                raw.startswith(b"\xef\xbb\xbf"),
                f"UTF-8 BOM detected in {md.relative_to(ROOT)}",
            )
            self.assertNotIn(
                b"\r",
                raw,
                f"CRLF/CR detected in {md.relative_to(ROOT)} (LF-only required)",
            )
            text = raw.decode("utf-8")
            stripped = _INLINE_CODE_RE.sub("", _FENCE_RE.sub("", text))
            for match in _LINK_RE.finditer(stripped):
                raw_target = match.group(1).strip()
                if not raw_target:
                    continue
                target = raw_target.split()[0].strip("<>")
                if target.startswith(("http://", "https://", "mailto:")):
                    continue
                if "#" in target:
                    rel_path, anchor = target.split("#", 1)
                else:
                    rel_path, anchor = target, ""
                resolved = md.resolve() if not rel_path else (md.parent / rel_path).resolve()
                if not resolved.exists():
                    broken_links.append(
                        f"{md.relative_to(ROOT).as_posix()} -> {target}"
                    )
                    continue
                if anchor and resolved.suffix.lower() == ".md":
                    decoded_anchor = unquote(anchor)
                    if _MD_LINE_ANCHOR_RE.fullmatch(decoded_anchor):
                        bad_anchors.append(
                            f"{md.relative_to(ROOT).as_posix()} -> {target} (line anchor on .md target)"
                        )
                    elif decoded_anchor not in self._slugs_for(resolved):
                        bad_anchors.append(
                            f"{md.relative_to(ROOT).as_posix()} -> {target} (missing heading slug #{decoded_anchor})"
                        )

        self.assertEqual(
            broken_links,
            [],
            f"Broken relative Markdown links in docs/technical/modifications/: {broken_links}",
        )
        self.assertEqual(
            bad_anchors,
            [],
            f"Invalid Markdown #heading anchors in docs/technical/modifications/: {bad_anchors}",
        )


if __name__ == "__main__":
    unittest.main()
