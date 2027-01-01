// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded JNI records. The caller owns the buffer for one invocation only.
//! Values are standard UTF-8 with a two-byte big-endian length, ffff = absent.
//! No Java references, heap allocation, IPC or persistent data in this codec.

use core::ffi::c_void;
use core::mem::MaybeUninit;
use d_kitkat_rt::jni::{JniEnv, JniLocalFrameGuard};

pub(super) struct Fields<'a>(&'a [u8]);

impl<'a> Fields<'a> {
    pub fn new(input: &'a [u8]) -> Self {
        Self(input)
    }
    pub fn take(&mut self) -> Option<Option<&'a str>> {
        let (n, rest) = self.0.split_first_chunk::<2>()?;
        let n = u16::from_be_bytes(*n);
        if n == u16::MAX {
            self.0 = rest;
            return Some(None);
        }
        let (value, rest) = rest.split_at_checked(usize::from(n))?;
        self.0 = rest;
        Some(Some(core::str::from_utf8(value).ok()?))
    }

    pub fn read<const N: usize>(bytes: &'a [u8]) -> Option<[Option<&'a str>; N]> {
        let mut fields = Self(bytes);
        let mut result = [None; N];
        for v in &mut result {
            *v = fields.take()?;
        }
        fields.empty().then_some(result)
    }

    pub fn empty(&self) -> bool {
        self.0.is_empty()
    }
}

pub(super) struct Output<'a> {
    dst: &'a mut [u8],
    n: usize,
}

impl<'a> Output<'a> {
    pub fn new(dst: &'a mut [u8]) -> Self {
        Self { dst, n: 0 }
    }

    pub fn bytes(&mut self, data: &[u8]) -> Option<()> {
        let end = self.n.checked_add(data.len())?;
        for (o, i) in self.dst.get_mut(self.n..end)?.iter_mut().zip(data) {
            *o = *i;
        }
        self.n = end;
        Some(())
    }

    pub fn set16(&mut self, at: usize, n: usize) -> Option<()> {
        let field = self.dst.get_mut(at..self.n)?.first_chunk_mut::<2>()?;
        *field = u16::try_from(n).ok()?.to_be_bytes();
        Some(())
    }

    pub fn int(&mut self, n: i32) -> Option<()> {
        self.bytes(&n.to_be_bytes())
    }

    pub fn field(&mut self, v: Option<&str>) -> Option<()> {
        if let Some(value) = v {
            self.bytes(&u16::try_from(value.len()).ok()?.to_be_bytes())?;
            self.bytes(value.as_bytes())
        } else {
            self.bytes(&u16::MAX.to_be_bytes())
        }
    }

    pub fn slice(&self) -> &[u8] {
        self.dst.get(..self.n).unwrap_or_default()
    }
}

fn dispatch(op: i32, a: i32, b: i32, c: i32, input: &[u8], out: &mut Output) -> Option<()> {
    match op {
        865 if b==0 && c==0 => super::iap_handoff::record(a,input,out),
        302 if c == 0 => super::map_actions::destination(a, input.get(..usize::try_from(b).ok()?)?, out),
        307 if input.is_empty() && c == 0 => out.bytes(super::map_actions::hello(a, b)?),
        306 if b == 0 && c == 0 && super::map_actions::lease(a,input) => out.int(1),
        400..=439 => super::provider::packet(op, a, b, c, input, out),
        440..=449 => super::start_session::packet(op, a, b, c, input, out),
        450..=453 => super::appearance::packet(op,a,b,input,out),
        454 | 455 => super::appearance::sample(op,a,b,c,input,out),
        730 if c==0 => super::cp_guard::history(a,b,input,out),
        732 => super::cp_guard::mutate(a,b,c,input,out),
        733 if input.is_empty() => super::cp_guard::marker(a,b,c,out),
        731 => {
            use d_common::screen::{inspect, seed, Sample};
            let nonce = (i64::from(b) << 32) | i64::from(a as u32);
            match c {
                0 if input.is_empty() => out.bytes(&seed(nonce)?),
                1 | 2 => match inspect(input, nonce)? {
                    Sample::Torn if c == 1 => out.int(0),
                    Sample::Torn => None,
                    Sample::Stable(offer, stream, flags) => {
                        out.int(offer)?;
                        out.int(stream)?;
                        out.int(flags)
                    }
                },
                _ => None,
            }
        }
        500..=502 => super::cp_starts::packet(op,input,out),
        710 if c == 0 && super::tbt_binder::valid(a,b,input) => out.int(1),
        711 => out.int(i32::from(super::tbt_turn::project_round(a, b, c, Fields::read(input)?))),
        712 if b == 0 && c == 0 => super::tbt_binder::header(a, input, out),
        713 => super::tbt_binder::answer(a, b, c, input, out),
        700..=706 if c == 0 => super::pattern::packet(op, a, b, input, out),
        _ => None,
    }
}

// Each Java field has a u16 code-unit count (0xffff means missing).
// The byte entry and the text entry share one bounded UTF-8 format.
// Read a pair together even across JNI regions. Keep no Java objects.
fn wide_payload(view: &d_kitkat_rt::jni::CharArray<'_>, out: &mut Output) -> Option<()> {
    let len = view.length();
    if !(0..=8192).contains(&len) {
        return None;
    }
    let mut buf = [MaybeUninit::uninit(); 256];
    let mut offset = 0i32;
    let mut left = 0usize;
    let mut fields = 0usize;
    let mut length_at = 0usize;
    while offset < len {
        let take = (len.saturating_sub(offset) as usize).min(buf.len());
        let mut chunk = &*view.read(offset, buf.get_mut(..take)?).ok()?;
        offset = offset.checked_add(take as i32)?;
        while !chunk.is_empty() {
            if left == 0 {
                let (&size, rest) = chunk.split_first()?;
                chunk = rest;
                fields = fields.checked_add(1)?;
                if fields > 512 {
                    return None;
                }
                length_at = out.n;
                out.bytes(&size.to_be_bytes())?;
                if size == 0 || size == u16::MAX {
                    continue;
                }
                left = usize::from(size);
                // Reject a truncated field before retaining a high surrogate
                // at the end of a region. That unit must have a successor.
                let unread = len.checked_sub(offset)? as usize;
                if left > chunk.len().checked_add(unread)? {
                    return None;
                }
            }
            let mut used = left.min(chunk.len());
            if left > used && chunk.last().is_some_and(|u| (0xd800..=0xdbff).contains(u)) {
                used = used.checked_sub(1)?;
                offset = offset.checked_sub(1)?;
                chunk = chunk.get(..used)?;
            }
            let (part, rest) = chunk.split_at_checked(used)?;
            chunk = rest;
            if part.iter().all(|u| *u < 128) {
                let end = out.n.checked_add(used)?;
                for (o, u) in out.dst.get_mut(out.n..end)?.iter_mut().zip(part) {
                    *o = *u as u8;
                }
                out.n = end;
            } else {
                for point in core::char::decode_utf16(part.iter().copied()) {
                    let mut scratch = [0u8; 4];
                    out.bytes(point.unwrap_or('?').encode_utf8(&mut scratch).as_bytes())?;
                }
            }
            left = left.checked_sub(used)?;
            if left == 0 {
                let n = out.n.checked_sub(length_at)?.checked_sub(2)?;
                out.dst
                    .get_mut(length_at..)?
                    .first_chunk_mut::<2>()?
                    .copy_from_slice(&(n as u16).to_be_bytes());
            }
        }
    }
    (left == 0).then_some(())
}

#[inline(never)]
fn wide_dispatch(
    frame: JniLocalFrameGuard<'_>,
    view: &d_kitkat_rt::jni::CharArray<'_>,
    bytes: &mut [u8],
    op: i32,
    a: i32,
    b: i32,
    c: i32,
) -> Option<*mut c_void> {
    let mut fields = Output::new(bytes);
    wide_payload(view, &mut fields)?;
    let mut result = [0; 2048];
    let mut out = Output::new(&mut result);
    dispatch(op, a, b, c, fields.slice(), &mut out)?;
    frame.return_bytes(out.slice()).ok()
}

#[inline(never)]
fn wide_large(
    frame: JniLocalFrameGuard<'_>,
    view: &d_kitkat_rt::jni::CharArray<'_>,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
) -> Option<*mut c_void> {
    wide_dispatch(frame, view, &mut [0; 8192], op, a, b, c)
}

pub(super) extern "system" fn encode_fields(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: *mut c_void,
) -> *mut c_void {
    let run = || -> Option<*mut c_void> {
        // SAFETY: the current JNI frame lives until the callback returns.
        let frame = unsafe { JniLocalFrameGuard::push(env) }.ok()?;
        // SAFETY: nativeFields borrows its char[] argument for this call.
        let view = unsafe { d_kitkat_rt::jni::CharArray::open(&env, data) }.ok()?;
        // The worst case is three bytes per UTF-16 unit. A length word
        // needs only two. Leave the large scratch off the common stack.
        if view.length() <= 128 {
            wide_dispatch(frame, &view, &mut [0; 384], op, a, b, c)
        } else {
            wide_large(frame, &view, op, a, b, c)
        }
    };
    run().unwrap_or(core::ptr::null_mut())
}

pub(super) extern "system" fn packet(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: *mut c_void,
) -> *mut c_void {
    let run = || -> Option<*mut c_void> {
        // SAFETY: nativePacket receives a byte[] in the caller's JNI frame. All
        // borrows end here, including early returns after a rejected read.
        let (frame, bytes) = unsafe { JniLocalFrameGuard::with_bytes(&env, data) }.ok()?;
        let mut buf = [MaybeUninit::uninit(); 8192];
        let mut result = [0; 2048];
        let mut out = Output::new(&mut result);
        dispatch(op, a, b, c, bytes.read_all(&mut buf).ok()?, &mut out)?;
        frame.return_bytes(out.slice()).ok()
    };
    run().unwrap_or(core::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn absent_empty_korean_and_truncation() {
        let mut v = [0; 16];
        let mut r = Output::new(&mut v);
        r.field(None).unwrap();
        r.field(Some("")).unwrap();
        r.field(Some("단풍")).unwrap();
        let bytes = r.slice();
        assert_eq!(
            Fields::read::<3>(bytes),
            Some([None, Some(""), Some("단풍")])
        );
        for n in 0..bytes.len() {
            assert_eq!(Fields::read::<3>(&bytes[..n]), None);
        }
        assert!(Fields::read::<2>(bytes).is_none());
        assert!(Fields::read::<1>(&[0, 1, 0xff]).is_none());
        assert_eq!(r.field(Some("01234567")), None);
    }
}
