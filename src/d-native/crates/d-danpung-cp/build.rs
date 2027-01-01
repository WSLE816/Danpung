// SPDX-License-Identifier: GPL-3.0-or-later
//! Host-only packing. Keep each VSPI file authoritative, including order,
//! unused entries and all reference IDs. Adjacent offsets repeat across
//! variants even when inserting a single object shifts the entire table.
use std::{collections::BTreeMap, env, fs, io, path::PathBuf};

const MIN: usize = 4;
const INVALID: io::ErrorKind = io::ErrorKind::InvalidData;

fn image(path: &str) -> io::Result<Vec<u8>> {
    println!("cargo:rerun-if-changed={path}");
    let mut data = fs::read(path)?;
    let n = data.len().checked_sub(32).ok_or(INVALID)?;
    let trailer = data.get(n..).ok_or(INVALID)?;
    let number = |at: usize| -> io::Result<usize> {
        let bytes = trailer
            .get(at..)
            .and_then(<[u8]>::first_chunk)
            .ok_or(INVALID)?;
        usize::try_from(u64::from_be_bytes(*bytes)).map_err(|_| INVALID.into())
    };
    let table = number(24)?;
    if data.len() > u16::MAX as usize
        || !data.starts_with(b"bplist00")
        || trailer.get(6..8) != Some(&[2, 2])
        || number(8)?.checked_mul(2) != n.checked_sub(table)
    {
        return Err(INVALID.into());
    }
    let mut last = 0;
    let (words, tail) = data.get_mut(table..n).ok_or(INVALID)?.as_chunks_mut::<2>();
    if !tail.is_empty() {
        return Err(INVALID.into());
    }
    for word in words {
        let offset = u16::from_be_bytes(*word);
        if offset <= last || usize::from(offset) >= table {
            return Err(INVALID.into());
        }
        *word = offset.saturating_sub(last).to_be_bytes();
        last = offset;
    }
    Ok(data)
}

fn literals(out: &mut Vec<u8>, bytes: &[u8]) {
    for run in bytes.chunks(127) {
        out.push(run.len() as u8);
        out.extend_from_slice(run);
    }
}

// Each copy names either the immutable normalized standard image or a
// completed prefix of that image. No crossing or self-expanding copies.
fn encode(dictionary: Option<&[u8]>, target: &[u8]) -> io::Result<Vec<u8>> {
    let base = dictionary.unwrap_or(target);
    if target.is_empty() || base.len() > target.len() {
        return Err(INVALID.into());
    }
    let mut offsets: BTreeMap<&[u8], Vec<usize>> = BTreeMap::new();
    for (pos, key) in base.windows(MIN).enumerate() {
        offsets.entry(key).or_default().push(pos);
    }
    let mut out = Vec::new();
    let mut start = 0;
    let mut tail = target;
    while let Some((_, rest)) = tail.split_first() {
        let pos = target.len().saturating_sub(tail.len());
        let end = if dictionary.is_some() {
            base.len()
        } else {
            pos
        };
        let mut best = (0, 0);
        if let Some(options) = tail.get(..MIN).and_then(|key| offsets.get(key)) {
            for &at in options {
                if at.saturating_add(MIN) > end {
                    break;
                }
                let source = base.get(at..end).ok_or(INVALID)?;
                let n = source
                    .iter()
                    .zip(tail)
                    .take(MIN + 127)
                    .take_while(|(a, b)| a == b)
                    .count();
                if n > best.0 {
                    best = (n, at);
                }
            }
        }
        if best.0 < MIN {
            tail = rest;
        } else {
            literals(&mut out, target.get(start..pos).ok_or(INVALID)?);
            out.push(0x80 | best.0.saturating_sub(MIN) as u8);
            out.extend_from_slice(&(best.1 as u16).to_le_bytes());
            tail = tail.get(best.0..).ok_or(INVALID)?;
            start = pos.saturating_add(best.0);
        }
    }
    literals(&mut out, target.get(start..).ok_or(INVALID)?);
    if out.len() >= target.len() {
        return Err(INVALID.into());
    }
    Ok(out)
}

fn main() -> io::Result<()> {
    let root = PathBuf::from(env::var_os("OUT_DIR").ok_or(io::ErrorKind::NotFound)?);
    let base = image("../../../kr-cpclimate/data/vspi.bplist")?;
    fs::write(root.join("standard.delta"), encode(None, &base)?)?;
    for (path, dest) in [
        ("../../../kr-cptheme/data/vspi-theme.bplist", "ultra.delta"),
        ("src/vspi-demo.bplist", "demo.delta"),
    ] {
        fs::write(root.join(dest), encode(Some(&base), &image(path)?)?)?;
    }
    Ok(())
}
