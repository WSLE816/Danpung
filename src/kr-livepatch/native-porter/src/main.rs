//! Danpung's dedicated KitKat ARM assembly feature porter.
#![cfg_attr(not(test), deny(
    clippy::print_stdout, clippy::print_stderr, clippy::unwrap_used, clippy::expect_used,
    clippy::panic, clippy::unreachable, clippy::todo, clippy::unimplemented,
    unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks,
))]
#[path = "../../native/assembly_slots.rs"]
mod assembly_slots;
#[path = "../../native/carplay_audio_formats.rs"]
mod carplay_audio_formats;
#[path = "../../native/ev6_codec.rs"]
mod ev6_codec;
mod fragment_elf;
#[path = "../../native/lp_manifest.rs"]
mod lp_manifest;
mod cp_elf;
mod cp_projection;
use ev6_codec::thumb as thumb_branch;
mod aa_receiver;
use std::fmt::Write as _;
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::{env, fs};
const MAX_FILE: usize = 8 << 20;
use lp_manifest::{PREFIX_SIZE, SLOT_SIZE};
/// Compile-time role binding: the stamped slot must name exactly this role and table.
const ROLE: &str = "native-porter";
const TABLE: &str = "files/lp/manifest-native.txt";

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

fn hex(data: &[u8]) -> String {
    let mut text = String::with_capacity(data.len() * 2);
    for byte in data {
        let _ = write!(text, "{byte:02x}");
    }
    text
}
fn hex_field(s: &str, length: usize) -> bool {
    s.len() == length
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn read_regular(path: &Path, max: usize) -> io::Result<Vec<u8>> {
    let mut options = OpenOptions::new();
    options
        .read(true)
        .custom_flags(libc::O_NONBLOCK | libc::O_NOFOLLOW);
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
        &["asmfrag"],
        read_regular,
        assembly_slots::sha256,
    )?;
    Ok(loaded.rows)
}

fn fragment_rule<'a>(manifest: &'a str, id: &str) -> Result<(&'a str, Vec<u8>), String> {
    if !id.split('-').all(|part| {
        !part.is_empty()
            && part
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
    }) {
        return Err("invalid assembly feature ID".into());
    }
    let mut selected = None;
    for line in manifest.lines().filter_map(|l| l.strip_prefix("asmfrag|")) {
        let mut fields = line.split('|');
        let name = fields.next().unwrap_or_default();
        if fields.next() != Some(id) {
            continue;
        }
        let digest = fields.next().ok_or("missing assembly feature digest")?;
        if !name.ends_with(".so")
            || name.len() <= 3
            || !name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"_.+-".contains(&b))
            || !hex_field(digest, 64)
            || fields.next().is_some()
        {
            return Err("invalid stamped assembly feature".into());
        }
        if selected.replace((name, digest)).is_some() {
            return Err("ambiguous stamped assembly feature".into());
        }
    }
    let (name, digest) = selected.ok_or("unknown assembly feature")?;
    let path = Path::new("files/native-porter")
        .join(id)
        .join("fragment.fp");
    let mut rule = read_regular(&path, 4096).map_err(|e| e.to_string())?;
    if hex(&assembly_slots::sha256(&rule)) != digest || rule.pop() != Some(b'\n') {
        return Err("invalid assembly feature pack".into());
    }
    Ok((name, rule))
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

fn publish(path: &Path, data: &[u8]) -> Result<(), String> {
    let (tmp, mut file) = tmp_output(path)?;
    let result = (|| -> io::Result<()> {
        file.write_all(data)?;
        file.sync_all()?;
        drop(file);
        if read_regular(&tmp, MAX_FILE)? != data {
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

fn run() -> Result<i32, String> {
    let args: Vec<_> = env::args_os().collect();
    if args.len() != 5 || args[1] != "fragment" {
        return Err("expected fragment FEATURE INPUT OUTPUT".into());
    }
    let manifest = match manifest() {
        Ok(m) => m,
        Err(e) => {
            let _ = writeln!(std::io::stderr().lock(), "{e}");
            return Ok(2);
        }
    };
    let id = args[2].to_str().ok_or("invalid assembly feature ID")?;
    let (name, rules) = match fragment_rule(&manifest, id) {
        Ok(rule) => rule,
        Err(reason) => return refuse(reason),
    };
    let input = Path::new(&args[3]);
    let output = Path::new(&args[4]);
    let input_meta = fs::symlink_metadata(input).map_err(|e| e.to_string())?;
    if !input_meta.is_file() {
        return refuse("assembly input must be a regular file");
    }
    match fs::symlink_metadata(output) {
        Ok(info) if !info.is_file() => {
            return refuse("assembly output must be a regular file");
        }
        Ok(info) if (info.dev(), info.ino()) == (input_meta.dev(), input_meta.ino()) => {
            return refuse("assembly output refers to its input");
        }
        Err(err) if err.kind() != io::ErrorKind::NotFound => return Err(err.to_string()),
        _ => {}
    }
    let source = read_regular(input, MAX_FILE).map_err(|e| e.to_string())?;
    let output_bytes = match assemble(name, id, &rules, source) {
        Ok(data) => data,
        Err(reason) => return refuse(reason),
    };
    publish(output, &output_bytes)?;
    Ok(0)
}

fn refuse(reason: impl std::fmt::Display) -> Result<i32, String> {
    let _ = writeln!(std::io::stderr().lock(), "lp-native-porter: {reason}");
    Ok(2)
}

fn assemble(name: &str, id: &str, rules: &[u8], mut source: Vec<u8>) -> Result<Vec<u8>, String> {
    let projection_recipe = cp_projection::fingerprint(id)
        .or_else(|| (id == "aa-receiver").then_some(aa_receiver::RECIPE_SHA));
    if let Some(expected) = projection_recipe {
        let dir = Path::new("files/native-porter").join(id);
        let recipe = read_regular(&dir.join("recipe.json"), 64*1024).map_err(|e| e.to_string())?;
        if rules != expected.as_bytes() || hex(&assembly_slots::sha256(&recipe)) != expected {
            return Err("wrong structural projection recipe".into());
        }
        let payload = read_regular(&dir.join("feature.bin"), MAX_FILE).map_err(|e| e.to_string())?;
        source = if id == "aa-receiver" {
            aa_receiver::apply(name, &source, &payload)?
        } else {
            cp_projection::apply(id, name, &source, &payload)?
        };
    } else if id == "carplay-utils-converter" && name == "libCarPlayUtils.so" {
        let dir = Path::new("files/native-porter/carplay-utils-converter");
        let adapter = read_regular(&dir.join("converter.bin"), 1024).map_err(|e| e.to_string())?;
        if rules != hex(&assembly_slots::sha256(&adapter)).as_bytes() {
            return Err("wrong converter assembly revision".into());
        }
        let mut edits = Vec::new();
        let converter = ev6_codec::inspect(&source, &adapter, |pos, bytes| edits.push((pos, bytes)))
            .map_err(|e| format!("unqualified EV6 converter ({e})"))?;
        if converter != ev6_codec::Converter::BuiltIn {
            let helper = read_regular(&dir.join("libev6aac.so"), MAX_FILE).map_err(|e| e.to_string())?;
            ev6_codec::audit_data("ev6-helper", &helper).map_err(|_| "unqualified bundled codec")?;
        }
        if converter == ev6_codec::Converter::Original {
            // Reuse the exclusively owned input only after all five sites and
            // the helper have been verified. Never publish a partial image.
            for (at, piece) in edits {
                let end = at.checked_add(piece.len()).ok_or("EV6 region overflow")?;
                let dst = source.get_mut(at..end).ok_or("truncated EV6 region")?;
                dst.copy_from_slice(&piece);
            }
            ev6_codec::audit_data("utils-ev6-forwarded", &source)
                .map_err(|_| "EV6 converter postimage mismatch")?;
        }
    } else if id == "carplay-audio-formats" && name == "libCarPlayAudio.so" {
        const AUDIO_RECIPE: &str = "bd29bb96ba4fc7b5edac77c5b079884a93dab64ad1827c9a2f0fd52aa11de761";
        let dir = Path::new("files/native-porter/carplay-audio-formats");
        let recipe = read_regular(&dir.join("recipe.json"), 8192).map_err(|e| e.to_string())?;
        if rules != AUDIO_RECIPE.as_bytes() || hex(&assembly_slots::sha256(&recipe)) != AUDIO_RECIPE {
            return Err("audio assembly recipe fingerprint mismatch".into());
        }
        let formats = read_regular(&dir.join("formats.bin"), carplay_audio_formats::FRAGMENT_LEN as usize)
            .map_err(|e| e.to_string())?;
        let observer = read_regular(&dir.join("pcm_write.bin"), 4096).map_err(|e| e.to_string())?;
        source = carplay_audio_formats::apply_parts(&source, &formats, Some(&observer))?;
    } else {
        fragment_elf::apply(&mut source, name.as_bytes(), rules)?;
    }
    Ok(source)
}

fn main() {
    let code = match run() {
        Ok(code) => code,
        Err(message) => {
            let _ = writeln!(std::io::stderr().lock(), "lp-native-porter: {message}");
            1
        }
    };
    std::process::exit(code);
}
