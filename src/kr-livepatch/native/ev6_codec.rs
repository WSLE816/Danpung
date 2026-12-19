//! The five reviewed EV6 CarPlay converter exports. All other codecs keep their own ABI.
#[path = "audio_provider.rs"]
mod provider;
use provider::{Provider, BAD_ELF, UNQUALIFIED};
#[path = "thumb_branch.rs"]
pub(crate) mod thumb;
use thumb::Kind;

const UTILS: &str = "libCarPlayUtils.so";
const WIDTHS: [usize; 5] = [232, 8, 8, 8, 8];
// The independently reviewed exported functions, excluding surrounding functions and alignment.
const STUB_SHA: [&str; 5] = [
    "726f7ff8648af126bfa5416890883971d276347ec0a66a2b4cada8de4c197dc9",
    "257a9a5e9233e93e18b733f241e3b179ce61df597c0efa0ee1bf415d54180102",
    "97c048722a0ba17bff9d7680b5c3274fbcee905099b5e42aad27a081ddad2878",
    "4d04fd7e6afe523c006c79ecc9de7ea26b2b1cb4c5d34eaa3be18ebf89e7eb9a",
    "460ceeb718607623581b4dc67227d5e82630e357d63f5f14e8a6165f3c16059c",
];
// Unchanged suffixes distinguish an already-ported function from an unrelated forwarder.
const TAIL_SHA: [&str; 5] = [
    "04527bcaa8f6d214125f81cb14291eb1c158d1ab2b3f1ba7d93374dcf3e02694",
    "f2ab2b9950357192dd9e569563dec7fb736020020645e3af3f9c9ea9b02bfbcb",
    "6700970e7b0be3ec605a1edf141f146eac6e597e3575dc09c3fa7f79291d8dfb",
    "ba815fd9f49fc5e190d215275ad5226782bdb2c1fc12ead20484f1a2aea76a02",
    "c97c91e750fc166fa03e85defad9caf20731cbe8c5b6052f357788fddf0121f7",
];
const HELPER_SHA: &str = "09acc85743752f7a39f0f3e4521e890fe4febe66290666fdb3fa60fcf3fe081d";
// 이전에 설치한 단풍 소유 어댑터를 교체할 때만 사용한다. 새 ZIP은 HELPER_SHA만 허용한다.
const PREVIOUS_HELPER_SHA: &str =
    "751d0ae8c85d1479c76f0c0fef7216e11cef3bedf5bf39ac74b575f53b4e4236";
const FRAGMENTS_SHA: &str = "25da6f86df00dd8ce392f8977dbaa8122cdf2cb8e7560af4a2f9d062513360b0";
const FRAGMENTS: &[u8] = include_bytes!("../../ev6aac/prebuilt/converter.bin");
// For each word in the literal pool, the ADD Rd,PC consuming that literal,
// relative to its own exported function. Neither function nor pool virtual addresses are pinned.
const LITERAL_USERS: [&[u16]; 5] = [
    &[0x8, 0x80, 0x102, 0x10e, 0x110, 0x140, 0x14a, 0x148],
    &[0x6, 0x32, 0x38, 0x3a],
    &[0x6, 0x28, 0x30, 0x2e],
    &[
        0x6, 0x66, 0x82, 0x84, 0x8a, 0xae, 0xd4, 0xf0, 0xf8, 0xf6, 0x102, 0x11e, 0x120, 0x126,
        0x14e, 0x154, 0x156, 0x160, 0x17c, 0x182, 0x184, 0x1aa, 0x1b0, 0x1b2,
    ],
    &[
        0x6, 0x5e, 0x8a, 0xa6, 0xac, 0xae, 0xb8, 0xd4, 0xda, 0xdc, 0xe6, 0x102, 0x108, 0x10a,
        0x114, 0x130, 0x136, 0x138, 0x162, 0x168, 0x16a, 0x188, 0x18e, 0x190,
    ],
];

fn digest(data: &[u8]) -> String {
    crate::hex(&crate::assembly_slots::sha256(data))
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Converter {
    BuiltIn,
    Original,
    Forwarded,
}

fn stub_signature(
    provider: &Provider,
    imports: &[u32; 6],
    object: u32,
    index: usize,
    base: u32,
    body: &[u8],
    cut: usize,
) -> Result<String, i32> {
    let users = *LITERAL_USERS.get(index).ok_or(UNQUALIFIED)?;
    let pool = body.len().checked_sub(4 * users.len()).ok_or(BAD_ELF)?;
    if body.len() > 4096 || cut > pool {
        return Err(UNQUALIFIED);
    }
    let mut code = body[cut..pool].to_vec();
    let mut refs = Vec::new();
    let mut at = 0;
    while at < code.len() {
        let h = u16::from_le_bytes(*code.get(at..).and_then(<[_]>::first_chunk).ok_or(BAD_ELF)?);
        if h >> 11 < 0b11101 {
            at += 2;
            continue;
        }
        let slot = code.get_mut(at..).and_then(<[_]>::first_chunk_mut::<4>).ok_or(BAD_ELF)?;
        let pc = base.checked_add((cut + at) as u32).ok_or(BAD_ELF)?;
        if let Some((kind, dest)) = thumb::decode(pc, *slot) {
            if kind != Kind::ArmCall {
                return Err(UNQUALIFIED);
            }
            let target = imports.iter().position(|&x| x == dest).ok_or(UNQUALIFIED)?;
            refs.extend_from_slice(provider::CODEC_IMPORTS[target].as_bytes());
            refs.push(0);
            slot.fill(0);
        }
        at += 4;
    }
    for (word, &user) in body[pool..].as_chunks::<4>().0.iter().zip(users) {
        let pc = base.checked_add(u32::from(user) + 4).ok_or(BAD_ELF)?;
        let address = pc.wrapping_add(u32::from_le_bytes(*word));
        if address == object {
            refs.push(b'O');
        } else {
            refs.push(b'S');
            refs.extend_from_slice(provider.literal_string(address)?);
        }
    }
    code.extend(refs);
    Ok(digest(&code))
}

fn bind_branch(piece: &mut [u8], base: u32, at: usize, kind: Kind, dest: u32) -> Result<(), i32> {
    let source = base.checked_add(at as u32).ok_or(BAD_ELF)?;
    let slot = piece.get_mut(at..at + 4).ok_or(BAD_ELF)?;
    let before: [u8; 4] = (*slot).try_into().map_err(|_| BAD_ELF)?;
    // The source is a signed prototype. Its original branch may be out of range
    // from this image, so decode its class at the prototype address.
    if thumb::decode(0x01000000, before).map(|x| x.0) != Some(kind) {
        return Err(BAD_ELF);
    }
    let bytes = thumb::encode(kind, source, dest).ok_or(UNQUALIFIED)?;
    if thumb::decode(source, bytes) != Some((kind, dest)) {
        return Err(UNQUALIFIED);
    }
    slot.copy_from_slice(&bytes);
    Ok(())
}

/// Audit and installation use the same five-window comparison. An auditor
/// need not retain edit buffers. An installer may only use them after Ok.
pub(crate) fn inspect(
    input: &[u8],
    packed: &[u8],
    mut collect: impl FnMut(usize, Vec<u8>),
) -> Result<Converter, i32> {
    if digest(packed) != FRAGMENTS_SHA {
        return Err(UNQUALIFIED);
    }
    let provider = Provider::read(input, UTILS)?;
    if provider.exports(provider::UTILS).is_ok() {
        return Ok(Converter::BuiltIn);
    }
    let mut locations = [(0u32, 0usize); 5];
    let mut windows = [(0u32, 0usize); 5];
    for (i, loc) in locations.iter_mut().enumerate() {
        let (tagged, size) = provider.function(provider::UTILS[i].0)?;
        let va = tagged & !1;
        if tagged & 1 == 0 || size < WIDTHS[i] || (i == 0 && va & 3 != 0) {
            return Err(UNQUALIFIED);
        }
        *loc = (va, size);
        windows[i] = (va, WIDTHS[i]);
    }
    for (i, &(a, n)) in locations.iter().enumerate() {
        for &(b, m) in &locations[..i] {
            if u64::from(a) < u64::from(b) + m as u64 && u64::from(b) < u64::from(a) + n as u64 {
                return Err(UNQUALIFIED);
            }
        }
    }
    let imports = provider.codec_imports(&windows)?;
    let log_object = provider.converter_log_object()?;
    let mut parts = packed;
    let mut original = None;
    for (i, &(va, size)) in locations.iter().enumerate() {
        let n = WIDTHS[i];
        if parts.len() < n + 2 || u16::from_le_bytes([parts[0], parts[1]]) as usize != n {
            return Err(BAD_ELF);
        }
        let mut piece = parts[2..n + 2].to_vec();
        parts = &parts[n + 2..];
        if i == 0 {
            // .t_new owns the PC-relative strings and names; its two external calls go through ARM PLT.
            bind_branch(&mut piece, va, 10, Kind::ArmCall, imports[0])?;
            bind_branch(&mut piece, va, 24, Kind::ArmCall, imports[1])?;
        } else {
            bind_branch(
                &mut piece,
                va,
                4,
                Kind::Jump,
                locations[0].0.checked_add(4).ok_or(BAD_ELF)?,
            )?;
        }
        let (file, body) = provider.executable(va, size)?;
        let old = body[..n] != piece;
        let (skip, expected) = if old {
            (0, STUB_SHA[i])
        } else {
            (n, TAIL_SHA[i])
        };
        if stub_signature(&provider, &imports, log_object, i, va, body, skip)? != expected {
            return Err(UNQUALIFIED);
        }
        if original
            .replace(old)
            .is_some_and(|previous| previous != old)
        {
            return Err(UNQUALIFIED);
        }
        if old { collect(file, piece); }
    }
    if !parts.is_empty() {
        return Err(BAD_ELF);
    }
    Ok(if original.ok_or(BAD_ELF)? {
        Converter::Original
    } else {
        Converter::Forwarded
    })
}

pub(crate) fn provider_name(role: &str) -> Option<&'static str> {
    Some(match role {
        "utils" | "utils-ev6-stub" | "utils-ev6-forwarded" => UTILS,
        "opus" => "libopus.so",
        "fdk-soft" => "libstagefright_soft_aacdec.so",
        "fdk-bt" => "libbt-codec_aac_dec.so",
        "ev6-helper" | "ev6-previous" => "libev6aac.so",
        _ => return None,
    })
}

pub(crate) fn audit_data(role: &str, data: &[u8]) -> Result<(), i32> {
    if matches!(role, "utils-ev6-stub" | "utils-ev6-forwarded") {
        let expected = if role == "utils-ev6-stub" { Converter::Original } else { Converter::Forwarded };
        return (inspect(data, FRAGMENTS, |_, _| {})? == expected)
            .then_some(()).ok_or(UNQUALIFIED);
    }
    let p = Provider::read(data, provider_name(role).ok_or(2)?)?;
    match role {
        "utils" => p.exports(provider::UTILS),
        "opus" => p.exports(provider::OPUS),
        "fdk-soft" | "fdk-bt" => p.exports(&provider::UTILS[5..]),
        "ev6-helper" | "ev6-previous" => {
            let expected = if role == "ev6-previous" {
                PREVIOUS_HELPER_SHA
            } else {
                HELPER_SHA
            };
            if crate::hex(&crate::assembly_slots::sha256(data)) != expected {
                return Err(UNQUALIFIED);
            }
            for (name, _) in &provider::UTILS[..5] {
                p.function(&format!("ev6_{name}"))?;
            }
            Ok(())
        }
        _ => Err(2),
    }
}
