//! Bind the V039 playback worker's PCM configuration and diagnostic calls.
//! Relative Thumb references and the BSS base come from the input image.
use super::{half, inside, overlaps, plt_got, string, transfer, word, Call, Elf};
pub(super) const SIZE: usize = 776;
pub(super) const DIGEST: [u8; 32] = [
    0xc0, 0x27, 0x64, 0xf7, 0x10, 0x39, 0x6c, 0xb6, 0x2e, 0x28, 0x3f, 0x7e, 0x47, 0x89, 0xb2, 0x2d,
    0xbf, 0x2d, 0x87, 0xeb, 0x45, 0xf7, 0x73, 0x8a, 0xf5, 0x97, 0x0a, 0xd1, 0x0b, 0x0f, 0xb1, 0xa8,
];

fn symbol(e: &Elf, data: &[u8], wanted: &[u8]) -> Option<(u64, u64, u64, u64)> {
    let names = e.strings.bytes(data)?;
    let mut found = None;
    for (i, s) in e.sym.bytes(data)?.as_chunks::<16>().0.iter().enumerate() {
        if string(names, word(s, 0)?)? != wanted {
            continue;
        }
        if s[12] != 0x12 || s[13] & 3 != 0 || found.is_some() {
            return None;
        }
        found = Some((i as u64, word(s, 4)?, word(s, 8)?, half(s, 14)?));
    }
    found
}

fn imported(e: &Elf, data: &[u8], name: &[u8]) -> Option<u64> {
    let (idx, _, _, sh) = symbol(e, data, name)?;
    if sh != 0 {
        return None;
    }
    let mut reloc = e
        .relplt
        .bytes(data)?
        .as_chunks::<8>().0.iter()
        .filter(|&r| word(r, 4) == Some(idx << 8 | 22));
    let got = word(reloc.next()?, 0)?;
    if reloc.next().is_some() {
        return None;
    }
    let code = e.plt.bytes(data)?;
    let mut candidates = (0..code.len().checked_sub(11)?)
        .step_by(4)
        .filter(|off| plt_got(code, *off, e.plt.va + *off as u64) == Some(got));
    let address = e.plt.va + candidates.next()? as u64;
    candidates.next().is_none().then_some(address)
}

// Reserve twelve loader-zeroed bytes past the original allocated data. Both
// original and reapplied images must have the exact same section boundary.
fn shared_data(e: &Elf, data: &[u8], out: &mut [u8], patched: bool) -> Option<u64> {
    let rw = e.programs[e.rw];
    let mut bss = e.sections.iter().filter(|s| {
        s.kind == 8 && s.flags & 3 == 3 && s.len != 0 && inside(s.va, s.len, rw.va, rw.mem_size)
    });
    let s = bss.next()?;
    let base = s.va + s.len;
    if bss.next().is_some()
        || base % 4 != 0
        || rw.va + rw.file_size > s.va
        || rw.va + rw.mem_size != base + if patched { 12 } else { 0 }
        || (base - 1) >> 12 != (base + 11) >> 12
        || e.sections
            .iter()
            .any(|s| s.flags & 2 != 0 && overlaps(base, 12, s.va, s.len))
        || e.programs
            .iter()
            .enumerate()
            .any(|(i, p)| i != e.rw && overlaps(base, 12, p.va, p.mem_size))
    {
        return None;
    }
    e.check_relocations(data, e.rel, false)?;
    if !patched {
        let ph = (word(out, 28)? as usize).checked_add(e.rw.checked_mul(32)?)?;
        out.get_mut(ph + 20..ph + 24)?
            .copy_from_slice(&((rw.mem_size + 12) as u32).to_le_bytes());
    }
    Some(base)
}

fn one(body: &[u8], pattern: &[u8]) -> bool {
    body.windows(pattern.len())
        .enumerate()
        .filter(|(i, b)| i % 2 == 0 && *b == pattern)
        .count()
        == 1
}

pub(super) fn instrument(
    e: &Elf,
    data: &[u8],
    out: &mut [u8],
    va: u64,
    prototype: &[u8],
    patched: bool,
) -> Option<Vec<u8>> {
    let (_, start, size, sh) = symbol(e, data, b"TccCarPlayAudioTinyALSA_ThreadPlayback")?;
    if start & 1 == 0 || sh != e.text.idx || size % 2 != 0 {
        return None;
    }
    let start = start - 1;
    let off = e.text.file(start, size)?;
    let body = data.get(off..off + size as usize)?;
    // Stack usage (36+8+124), context register, type and retry index must hold.
    // The type is cross-checked against both the OEM 101 dispatch and GetDevice argument.
    if body.get(4..8)? != [0x2d, 0xed, 0x02, 0x8b]
        || !one(body, &[0x9f, 0xb0, 0xdf, 0xf8])
        || !one(body, &[0x04, 0x46, 0x1d, 0x91])
        || !one(
            body,
            &[0x1f, 0xb0, 0xbd, 0xec, 0x02, 0x8b, 0xbd, 0xe8, 0xf0, 0x8f],
        )
        || !one(body, &[0xe3, 0x6c, 0x23, 0xf0, 0x02, 0x01])
        || !one(body, &[0x65, 0x2b])
        // The original mono buffer calculation already requires Thumb UDIV.
        || !one(body, &[0xb3, 0xfb, 0xf0, 0xfa])
        || !one(body, &[0x21, 0x6d, 0x00, 0x22, 0xe0, 0x6c])
    {
        return None;
    }
    let pcm = imported(e, data, b"pcm_write")?;
    let tick = imported(e, data, b"UpTicks")?;
    let prop = imported(e, data, b"property_set")?;
    let open = imported(e, data, b"pcm_open")?;
    let ready = imported(e, data, b"pcm_is_ready")?;
    let close = imported(e, data, b"pcm_close")?;
    let size_call = imported(e, data, b"pcm_get_buffer_size")?;
    // Bind the unique open(card=0, device, flags=4, &stream.config) site,
    // its original readiness check, and the transfer length consumer.
    let find = |prefix: &[u8], suffix: &[u8]| -> Option<usize> {
        let mut sites = (prefix.len()..=body.len().checked_sub(4+suffix.len())?).step_by(2)
            .filter(|&i| &body[i-prefix.len()..i] == prefix && &body[i+4..i+4+suffix.len()] == suffix);
        let i = sites.next()?;
        sites.next().is_none().then_some(i)
    };
    let o = find(&[4,0x22,1,0x46,0x43,0x46,0,0x20], &[6,0x46,0x10,0xb1])?;
    let s = find(&[0x30,0x46], &[0xe7,0x6b,0x80,0x46,1,0x2f,0x60,0x6e])?;
    if body.get(o.checked_sub(22)?..o-12)? != [4,0xf1,0x54,8,0x21,0x6d,0,0x22,0xe0,0x6c]
        || !transfer(body, o+8, start+o as u64+8, Call::Arm, ready)
        || !transfer(body, o+28, start+o as u64+28, Call::Arm, close)
    {
        return None;
    }
    for (site, target, entry) in [(o,open,0x230),(s,size_call,0x2ee)] {
        let from = start+site as u64;
        let (kind, expected) = if patched { (Call::Thumb,va+entry) } else { (Call::Arm,target) };
        if !transfer(body,site,from,kind,expected) {return None;}
        out.get_mut(off+site..off+site+4)?.copy_from_slice(&Call::Thumb.encode(from,va+entry)?);
    }
    let pre = [0x4f, 0xf0, 0x00, 0x0b, 0x30, 0x46, 0x29, 0x46, 0x42, 0x46];
    let mut writes = (10..body.len().checked_sub(24)?).step_by(2).filter(|&i| {
        body[i - 10..i] == pre
            && half(body, i + 4).is_some_and(|v| v & 0xfd07 == 0xb100)
            && body[i + 6..i + 12] == [0xd9, 0xf8, 0, 0x20, 0x5a, 0x2a]
            && body[i + 14..i + 24] == [0x0b, 0xf1, 1, 0x0b, 0xbb, 0xf1, 2, 0x0f, 0xf0, 0xd1]
    });
    let w = writes.next()?;
    if writes.next().is_some() {
        return None;
    }
    if patched {
        if !transfer(body, 0, start, Call::Jump, va)
            || !transfer(body, w, start + w as u64, Call::Thumb, va + 0x58)
        {
            return None;
        }
    } else if body.get(..4)? != [0x2d, 0xe9, 0xf0, 0x4f]
        || !transfer(body, w, start + w as u64, Call::Arm, pcm)
    {
        return None;
    }
    let mut fragment = prototype.to_vec();
    let base = shared_data(e, data, out, patched)?;
    for (i, target, kind) in [
        (0x54, start + 4, Call::Jump),
        (0x64, pcm, Call::Arm),
        (0x72, pcm, Call::Arm),
        (0x7e, tick, Call::Arm),
        (0x1e8, prop, Call::Arm),
        (0x298, open, Call::Arm),
        (0x2a0, ready, Call::Arm),
        (0x2b6, size_call, Call::Arm),
        (0x2cc, close, Call::Arm),
        (0x2e4, open, Call::Arm),
        (0x300, size_call, Call::Arm),
    ] {
        fragment[i..i + 4].copy_from_slice(&kind.encode(va + i as u64, target)?);
    }
    fragment[0x14c..0x150].copy_from_slice(
        &(base as u32)
            .wrapping_sub((va + 0x14a) as u32)
            .to_le_bytes(),
    );
    out.get_mut(off..off + 4)?
        .copy_from_slice(&Call::Jump.encode(start, va)?);
    out.get_mut(off + w..off + w + 4)?
        .copy_from_slice(&Call::Thumb.encode(start + w as u64, va + 0x58)?);
    Some(fragment)
}
