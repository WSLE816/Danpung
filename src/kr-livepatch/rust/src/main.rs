//! Danpung's NEMESIS exec tool. Output files are published only after validation.
#![cfg_attr(not(test), deny(
    clippy::print_stdout, clippy::print_stderr, clippy::unwrap_used, clippy::expect_used,
    clippy::panic, clippy::unreachable, clippy::todo, clippy::unimplemented,
    unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks,
))]
#[path = "../../native/assembly_slots.rs"]
mod assembly_slots;
mod carplay_audio;
mod delta;
mod deps;
#[path = "../../native/lp_manifest.rs"]
mod lp_manifest;
mod odex;
mod storage;

use std::env;
use std::fmt::Write as _;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Component, Path, PathBuf};

const MAX_FILE: usize = 8 << 20;
const MAX_DELTA: usize = 6 << 20;
use lp_manifest::{PREFIX_SIZE, SLOT_SIZE};
/// Compile-time role binding: the stamped slot must name exactly this role and table.
const ROLE: &str = "danpung";
const TABLE: &str = "files/lp/manifest-dex.txt";

#[repr(C, align(16))]
struct ManifestSlot([u8; SLOT_SIZE]);

#[used]
#[link_section = ".rodata.danpung"]
static MANIFEST: ManifestSlot = {
    let marker = b"DANPUNG_LP_MANIFEST_V2\0__DANPUNG_UNSTAMPED_TEMPLATE__";
    let mut bytes = [0; SLOT_SIZE];
    let mut i = 0;
    while i < marker.len() {
        bytes[i] = marker[i];
        i += 1;
    }
    ManifestSlot(bytes)
};

pub fn hex(data: &[u8]) -> String {
    let mut text = String::with_capacity(data.len() * 2);
    for byte in data {
        let _ = write!(text, "{byte:02x}");
    }
    text
}
pub fn md5(data: &[u8]) -> String {
    format!("{:x}", ::md5::compute(data))
}

fn hex_field(s: &str, length: usize) -> bool {
    s.len() == length
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

pub fn read_regular(path: &Path, max: usize, follow: bool) -> io::Result<Vec<u8>> {
    let mut options = OpenOptions::new();
    options.read(true).custom_flags(if follow {
        libc::O_NONBLOCK
    } else {
        libc::O_NONBLOCK | libc::O_NOFOLLOW
    });
    let file = options.open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() > max as u64 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "expected bounded regular file",
        ));
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    file.take(max as u64 + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 != meta.len() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "file changed during read",
        ));
    }
    Ok(bytes)
}

fn manifest() -> Result<String, String> {
    // This reserved read-only area is stamped after linking. Never constant-fold its contents.
    // SAFETY: MANIFEST is an aligned, initialized static of exactly SLOT_SIZE
    // bytes. Its contents are stamped offline and never modified during execution.
    let bytes: [u8; SLOT_SIZE] = unsafe { std::ptr::read_volatile(std::ptr::addr_of!(MANIFEST.0)) };
    // Reverse order keeps the unique contiguous stamp marker exclusively in MANIFEST.
    let expected = std::hint::black_box(b"\x002V_TSEFINAM_PL_GNUPNAD");
    if !bytes[..PREFIX_SIZE].iter().rev().eq(expected.iter()) {
        return Err("corrupt manifest sentinel".into());
    }
    let body = &bytes[PREFIX_SIZE..];
    let end = body
        .iter()
        .position(|&b| b == 0)
        .ok_or("unterminated package manifest")?;
    let text =
        std::str::from_utf8(&body[..end]).map_err(|_| "invalid package manifest encoding")?;
    // One O_NOFOLLOW descriptor, one read; the hashed buffer is the parsed buffer.
    let loaded = lp_manifest::load(
        text,
        ROLE,
        TABLE,
        &["odex", "so", "asmso"],
        |path, max| read_regular(path, max, false),
        assembly_slots::sha256,
    )?;
    Ok(loaded.rows)
}

struct Row<'a> {
    input: &'a str,
    output: &'a str,
    base: &'a str,
    path: &'a Path,
    sha: &'a str,
    slots: Option<&'a str>,
}

fn select<'a>(manifest: &'a str, kind: &str, key: &str, actual: &str) -> Result<Row<'a>, String> {
    let mut selected = None;
    let mut repeat = None;
    let mut audio = None;
    for line in manifest.lines() {
        let mut fields = line.split('|');
        let Some(tag) = fields.next() else { continue };
        if fields.next() != Some(key) { continue; }
        let asm = kind == "so" && tag == "asmso";
        if !asm && tag != kind { continue; }
        let invalid = "invalid stamped patch record";
        let input = fields.next().filter(|s| hex_field(s, 32)).ok_or(invalid)?;
        let output = fields.next().filter(|s| hex_field(s, 32)).ok_or(invalid)?;
        let member = fields.next().ok_or(invalid)?;
        let sha = fields.next().filter(|s| hex_field(s, 64)).ok_or(invalid)?;
        let (base, slots) = if asm {
            let base = fields.next().filter(|s| hex_field(s, 32)).ok_or(invalid)?;
            let slots = fields.next().filter(|s| !s.is_empty()).ok_or(invalid)?;
            (base, Some(slots))
        } else {
            (output, None)
        };
        if fields.next().is_some() { return Err(invalid.into()); }
        let path = Path::new(member);
        if member.is_empty()
            || member.contains(['\\', '\0'])
            || member.contains("..")
            || !path.components().all(|c| matches!(c, Component::Normal(_)))
        {
            return Err("invalid package member path".into());
        }
        let row = Row { input, output, base, path, sha, slots };
        if actual == row.input {
            if selected.is_some() {
                return Err("ambiguous stock fingerprint".into());
            }
            selected = Some(row);
        } else if asm && actual == row.output {
            repeat = Some(row);
        } else if kind == "so" && !asm && key == "libCarPlayAudio.so" {
            audio = Some(row);
        }
    }
    selected
        .or(repeat)
        .or(audio)
        .ok_or_else(|| "unknown target or incompatible stock fingerprint".into())
}

// LPA1 only identifies an earlier input of the same ODEX app. Resolve one
// stamped row, never a filename from the alias. Both complete LPD1s are pinned.
fn load_patch(
    manifest: &str,
    mode: &str,
    key: &str,
    row: &Row<'_>,
    input: &[u8; 16],
    read: impl Fn(&Path) -> Result<Vec<u8>, String>,
) -> Result<Vec<u8>, String> {
    let mut patch = read(row.path)?;
    if patch.starts_with(b"LPA1") {
        if mode != "odex" || patch.len() != 20 || &patch[4..] >= input.as_slice() {
            return Err("invalid LPD1 alias".into());
        }
        let owner = select(manifest, mode, key, &hex(&patch[4..]))?;
        let mut full = read(owner.path)?;
        if owner.output != row.output
            || full.len() < 52
            || !full.starts_with(b"LPD1")
            || full[8..24] != patch[4..]
            || hex(&assembly_slots::sha256(&full)) != owner.sha
        {
            return Err("invalid shared LPD1 body".into());
        }
        full[8..24].copy_from_slice(input);
        patch = full;
    }
    if hex(&assembly_slots::sha256(&patch)) != row.sha {
        return Err("package delta digest mismatch".into());
    }
    Ok(patch)
}

fn tmp_output(path: &Path) -> Result<(PathBuf, File), String> {
    let parent = path.parent().ok_or("missing output parent")?;
    for sequence in 0..16 {
        let tmp = parent.join(format!(".lp-danpung.{}.{}", std::process::id(), sequence));
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&tmp)
        {
            Ok(file) => return Ok((tmp, file)),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e.to_string()),
        }
    }
    Err("cannot allocate a fresh output file".into())
}

pub fn publish(path: &Path, data: &[u8]) -> Result<(), String> {
    let (tmp, mut file) = tmp_output(path)?;
    let result = (|| -> io::Result<()> {
        file.write_all(data)?;
        file.sync_all()?;
        drop(file);
        if read_regular(&tmp, delta::MAX_OUT, false)? != data {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "output read-back mismatch",
            ));
        }
        // NEMESIS owns the mode of the mounted target. The working file remains private.
        fs::rename(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result.map_err(|e| e.to_string())
}

fn cfg(key: &str, input: &[u8], output: &Path) -> Result<i32, String> {
    if key != "featurexml" {
        return Err("unknown configuration target".into());
    }
    let allowed = [
        b"-/system/etc/permissions/com.hkmc.software.wifihotspot.xml".as_slice(),
        b"-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml",
        b"-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml",
    ];
    let mut bytes = Vec::with_capacity(input.len());
    let mut changed = false;
    for line in input.split_inclusive(|&b| b == b'\n') {
        let body = line.strip_suffix(b"\n").unwrap_or(line);
        let body = body.strip_suffix(b"\r").unwrap_or(body);
        let first = body
            .iter()
            .position(|b| !matches!(b, b' ' | b'\t'))
            .unwrap_or(body.len());
        let last = body
            .iter()
            .rposition(|b| !matches!(b, b' ' | b'\t'))
            .map_or(first, |i| i + 1);
        if body.get(first..last).is_some_and(|s| allowed.contains(&s)) {
            bytes.push(b'#');
            changed = true;
        }
        bytes.extend_from_slice(line);
    }
    if !changed {
        match fs::remove_file(output) {
            Ok(()) => (),
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e.to_string()),
        }
        return Ok(10);
    }
    publish(output, &bytes)?;
    Ok(0)
}

fn run() -> Result<i32, String> {
    let args: Vec<_> = env::args_os().collect();
    let mode = args.get(1).and_then(|v| v.to_str()).unwrap_or("");
    if args.len() == 2 && mode == "storage-tree" {
        return Ok(storage::run());
    }
    if args.len() == 4 && mode == "audit-audio" {
        return Ok(deps::audit(
            args[2].to_str().unwrap_or(""),
            Path::new(&args[3]),
        ));
    }
    if args.len() != 5 || !matches!(mode, "cfg" | "so" | "odex") {
        return Err("invalid LivePatch invocation".into());
    }
    let manifest = match manifest() {
        Ok(m) => m,
        Err(e) => {
            let _ = writeln!(std::io::stderr().lock(), "{e}");
            return Ok(2);
        }
    };
    let key = args[2].to_str().ok_or("invalid target name")?;
    let started = std::time::Instant::now();
    let source = read_regular(Path::new(&args[3]), MAX_FILE, false).map_err(|e| e.to_string())?;
    let out = Path::new(&args[4]);
    if mode == "cfg" {
        return cfg(key, &source, out);
    }
    let input = ::md5::compute(&source).0;
    let input_hash = hex(&input);
    let row = select(&manifest, mode, key, &input_hash)?;
    if row.slots.is_some() && input_hash == row.output {
        publish(out, &source)?;
        return Ok(0);
    }
    let patch = load_patch(&manifest, mode, key, &row, &input, |path| {
        read_regular(path, MAX_DELTA, false).map_err(|e| e.to_string())
    })?;
    let result = if input_hash != row.input {
        if mode != "so" || key != "libCarPlayAudio.so" {
            return Err("unexpected input".into());
        }
        carplay_audio::apply(&source, &patch, row.input, row.output, row.sha)?
    } else {
        let mut bytes = delta::apply(&source, &patch, row.input, row.base)?;
        if let Some(slots) = row.slots {
            assembly_slots::apply(&mut bytes, slots.as_bytes(), true)?;
            if md5(&bytes) != row.output {
                return Err("final assembly output mismatch".into());
            }
        }
        bytes
    };
    // Do not retain the original ODEX and LPD1 when dexopt starts.
    drop(source);
    drop(patch);
    if mode == "odex" {
        let restore_ms = started.elapsed().as_millis();
        let dexopt_ms = odex::install(&result, out)?;
        let total_ms = started.elapsed().as_millis();
        // select() matched this app against the stamped row. Keep diagnostics
        // independent of installation success and never include input paths.
        if (1..=48).contains(&key.len())
            && key.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
        {
            let _ = writeln!(io::stderr().lock(),
                "dplptime v=1 app={key} restore_ms={restore_ms} dexopt_ms={dexopt_ms} total_ms={total_ms}");
        }
    } else {
        publish(out, &result)?;
    }
    Ok(0)
}

fn main() {
    // Same private creation mask as the previous KitKat executable.
    // SAFETY: a scalar, process-wide permission mask set at single-threaded startup.
    unsafe {
        libc::umask(0o077);
    }
    let code = match run() {
        Ok(code) => code,
        Err(message) => {
            let _ = writeln!(std::io::stderr().lock(), "lp-danpung: {message}");
            1
        }
    };
    std::process::exit(code);
}

#[cfg(test)]
mod stamped_row_tests {
    use super::*;

    #[test]
    fn exact_fields_and_duplicate_source_guards_survive_streaming_parse() {
        let hash = "a".repeat(32);
        let digest = "c".repeat(64);
        let row = format!("odex|a|{hash}|{hash}|files/a|{digest}");
        assert!(select(&row, "odex", "a", &hash).is_ok());
        let asm = format!("asmso|b|{hash}|{hash}|files/b|{digest}|{hash}|slot");
        assert_eq!(select(&asm, "so", "b", &hash).unwrap().slots, Some("slot"));
        for len in 0..asm.len() - 4 {
            assert!(select(&asm[..len], "so", "b", &hash).is_err());
        }
        for broken in [format!("{row}|"), format!("{row}\n{row}"), row.replace("files/a", "../a")] {
            assert!(select(&broken, "odex", "a", &hash).is_err());
        }
    }
}
