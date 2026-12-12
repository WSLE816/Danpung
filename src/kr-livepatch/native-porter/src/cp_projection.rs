//! Two source-pinned, position-independent CarPlay Micro-ABI v2 trampolines for the KitKat
//! firmware. Each payload ends with a 32 B DTrampolineFooter; the porter reserves one 32 B
//! DAnchorV2 after the RW segment and records its displacement in the footer.
use crate::assembly_slots::sha256;
use crate::cp_elf::{block, sum, word, Image, Ph, Result};
use crate::hex;

pub(crate) struct Anchor {
    pub(crate) label: &'static str,
    pub(crate) section: &'static str,
    pub(crate) owner: &'static str,
    pub(crate) back: usize,
    pub(crate) len: usize,
    pub(crate) mask: &'static [usize],
    pub(crate) tag: (usize, u8),
    pub(crate) sha: &'static str,
}
enum Write {
    Bytes(&'static [u8]),
    Branch(u32),
    Call(u32),
    Handler(u32, &'static str),
}
struct Site {
    anchor: usize,
    len: usize,
    before: &'static str,
    write: Write,
}
enum Binding {
    Symbol(&'static str, u32),
    Got(&'static str),
    Plt(&'static str),
    Anchor(usize, u32),
    /// r1 RW latch row. Unused by the v2 trampoline and always written as 0.
    Unused,
}
struct Recipe {
    soname: &'static str,
    spec_sha: &'static str,
    sha: &'static str,
    table: u32,
    target: u32,
    build: &'static [u8; 8],
    anchors: &'static [Anchor],
    sites: &'static [Site],
    bindings: &'static [Binding],
}
#[path = "cp_fingerprints.rs"]
mod fingerprints;

pub fn fingerprint(feature: &str) -> Option<&'static str> {
    match feature {
        "carplay-core" => Some(fingerprints::CORE.spec_sha),
        "iap2-session" => Some(fingerprints::IAP2.spec_sha),
        _ => None,
    }
}

/// Resolve a Thumb tail jump through the stock interworking veneer to its ARM PLT slot.
pub(crate) fn named_veneer(image: &Image, va: u32, target: u32) -> Result<bool> {
    let (_, text) = image.section(".text")?;
    let slot = text.file(va, 16)?;
    Ok(va & 3 == 0
        && word(image.data, slot)? == 0x46c04778
        && word(image.data, slot + 4)? == 0xe59fc000
        && word(image.data, slot + 8)? == 0xe08cf00f
        && va
            .wrapping_add(16)
            .wrapping_add(word(image.data, slot + 12)?)
            == target)
}

impl Anchor {
    pub(crate) fn locate_with(
        &self,
        image: &Image,
        imports: &[(&str, &str, i32, &str)],
    ) -> Result<u32> {
        self.locate_variants(image, imports, &[])
    }

    // Count matches across all reviewed digests in a single scan. Trying each
    // variant on failure could hide duplicate hits in the original variant.
    pub(crate) fn locate_variants(
        &self,
        image: &Image,
        imports: &[(&str, &str, i32, &str)],
        alternatives: &[&str],
    ) -> Result<u32> {
        let (idx, range) = image.section(self.section)?;
        let (first, last) = if self.owner.is_empty() {
            (range.va, sum(range.va, range.size)?)
        } else {
            let sym = image.symbol(self.owner)?;
            let pos = if self.section == ".text" {
                sym.value & !1
            } else {
                sym.value
            };
            if sym.section != idx
                || sym.size == 0
                || sym.kind != if self.section == ".text" { 2 } else { 1 }
            {
                return Err("incorrect anchor symbol section");
            }
            range.file(pos, sym.size)?;
            (pos, sum(pos, sym.size)?)
        };
        let sec = range.bytes(image.data)?;
        let mut hit = None;
        let step = if self.section == ".text" { 2 } else { 1 };
        for va in (first..last).step_by(step) {
            let Some(begin) = (va - range.va).checked_sub(self.back as u32) else {
                continue;
            };
            let Some(raw) = sec.get(begin as usize..begin as usize + self.len) else {
                continue;
            };
            if raw[self.tag.0] != self.tag.1 {
                continue;
            }
            let mut normalized = raw.to_vec();
            for &p in self.mask {
                normalized[p] = 0;
            }
            let digest = hex(&sha256(&normalized));
            if digest != self.sha && !alternatives.contains(&digest.as_str()) {
                continue;
            }
            let mut imports_match = true;
            for &(label, owner, delta, name) in imports {
                if (label, owner) != (self.label, self.owner) {
                    continue;
                }
                use crate::thumb_branch::{decode, Kind};
                let address = va
                    .checked_add_signed(delta)
                    .ok_or("invalid import call address")?;
                let op = block(image.data, range.file(address, 4)?, 4)?
                    .try_into()
                    .unwrap();
                let branch = decode(address, op);
                let valid = if let Some(symbol) = name.strip_prefix("sym:") {
                    let s = image.symbol(symbol)?;
                    let (idx, text) = image.section(".text")?;
                    s.kind == 2
                        && s.section == idx
                        && s.value & 1 == 1
                        && s.size != 0
                        && text.file(s.value & !1, s.size).is_ok()
                        && branch == Some((Kind::Call, s.value & !1))
                } else if let Some(symbol) = name.strip_prefix("veneer:") {
                    let target = image.plt.get(symbol).ok_or("missing veneer import")?;
                    if let Some((Kind::Jump, va)) = branch {
                        named_veneer(image, va, *target).unwrap_or(false)
                    } else {
                        false
                    }
                } else {
                    let target = image.plt.get(name).ok_or("missing named import")?;
                    branch == Some((Kind::ArmCall, *target))
                };
                if !valid {
                    imports_match = false;
                    break;
                }
            }
            if !imports_match {
                continue;
            }
            if hit.replace(va).is_some() {
                return Err("ambiguous CarPlay feature anchor");
            }
        }
        hit.ok_or(self.label)
    }
}
fn align(v: u32, unit: u32) -> Result<u32> {
    Ok(sum(v, unit - 1)? & !(unit - 1))
}
fn branch(from: u32, to: u32, link: bool) -> Result<[u8; 4]> {
    use crate::thumb_branch::{encode, Kind};
    encode(if link { Kind::Call } else { Kind::Jump }, from, to)
        .ok_or("CarPlay Thumb branch out of range")
}
fn put(data: &mut [u8], at: usize, value: u32) {
    data[at..at + 4].copy_from_slice(&value.to_le_bytes());
}
fn unique<'a>(items: impl Iterator<Item = &'a Ph>) -> Result<Ph> {
    let mut it = items;
    let first = *it.next().ok_or("missing CarPlay ELF program header")?;
    if it.next().is_some() {
        return Err("ambiguous CarPlay ELF program header");
    }
    Ok(first)
}
pub fn apply(feature: &str, soname: &str, input: &[u8], payload: &[u8]) -> Result<Vec<u8>> {
    let recipe = match feature {
        "carplay-core" => &fingerprints::CORE,
        "iap2-session" => &fingerprints::IAP2,
        _ => return Err("unknown CarPlay feature"),
    };
    if soname != recipe.soname || hex(&sha256(payload)) != recipe.sha {
        return Err("CarPlay feature SHA or SONAME mismatch");
    }
    let elf = Image::read(input, soname)?;
    let size = payload.len() as u32;
    let (_, text) = elf.section(".text")?;
    let stack: Vec<_> = elf.ph.iter().filter(|p| p.kind == 0x6474e551).collect();
    let rw = unique(elf.ph.iter().filter(|p| p.kind == 1 && p.flags == 6))?;
    let rx = unique(
        elf.ph
            .iter()
            .filter(|p| p.kind == 1 && p.flags == 5 && p.range.file(text.va, text.size).is_ok()),
    )?;
    let repeat = stack.is_empty();
    let slot = if repeat {
        unique(elf.ph.iter().filter(|p| {
            p.kind == 1 && p.flags == 5 && p.at != rx.at && p.range.size == size && p.mem == size
        }))?
    } else {
        let h = unique(stack.into_iter())?;
        if h.range.off != 0
            || h.range.va != 0
            || h.range.size != 0
            || h.mem != 0
            || h.flags != 6
            || elf
                .ph
                .iter()
                .filter(|p| p.kind == 1 && p.flags == 5)
                .count()
                != 1
        {
            return Err("invalid empty stack descriptor");
        }
        h
    };
    let end = sum(rw.range.va, rw.mem)?;
    // The only writable state is one 8-byte aligned DAnchorV2 after .bss.
    const ANCHOR_BYTES: u32 = 32;
    let latch = if repeat {
        end.checked_sub(ANCHOR_BYTES).ok_or("missing CarPlay anchor memory")?
    } else {
        align(end, 8)?
    };
    let mem_end = sum(latch, ANCHOR_BYTES)?;
    {
        let (_, bss) = elf.section(".bss")?;
        if latch & 7 != 0
            || latch < align(sum(bss.va, bss.size)?, 8)?
            || elf
                .ph
                .iter()
                .any(|p| p.kind == 0x6474e552 && (p.range.va as u64 + p.mem as u64) > latch as u64)
        {
            return Err("CarPlay anchor overlaps allocated memory");
        }
    }
    let (file, va) = if repeat {
        if (slot.range.off | slot.range.va) & 4095 != 0
            || slot.range.off != slot.range.va
            || sum(slot.range.off, size)? as usize != input.len()
        {
            return Err("invalid installed feature layout");
        }
        (slot.range.off, slot.range.va)
    } else {
        let high = elf
            .ph
            .iter()
            .filter(|p| p.kind == 1)
            .map(|p| p.range.va + p.mem)
            .max()
            .unwrap_or(0);
        let at = align(high.max(mem_end).max(input.len() as u32), 4096)?;
        (at, at)
    };
    if sum(file, size)? as usize > crate::MAX_FILE || mem_end > va {
        return Err("CarPlay segment bounds");
    }
    let mut code = payload.to_vec();
    let table = sum(va, recipe.table)?;
    // DTrampolineFooter occupies the last 32 B of the added RX segment.
    let footer = (size as usize)
        .checked_sub(32)
        .filter(|f| f % 8 == 0 && (va as usize + f) % 8 == 0)
        .ok_or("CarPlay footer alignment")?;
    let mut expected = b"DPTRMP02".to_vec();
    expected.extend_from_slice(&2u32.to_le_bytes());
    expected.extend_from_slice(&recipe.target.to_le_bytes());
    expected.extend_from_slice(recipe.build);
    expected.extend_from_slice(&(recipe.table as i32 - footer as i32).to_le_bytes());
    if block(payload, footer, 28)? != expected || word(payload, footer + 28)? != 0 {
        return Err("invalid CarPlay ABI footer");
    }
    let footer_va = sum(va, footer as u32)?;
    put(&mut code, footer + 28, latch.wrapping_sub(footer_va));
    let anchors: Vec<u32> = recipe
        .anchors
        .iter()
        .map(|a| a.locate_with(&elf, fingerprints::IMPORTS))
        .collect::<Result<_>>()?;
    for (i, b) in recipe.bindings.iter().enumerate() {
        let v = match *b {
            Binding::Symbol(n, delta) => {
                let sym = elf.symbol(n)?;
                let is_data = matches!(
                    n,
                    "gLogCategory_AirPlayReceiverCore" | "idInfoWirelessGroupList"
                );
                let (index, region) = elf.section(if is_data { ".data" } else { ".text" })?;
                if sym.section != index
                    || sym.kind != if is_data { 1 } else { 2 }
                    || (!is_data && sym.value & 1 == 0)
                    || delta >= sym.size
                {
                    return Err("CarPlay table export has an incompatible ABI");
                }
                region.file(if is_data { sym.value } else { sym.value & !1 }, sym.size)?;
                sum(sym.value, delta)?
            }
            Binding::Got(n) => *elf.got.get(n).ok_or("missing CarPlay GOT binding")?,
            Binding::Plt(n) => *elf.plt.get(n).ok_or("missing CarPlay PLT binding")?,
            Binding::Anchor(idx, delta) => sum(anchors[idx], delta)?,
            Binding::Unused => {
                put(&mut code, recipe.table as usize + 4 * i, 0);
                continue;
            }
        };
        put(
            &mut code,
            recipe.table as usize + 4 * i,
            v.wrapping_sub(table),
        );
    }
    let mut changes = Vec::new();
    for s in recipe.sites {
        let a = &recipe.anchors[s.anchor];
        let loc = anchors[s.anchor];
        let (_, sec) = elf.section(a.section)?;
        let pos = sec.file(loc, s.len as u32)?;
        let end = sum(loc, s.len as u32)?;
        let reloc: Vec<_> = elf.rel.range(loc.saturating_sub(3)..end).collect();
        let old = block(input, pos, s.len)?;
        let next = match s.write {
            Write::Handler(stub, original) => {
                if loc & 3 != 0
                    || reloc.len() != 1
                    || reloc[0] != (&loc, &(23, 0))
                    || (!repeat && word(old, 0)? != elf.symbol(original)?.value)
                {
                    return Err("iAP2 handler requires its original R_ARM_RELATIVE addend");
                }
                sum(va, stub)?.to_le_bytes().to_vec()
            }
            _ => {
                if !reloc.is_empty() {
                    return Err("unexpected relocation across CarPlay site");
                }
                if !repeat {
                    if a.label == "info" {
                        let target = elf.symbol("AirPlayCopyServerInfo")?.value & !1;
                        if old != branch(loc, target, true)? {
                            return Err("AirPlayCopyServerInfo call mismatch");
                        }
                    } else if hex(&sha256(old)) != s.before {
                        return Err("CarPlay original site ABI mismatch");
                    }
                }
                match s.write {
                    Write::Bytes(data) => data.to_vec(),
                    Write::Branch(stub) => branch(loc, sum(va, stub)?, false)?.to_vec(),
                    Write::Call(stub) => branch(loc, sum(va, stub)?, true)?.to_vec(),
                    _ => unreachable!(),
                }
            }
        };
        if changes
            .iter()
            .any(|(p, v): &(usize, Vec<u8>)| pos < *p + v.len() && *p < pos + next.len())
        {
            return Err("overlapping CarPlay sites");
        }
        if repeat && old != next {
            return Err("installed CarPlay site mismatch");
        }
        changes.push((pos, next));
    }
    if repeat {
        if slot.range.bytes(input)? != code {
            return Err("installed CarPlay feature payload mismatch");
        }
        return Ok(input.to_vec());
    }
    let mut out = input.to_vec();
    for (pos, data) in changes {
        out[pos..pos + data.len()].copy_from_slice(&data);
    }
    for (i, v) in [1, file, va, va, size, size, 5, 4096]
        .iter()
        .copied()
        .enumerate()
    {
        put(&mut out, slot.at + 4 * i, v);
    }
    put(&mut out, rw.at + 20, mem_end - rw.range.va);
    out.resize(file as usize, 0);
    out.extend_from_slice(&code);
    // Parse the published shape through the installed-image path as a postcondition.
    apply(feature, soname, &out, payload)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{env, fs, path::Path};
    #[test]
    fn firmware_recipes_relocate_and_reapply() {
        let Ok(stock) = env::var("DANPUNG_TEST_STOCK") else {
            return;
        };
        let plans = env::var("DANPUNG_NATIVE_PLANS").expect("source-built test features");
        for (id, r, expected) in [
            (
                "carplay-core",
                &fingerprints::CORE,
                "b15aa280387f2a050fd7febf60ba17d575f3c05806d7182770bb9b9a5be1eece",
            ),
            (
                "iap2-session",
                &fingerprints::IAP2,
                "52a66cdb3416924264c359d564c8fa876324efff2efd9e2884972835e63399ef",
            ),
        ] {
            let before = fs::read(Path::new(&stock).join("lib").join(r.soname)).unwrap();
            let payload = fs::read(Path::new(&plans).join(id).join("feature.bin")).unwrap();
            let first =
                apply(id, r.soname, &before, &payload).unwrap_or_else(|why| panic!("{id}: {why}"));
            if let Ok(out) = env::var("DANPUNG_TEST_OUT") {
                fs::write(Path::new(&out).join(r.soname), &first).unwrap();
            }
            assert_eq!(hex(&sha256(&first)), expected);
            assert_eq!(apply(id, r.soname, &first, &payload).unwrap(), first);
            let mut shifted = before.clone();
            shifted.resize(shifted.len() + 8192, 0);
            let result = apply(id, r.soname, &shifted, &payload).unwrap();
            assert!(result.len() > first.len());
            assert_eq!(apply(id, r.soname, &result, &payload).unwrap(), result);
            let mut corrupt = payload.clone();
            corrupt[0] ^= 1;
            assert!(apply(id, r.soname, &before, &corrupt).is_err());
            let elf = Image::read(&before, r.soname).unwrap();
            let a = &r.anchors[0];
            let at = elf
                .section(a.section)
                .unwrap()
                .1
                .file(a.locate_with(&elf, fingerprints::IMPORTS).unwrap(), 4)
                .unwrap();
            let mut wrong = before.clone();
            wrong[at] ^= 1;
            assert!(apply(id, r.soname, &wrong, &payload).is_err());
            if id == "carplay-core" {
                let a = r.anchors.iter().find(|a| a.label == "setup").unwrap();
                let call = a.locate_with(&elf, fingerprints::IMPORTS).unwrap() - 4;
                let off = elf.section(".text").unwrap().1.file(call, 4).unwrap();
                let alternate = elf.plt["CFRelease"];
                let mut invalid = before.clone();
                invalid[off..off + 4].copy_from_slice(
                    &crate::thumb_branch::encode(
                        crate::thumb_branch::Kind::ArmCall,
                        call,
                        alternate,
                    )
                    .unwrap(),
                );
                assert!(apply(id, r.soname, &invalid, &payload).is_err());
            }
        }
    }
    #[test]
    fn thumb_range_and_alignment() {
        assert!(branch(0, 0x1000004, false).is_err());
        assert!(branch(0x1000004, 0, false).is_err());
        assert!(branch(1, 4, true).is_err());
        assert!(branch(4, 5, true).is_err());
        assert!(branch(0, 0x1000002, false).is_ok());
    }
}
