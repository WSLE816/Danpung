// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 상수 시간 `#![no_std]` RFC 8439 ChaCha20-Poly1305 AEAD 및 AirPlay DataStream 프레이밍.

use core::{
    hint::black_box,
    ptr::write_volatile,
    sync::atomic::{compiler_fence, Ordering},
};

/// AirPlay DataStream 단일 암호 프레임의 최대 평문 길이(16 KiB).
pub const MAX_PAYLOAD: usize = 0x4000;
/// Poly1305 인증 태그 바이트 길이.
pub const TAG_BYTES: usize = 16;
/// AirPlay DataStream 프레임의 리틀엔디언 길이 헤더 바이트 수.
pub const HEADER_BYTES: usize = 2;
/// 단일 AirPlay DataStream 암호 프레임의 최대 바이트 길이(`2 + 0x4000 + 16`).
pub const MAX_FRAME: usize = HEADER_BYTES + MAX_PAYLOAD + TAG_BYTES;

#[inline]
fn volatile_zero_slice(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        // SAFETY: the byte is exclusively owned for the wipe.
        unsafe { write_volatile(b, 0) };
    }
    compiler_fence(Ordering::SeqCst);
}

#[inline]
fn counter_nonce(nonce_counter: u64) -> [u8; 12] {
    let [c0, c1, c2, c3, c4, c5, c6, c7] = nonce_counter.to_le_bytes();
    [0, 0, 0, 0, c0, c1, c2, c3, c4, c5, c6, c7]
}

#[inline]
fn key_words(key: &[u8; 32]) -> [u32; 8] {
    let [
        k0, k1, k2, k3, k4, k5, k6, k7,
        k8, k9, k10, k11, k12, k13, k14, k15,
        k16, k17, k18, k19, k20, k21, k22, k23,
        k24, k25, k26, k27, k28, k29, k30, k31,
    ] = *key;
    [
        u32::from_le_bytes([k0, k1, k2, k3]),
        u32::from_le_bytes([k4, k5, k6, k7]),
        u32::from_le_bytes([k8, k9, k10, k11]),
        u32::from_le_bytes([k12, k13, k14, k15]),
        u32::from_le_bytes([k16, k17, k18, k19]),
        u32::from_le_bytes([k20, k21, k22, k23]),
        u32::from_le_bytes([k24, k25, k26, k27]),
        u32::from_le_bytes([k28, k29, k30, k31]),
    ]
}

#[inline]
fn nonce_words(nonce: &[u8; 12]) -> [u32; 3] {
    let [n0, n1, n2, n3, n4, n5, n6, n7, n8, n9, n10, n11] = *nonce;
    [
        u32::from_le_bytes([n0, n1, n2, n3]),
        u32::from_le_bytes([n4, n5, n6, n7]),
        u32::from_le_bytes([n8, n9, n10, n11]),
    ]
}

#[inline(always)]
fn quarter_round(a: &mut u32, b: &mut u32, c: &mut u32, d: &mut u32) {
    *a = a.wrapping_add(*b);
    *d = (*d ^ *a).rotate_left(16);
    *c = c.wrapping_add(*d);
    *b = (*b ^ *c).rotate_left(12);
    *a = a.wrapping_add(*b);
    *d = (*d ^ *a).rotate_left(8);
    *c = c.wrapping_add(*d);
    *b = (*b ^ *c).rotate_left(7);
}

fn chacha20_block(key: &[u32; 8], counter: u32, nonce: &[u32; 3]) -> [u8; 64] {
    let [kw0, kw1, kw2, kw3, kw4, kw5, kw6, kw7] = *key;
    let [nw0, nw1, nw2] = *nonce;
    let s0 = 0x6170_7865_u32;
    let s1 = 0x3320_646e_u32;
    let s2 = 0x7962_2d32_u32;
    let s3 = 0x6b20_6574_u32;

    let (
        mut x0,
        mut x1,
        mut x2,
        mut x3,
        mut x4,
        mut x5,
        mut x6,
        mut x7,
        mut x8,
        mut x9,
        mut x10,
        mut x11,
        mut x12,
        mut x13,
        mut x14,
        mut x15,
    ) = (
        s0, s1, s2, s3, kw0, kw1, kw2, kw3, kw4, kw5, kw6, kw7, counter, nw0, nw1, nw2,
    );

    for _ in 0..10 {
        quarter_round(&mut x0, &mut x4, &mut x8, &mut x12);
        quarter_round(&mut x1, &mut x5, &mut x9, &mut x13);
        quarter_round(&mut x2, &mut x6, &mut x10, &mut x14);
        quarter_round(&mut x3, &mut x7, &mut x11, &mut x15);

        quarter_round(&mut x0, &mut x5, &mut x10, &mut x15);
        quarter_round(&mut x1, &mut x6, &mut x11, &mut x12);
        quarter_round(&mut x2, &mut x7, &mut x8, &mut x13);
        quarter_round(&mut x3, &mut x4, &mut x9, &mut x14);
    }

    let words = [
        x0.wrapping_add(s0),
        x1.wrapping_add(s1),
        x2.wrapping_add(s2),
        x3.wrapping_add(s3),
        x4.wrapping_add(kw0),
        x5.wrapping_add(kw1),
        x6.wrapping_add(kw2),
        x7.wrapping_add(kw3),
        x8.wrapping_add(kw4),
        x9.wrapping_add(kw5),
        x10.wrapping_add(kw6),
        x11.wrapping_add(kw7),
        x12.wrapping_add(counter),
        x13.wrapping_add(nw0),
        x14.wrapping_add(nw1),
        x15.wrapping_add(nw2),
    ];

    let mut out = [0u8; 64];
    let (chunks, _) = out.as_chunks_mut::<4>();
    for (chunk, word) in chunks.iter_mut().zip(words) {
        *chunk = word.to_le_bytes();
    }
    out
}

fn chacha20_xor_in_place(key: &[u32; 8], mut counter: u32, nonce: &[u32; 3], buf: &mut [u8]) {
    for chunk in buf.chunks_mut(64) {
        let mut ks = chacha20_block(key, counter, nonce);
        counter = counter.wrapping_add(1);
        for (dst, &k) in chunk.iter_mut().zip(ks.iter()) {
            *dst ^= k;
        }
        volatile_zero_slice(&mut ks);
    }
}

fn chacha20_xor_into(
    key: &[u32; 8],
    mut counter: u32,
    nonce: &[u32; 3],
    src: &[u8],
    dst: &mut [u8],
) {
    for (src_chunk, dst_chunk) in src.chunks(64).zip(dst.chunks_mut(64)) {
        let mut ks = chacha20_block(key, counter, nonce);
        counter = counter.wrapping_add(1);
        for ((d, &s), &k) in dst_chunk.iter_mut().zip(src_chunk.iter()).zip(ks.iter()) {
            *d = s ^ k;
        }
        volatile_zero_slice(&mut ks);
    }
}

/// 5×26비트 limb 기반 상수 시간 Poly1305 상태(비밀 데이터 분기 0건).
struct Poly1305 {
    r0: u32,
    r1: u32,
    r2: u32,
    r3: u32,
    r4: u32,
    s1: u32,
    s2: u32,
    s3: u32,
    s4: u32,
    h0: u32,
    h1: u32,
    h2: u32,
    h3: u32,
    h4: u32,
    pad0: u32,
    pad1: u32,
    pad2: u32,
    pad3: u32,
}

impl Poly1305 {
    fn new(otk: &[u8; 32]) -> Self {
        let [
            b0, b1, b2, mut b3, mut b4, b5, b6, mut b7,
            mut b8, b9, b10, mut b11, mut b12, b13, b14, mut b15,
            p0, p1, p2, p3, p4, p5, p6, p7,
            p8, p9, p10, p11, p12, p13, p14, p15,
        ] = *otk;

        b3 &= 15;
        b7 &= 15;
        b11 &= 15;
        b15 &= 15;
        b4 &= 252;
        b8 &= 252;
        b12 &= 252;

        let t0 = u32::from_le_bytes([b0, b1, b2, b3]);
        let t1 = u32::from_le_bytes([b4, b5, b6, b7]);
        let t2 = u32::from_le_bytes([b8, b9, b10, b11]);
        let t3 = u32::from_le_bytes([b12, b13, b14, b15]);

        let r0 = t0 & 0x03ff_ffff;
        let r1 = ((t0 >> 26) | (t1 << 6)) & 0x03ff_ffff;
        let r2 = ((t1 >> 20) | (t2 << 12)) & 0x03ff_ffff;
        let r3 = ((t2 >> 14) | (t3 << 18)) & 0x03ff_ffff;
        let r4 = t3 >> 8;

        Self {
            r0,
            r1,
            r2,
            r3,
            r4,
            s1: r1.wrapping_mul(5),
            s2: r2.wrapping_mul(5),
            s3: r3.wrapping_mul(5),
            s4: r4.wrapping_mul(5),
            h0: 0,
            h1: 0,
            h2: 0,
            h3: 0,
            h4: 0,
            pad0: u32::from_le_bytes([p0, p1, p2, p3]),
            pad1: u32::from_le_bytes([p4, p5, p6, p7]),
            pad2: u32::from_le_bytes([p8, p9, p10, p11]),
            pad3: u32::from_le_bytes([p12, p13, p14, p15]),
        }
    }

    #[inline]
    fn block_17(&mut self, block: &[u8; 17]) {
        let [
            b0, b1, b2, b3, b4, b5, b6, b7,
            b8, b9, b10, b11, b12, b13, b14, b15,
            b16,
        ] = *block;

        let w0 = u32::from_le_bytes([b0, b1, b2, b3]);
        let w1 = u32::from_le_bytes([b4, b5, b6, b7]);
        let w2 = u32::from_le_bytes([b8, b9, b10, b11]);
        let w3 = u32::from_le_bytes([b12, b13, b14, b15]);
        let hi = u32::from(b16);

        let h0 = u64::from(self.h0.wrapping_add(w0 & 0x03ff_ffff));
        let h1 = u64::from(self.h1.wrapping_add(((w0 >> 26) | (w1 << 6)) & 0x03ff_ffff));
        let h2 = u64::from(self.h2.wrapping_add(((w1 >> 20) | (w2 << 12)) & 0x03ff_ffff));
        let h3 = u64::from(self.h3.wrapping_add(((w2 >> 14) | (w3 << 18)) & 0x03ff_ffff));
        let h4 = u64::from(self.h4.wrapping_add((w3 >> 8) | (hi << 24)));

        let r0 = u64::from(self.r0);
        let r1 = u64::from(self.r1);
        let r2 = u64::from(self.r2);
        let r3 = u64::from(self.r3);
        let r4 = u64::from(self.r4);
        let s1 = u64::from(self.s1);
        let s2 = u64::from(self.s2);
        let s3 = u64::from(self.s3);
        let s4 = u64::from(self.s4);

        let d0 = h0
            .wrapping_mul(r0)
            .wrapping_add(h1.wrapping_mul(s4))
            .wrapping_add(h2.wrapping_mul(s3))
            .wrapping_add(h3.wrapping_mul(s2))
            .wrapping_add(h4.wrapping_mul(s1));
        let d1 = h0
            .wrapping_mul(r1)
            .wrapping_add(h1.wrapping_mul(r0))
            .wrapping_add(h2.wrapping_mul(s4))
            .wrapping_add(h3.wrapping_mul(s3))
            .wrapping_add(h4.wrapping_mul(s2));
        let d2 = h0
            .wrapping_mul(r2)
            .wrapping_add(h1.wrapping_mul(r1))
            .wrapping_add(h2.wrapping_mul(r0))
            .wrapping_add(h3.wrapping_mul(s4))
            .wrapping_add(h4.wrapping_mul(s3));
        let d3 = h0
            .wrapping_mul(r3)
            .wrapping_add(h1.wrapping_mul(r2))
            .wrapping_add(h2.wrapping_mul(r1))
            .wrapping_add(h3.wrapping_mul(r0))
            .wrapping_add(h4.wrapping_mul(s4));
        let d4 = h0
            .wrapping_mul(r4)
            .wrapping_add(h1.wrapping_mul(r3))
            .wrapping_add(h2.wrapping_mul(r2))
            .wrapping_add(h3.wrapping_mul(r1))
            .wrapping_add(h4.wrapping_mul(r0));

        let mut c = d0 >> 26;
        let mut out0 = (d0 as u32) & 0x03ff_ffff;

        let d1c = d1.wrapping_add(c);
        c = d1c >> 26;
        let mut out1 = (d1c as u32) & 0x03ff_ffff;

        let d2c = d2.wrapping_add(c);
        c = d2c >> 26;
        let out2 = (d2c as u32) & 0x03ff_ffff;

        let d3c = d3.wrapping_add(c);
        c = d3c >> 26;
        let out3 = (d3c as u32) & 0x03ff_ffff;

        let d4c = d4.wrapping_add(c);
        c = d4c >> 26;
        let out4 = (d4c as u32) & 0x03ff_ffff;

        let out0_wide = u64::from(out0).wrapping_add(c.wrapping_mul(5));
        out0 = (out0_wide as u32) & 0x03ff_ffff;
        out1 = out1.wrapping_add((out0_wide >> 26) as u32);

        self.h0 = out0;
        self.h1 = out1;
        self.h2 = out2;
        self.h3 = out3;
        self.h4 = out4;
    }

    /// AEAD의 `x || pad16(x)` 구간을 처리한다(부분 블록은 16바이트로 0-패딩).
    fn update_padded_16(&mut self, data: &[u8]) {
        for chunk in data.chunks(16) {
            let mut block = [0u8; 17];
            if let Some(dst) = block.get_mut(..chunk.len()) {
                dst.copy_from_slice(chunk);
            }
            block[16] = 1;
            self.block_17(&block);
        }
    }

    /// 순수 Poly1305 메시지(부분 최종 블록은 `block[len] = 1`)를 처리한다.
    fn update_raw_message(&mut self, data: &[u8]) {
        for chunk in data.chunks(16) {
            let mut block = [0u8; 17];
            if let Some(dst) = block.get_mut(..chunk.len()) {
                dst.copy_from_slice(chunk);
            }
            if let Some(hi) = block.get_mut(chunk.len()) {
                *hi = 1;
            }
            self.block_17(&block);
        }
    }

    fn finish(mut self) -> [u8; 16] {
        // 2^130 - 5 완전 상수 시간 모듈러 축약
        let mut h0 = self.h0;
        let mut h1 = self.h1;
        let mut h2 = self.h2;
        let mut h3 = self.h3;
        let mut h4 = self.h4;

        let mut c = h1 >> 26;
        h1 &= 0x03ff_ffff;
        h2 = h2.wrapping_add(c);
        c = h2 >> 26;
        h2 &= 0x03ff_ffff;
        h3 = h3.wrapping_add(c);
        c = h3 >> 26;
        h3 &= 0x03ff_ffff;
        h4 = h4.wrapping_add(c);
        c = h4 >> 26;
        h4 &= 0x03ff_ffff;
        h0 = h0.wrapping_add(c.wrapping_mul(5));
        c = h0 >> 26;
        h0 &= 0x03ff_ffff;
        h1 = h1.wrapping_add(c);

        let mut g0 = h0.wrapping_add(5);
        c = g0 >> 26;
        g0 &= 0x03ff_ffff;
        let mut g1 = h1.wrapping_add(c);
        c = g1 >> 26;
        g1 &= 0x03ff_ffff;
        let mut g2 = h2.wrapping_add(c);
        c = g2 >> 26;
        g2 &= 0x03ff_ffff;
        let mut g3 = h3.wrapping_add(c);
        c = g3 >> 26;
        g3 &= 0x03ff_ffff;
        let mut g4 = h4.wrapping_add(c).wrapping_sub(1 << 26);

        let select_g = (g4 >> 31).wrapping_sub(1);
        g0 &= select_g;
        g1 &= select_g;
        g2 &= select_g;
        g3 &= select_g;
        g4 &= select_g;
        let select_h = !select_g;
        h0 = (h0 & select_h) | g0;
        h1 = (h1 & select_h) | g1;
        h2 = (h2 & select_h) | g2;
        h3 = (h3 & select_h) | g3;
        h4 = (h4 & select_h) | g4;

        let w0 = h0 | (h1 << 26);
        let w1 = (h1 >> 6) | (h2 << 20);
        let w2 = (h2 >> 12) | (h3 << 14);
        let w3 = (h3 >> 18) | (h4 << 8);

        let mut f = u64::from(w0).wrapping_add(u64::from(self.pad0));
        let t0 = f as u32;
        f = u64::from(w1)
            .wrapping_add(u64::from(self.pad1))
            .wrapping_add(f >> 32);
        let t1 = f as u32;
        f = u64::from(w2)
            .wrapping_add(u64::from(self.pad2))
            .wrapping_add(f >> 32);
        let t2 = f as u32;
        f = u64::from(w3)
            .wrapping_add(u64::from(self.pad3))
            .wrapping_add(f >> 32);
        let t3 = f as u32;

        // SAFETY: the one-time state is exclusively borrowed at finalization.
        unsafe {
            write_volatile(&mut self.r0, 0);
            write_volatile(&mut self.r1, 0);
            write_volatile(&mut self.r2, 0);
            write_volatile(&mut self.r3, 0);
            write_volatile(&mut self.r4, 0);
            write_volatile(&mut self.s1, 0);
            write_volatile(&mut self.s2, 0);
            write_volatile(&mut self.s3, 0);
            write_volatile(&mut self.s4, 0);
            write_volatile(&mut self.pad0, 0);
            write_volatile(&mut self.pad1, 0);
            write_volatile(&mut self.pad2, 0);
            write_volatile(&mut self.pad3, 0);
        }
        compiler_fence(Ordering::SeqCst);

        let [a0, a1, a2, a3] = t0.to_le_bytes();
        let [b0, b1, b2, b3] = t1.to_le_bytes();
        let [c0, c1, c2, c3] = t2.to_le_bytes();
        let [d0, d1, d2, d3] = t3.to_le_bytes();
        [a0, a1, a2, a3, b0, b1, b2, b3, c0, c1, c2, c3, d0, d1, d2, d3]
    }
}

/// RFC 8439 Section 2.5 단독 Poly1305 MAC 계산.
#[must_use]
pub fn poly1305_mac(one_time_key: &[u8; 32], msg: &[u8]) -> [u8; 16] {
    let mut poly = Poly1305::new(one_time_key);
    poly.update_raw_message(msg);
    poly.finish()
}

fn aead_tag(key: &[u32; 8], nonce: &[u32; 3], aad: &[u8], ciphertext: &[u8]) -> [u8; 16] {
    let mut otk_block = chacha20_block(key, 0, nonce);
    let otk = if let Some(first32) = otk_block.first_chunk::<32>() {
        *first32
    } else {
        [0u8; 32]
    };
    let mut otk_copy = otk;
    let mut poly = Poly1305::new(&otk_copy);
    volatile_zero_slice(&mut otk_block);
    volatile_zero_slice(&mut otk_copy);

    poly.update_padded_16(aad);
    poly.update_padded_16(ciphertext);

    let [al0, al1, al2, al3, al4, al5, al6, al7] = (aad.len() as u64).to_le_bytes();
    let [cl0, cl1, cl2, cl3, cl4, cl5, cl6, cl7] = (ciphertext.len() as u64).to_le_bytes();
    let lens_block = [
        al0, al1, al2, al3, al4, al5, al6, al7, cl0, cl1, cl2, cl3, cl4, cl5, cl6, cl7, 1,
    ];
    poly.block_17(&lens_block);
    poly.finish()
}

/// 96비트 명시적 논스로 `buf`를 제자리 암호화하고 16바이트 Poly1305 태그를 반환한다.
pub fn seal_in_place_with_nonce(
    key: &[u8; 32],
    nonce: &[u8; 12],
    aad: &[u8],
    buf: &mut [u8],
) -> [u8; 16] {
    let mut kw = key_words(key);
    let nw = nonce_words(nonce);
    chacha20_xor_in_place(&kw, 1, &nw, buf);
    let tag = aead_tag(&kw, &nw, aad, buf);
    for w in kw.iter_mut() {
        // SAFETY: the aligned scratch word is exclusively borrowed and no longer used.
        unsafe { write_volatile(w, 0) };
    }
    compiler_fence(Ordering::SeqCst);
    tag
}

/// AirPlay DataStream 논스(`[0, 0, 0, 0, counter_le_0..7]`)로 `buf`를 제자리 암호화하고 태그를 반환한다.
pub fn seal_in_place(key: &[u8; 32], nonce_counter: u64, aad: &[u8], buf: &mut [u8]) -> [u8; 16] {
    let nonce = counter_nonce(nonce_counter);
    seal_in_place_with_nonce(key, &nonce, aad, buf)
}

/// 96비트 명시적 논스로 `(aad, ciphertext, tag)`를 먼저 상수 시간 검증한 뒤 인증 성공 시에만 `out`에 복호화한다.
/// 태그 불일치 또는 `out.len() != ciphertext.len()` 시 `out` 전체를 `write_volatile`로 0 소거하고 `false`를 반환한다.
pub fn open_into_with_nonce(
    key: &[u8; 32],
    nonce: &[u8; 12],
    aad: &[u8],
    ciphertext: &[u8],
    tag: &[u8; 16],
    out: &mut [u8],
) -> bool {
    if out.len() != ciphertext.len() {
        volatile_zero_slice(out);
        return false;
    }
    let mut kw = key_words(key);
    let nw = nonce_words(nonce);
    let mut expected = aead_tag(&kw, &nw, aad, ciphertext);
    let mut diff = 0u8;
    for (&a, &b) in expected.iter().zip(tag.iter()) {
        diff |= a ^ b;
    }
    volatile_zero_slice(&mut expected);

    let authentic = black_box(diff) == 0;
    if authentic {
        chacha20_xor_into(&kw, 1, &nw, ciphertext, out);
    } else {
        volatile_zero_slice(out);
    }
    for w in kw.iter_mut() {
        // SAFETY: the aligned scratch word is exclusively borrowed and no longer used.
        unsafe { write_volatile(w, 0) };
    }
    compiler_fence(Ordering::SeqCst);
    authentic
}

/// AirPlay DataStream 논스(`[0, 0, 0, 0, counter_le_0..7]`)로 검증 후 복호화한다.
/// 태그 불일치 시 `out`을 `write_volatile`로 즉시 0 소거하고 `false`를 반환한다.
pub fn open_into(
    key: &[u8; 32],
    nonce_counter: u64,
    aad: &[u8],
    ciphertext: &[u8],
    tag: &[u8; 16],
    out: &mut [u8],
) -> bool {
    let nonce = counter_nonce(nonce_counter);
    open_into_with_nonce(key, &nonce, aad, ciphertext, tag, out)
}

/// 스트림 선두 2바이트 길이 헤더로부터 완성 프레임 바이트 길이(`18..=MAX_FRAME`)를 계산한다.
#[must_use]
pub fn peek_frame_len(buf: &[u8]) -> Option<usize> {
    let head = buf.first_chunk::<2>()?;
    let n = usize::from(u16::from_le_bytes(*head));
    if n > MAX_PAYLOAD {
        return None;
    }
    HEADER_BYTES.checked_add(n)?.checked_add(TAG_BYTES)
}

/// AirPlay DataStream 양방향 ChaCha20-Poly1305 프레임 상태기.
pub struct StreamCipher {
    read_key: [u8; 32],
    write_key: [u8; 32],
    read_count: u64,
    write_count: u64,
    active: bool,
}

impl Default for StreamCipher {
    fn default() -> Self {
        Self::new()
    }
}

impl Drop for StreamCipher {
    fn drop(&mut self) {
        self.clear();
    }
}

impl StreamCipher {
    #[must_use]
    pub const fn new() -> Self {
        Self {
            read_key: [0u8; 32],
            write_key: [0u8; 32],
            read_count: 0,
            write_count: 0,
            active: false,
        }
    }

    /// Host-only check of every field, never the unspecified padding bytes.
    #[cfg(not(target_os = "android"))]
    #[doc(hidden)]
    pub fn cleared_for_test(&self) -> bool {
        let Self { read_key, write_key, read_count, write_count, active } = self;
        read_key.iter().chain(write_key).all(|&v| v == 0)
            && *read_count == 0 && *write_count == 0 && !active
    }

    #[must_use]
    pub const fn is_active(&self) -> bool {
        self.active
    }

    #[must_use]
    pub const fn read_count(&self) -> u64 {
        self.read_count
    }

    #[must_use]
    pub const fn write_count(&self) -> u64 {
        self.write_count
    }

    /// 64바이트 키 쌍(`keys64[0..32]` = `read_key`, `keys64[32..64]` = `write_key`)으로 초기화한다.
    pub fn init(&mut self, keys64: &[u8; 64]) {
        self.clear();
        if let Some((rk, wk)) = keys64.split_first_chunk::<32>() {
            self.read_key = *rk;
            if let Some(wk32) = wk.first_chunk::<32>() {
                self.write_key = *wk32;
            }
        }
        self.read_count = 0;
        self.write_count = 0;
        self.active = true;
    }

    /// 양방향 키와 카운터를 모두 `write_volatile`로 0 소거하고 비활성화한다.
    pub fn clear(&mut self) {
        volatile_zero_slice(&mut self.read_key);
        volatile_zero_slice(&mut self.write_key);
        // SAFETY: counters and flag are exclusively borrowed and each new
        // value has the same type and alignment as its destination.
        unsafe {
            write_volatile(&mut self.read_count, 0);
            write_volatile(&mut self.write_count, 0);
            write_volatile(&mut self.active, false);
        }
        compiler_fence(Ordering::SeqCst);
    }

    /// `plain`을 최대 `0x4000` 바이트 청크로 분할해 `[u16 LE len][ciphertext][16B tag]` 프레임들로 봉인한다.
    /// `plain`이 비어 있으면 빈 프레임 1개(18 B)를 기록한다. 실패 시 `write_count`를 전진시키지 않는다.
    pub fn seal_frames(&mut self, plain: &[u8], out: &mut [u8]) -> Option<usize> {
        if !self.active {
            return None;
        }
        let frames = if plain.is_empty() {
            1usize
        } else {
            plain.len().div_ceil(MAX_PAYLOAD)
        };
        let frame_overhead = HEADER_BYTES.checked_add(TAG_BYTES)?;
        let total_overhead = frames.checked_mul(frame_overhead)?;
        let total_len = plain.len().checked_add(total_overhead)?;
        if out.len() < total_len {
            return None;
        }
        let end_count = self
            .write_count
            .checked_add(u64::try_from(frames).ok()?)?;

        if plain.is_empty() {
            let head = 0u16.to_le_bytes();
            let tag = seal_in_place(&self.write_key, self.write_count, &head, &mut []);
            out.get_mut(..HEADER_BYTES)?.copy_from_slice(&head);
            out.get_mut(HEADER_BYTES..total_len)?.copy_from_slice(&tag);
            self.write_count = end_count;
            return Some(total_len);
        }

        let mut cursor = 0usize;
        let mut count = self.write_count;
        for chunk in plain.chunks(MAX_PAYLOAD) {
            let n = chunk.len();
            let n_u16 = u16::try_from(n).ok()?;
            let head = n_u16.to_le_bytes();
            let body_start = cursor.checked_add(HEADER_BYTES)?;
            let body_end = body_start.checked_add(n)?;
            let frame_end = body_end.checked_add(TAG_BYTES)?;

            out.get_mut(cursor..body_start)?.copy_from_slice(&head);
            let body = out.get_mut(body_start..body_end)?;
            body.copy_from_slice(chunk);
            let tag = seal_in_place(&self.write_key, count, &head, body);
            out.get_mut(body_end..frame_end)?.copy_from_slice(&tag);

            count = count.checked_add(1)?;
            cursor = frame_end;
        }
        self.write_count = end_count;
        Some(cursor)
    }

    /// 정확히 한 개의 암호 프레임(`[lo, hi][n B ciphertext][16 B tag]`)을 검증·복호화한다.
    /// 실패 시 `out[..n]`은 0으로 소거되며 `read_count`는 전진하지 않는다.
    pub fn open_frame(&mut self, frame: &[u8], out: &mut [u8]) -> Option<usize> {
        if !self.active {
            return None;
        }
        let (head, rest) = frame.split_first_chunk::<2>()?;
        let n = usize::from(u16::from_le_bytes(*head));
        if n > MAX_PAYLOAD {
            return None;
        }
        let expected_rest = n.checked_add(TAG_BYTES)?;
        if rest.len() != expected_rest {
            return None;
        }
        let dst = out.get_mut(..n)?;
        let ciphertext = rest.get(..n)?;
        let tag = rest.get(n..)?.first_chunk::<16>()?;
        let next_count = self.read_count.checked_add(1)?;
        if !open_into(&self.read_key, self.read_count, head, ciphertext, tag, dst) {
            return None;
        }
        self.read_count = next_count;
        Some(n)
    }
}

#[cfg(test)]
#[allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
mod tests {
    extern crate std;

    use super::*;
    use std::vec::Vec;

    #[test]
    fn rfc8439_section_2_5_2_poly1305_test_vector() {
        let key: [u8; 32] = [
            0x85, 0xd6, 0xbe, 0x78, 0x57, 0x55, 0x6d, 0x33, 0x7f, 0x44, 0x52, 0xfe, 0x42, 0xd5,
            0x06, 0xa8, 0x01, 0x03, 0x80, 0x8a, 0xfb, 0x0d, 0xb2, 0xfd, 0x4a, 0xbf, 0xf6, 0xaf,
            0x41, 0x49, 0xf5, 0x1b,
        ];
        let msg = b"Cryptographic Forum Research Group";
        let expected: [u8; 16] = [
            0xa8, 0x06, 0x1d, 0xc1, 0x30, 0x51, 0x36, 0xc6, 0xc2, 0x2b, 0x8b, 0xaf, 0x0c, 0x01,
            0x27, 0xa9,
        ];
        assert_eq!(poly1305_mac(&key, msg), expected);
    }

    #[test]
    fn rfc8439_section_2_8_2_aead_test_vector_and_tamper_zeroization() {
        let key: [u8; 32] = [
            0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8a, 0x8b, 0x8c, 0x8d,
            0x8e, 0x8f, 0x90, 0x91, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0x9b,
            0x9c, 0x9d, 0x9e, 0x9f,
        ];
        let nonce: [u8; 12] = [
            0x07, 0x00, 0x00, 0x00, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47,
        ];
        let aad: [u8; 12] = [
            0x50, 0x51, 0x52, 0x53, 0xc0, 0xc1, 0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7,
        ];
        let plaintext = b"Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.";
        let expected_ct: [u8; 114] = [
            0xd3, 0x1a, 0x8d, 0x34, 0x64, 0x8e, 0x60, 0xdb, 0x7b, 0x86, 0xaf, 0xbc, 0x53, 0xef,
            0x7e, 0xc2, 0xa4, 0xad, 0xed, 0x51, 0x29, 0x6e, 0x08, 0xfe, 0xa9, 0xe2, 0xb5, 0xa7,
            0x36, 0xee, 0x62, 0xd6, 0x3d, 0xbe, 0xa4, 0x5e, 0x8c, 0xa9, 0x67, 0x12, 0x82, 0xfa,
            0xfb, 0x69, 0xda, 0x92, 0x72, 0x8b, 0x1a, 0x71, 0xde, 0x0a, 0x9e, 0x06, 0x0b, 0x29,
            0x05, 0xd6, 0xa5, 0xb6, 0x7e, 0xcd, 0x3b, 0x36, 0x92, 0xdd, 0xbd, 0x7f, 0x2d, 0x77,
            0x8b, 0x8c, 0x98, 0x03, 0xae, 0xe3, 0x28, 0x09, 0x1b, 0x58, 0xfa, 0xb3, 0x24, 0xe4,
            0xfa, 0xd6, 0x75, 0x94, 0x55, 0x85, 0x80, 0x8b, 0x48, 0x31, 0xd7, 0xbc, 0x3f, 0xf4,
            0xde, 0xf0, 0x8e, 0x4b, 0x7a, 0x9d, 0xe5, 0x76, 0xd2, 0x65, 0x86, 0xce, 0xc6, 0x4b,
            0x61, 0x16,
        ];
        let expected_tag: [u8; 16] = [
            0x1a, 0xe1, 0x0b, 0x59, 0x4f, 0x09, 0xe2, 0x6a, 0x7e, 0x90, 0x2e, 0xcb, 0xd0, 0x60,
            0x06, 0x91,
        ];

        let mut buf = plaintext.to_vec();
        let tag = seal_in_place_with_nonce(&key, &nonce, &aad, &mut buf);
        assert_eq!(buf.as_slice(), expected_ct.as_slice());
        assert_eq!(tag, expected_tag);

        let mut opened = std::vec![0xaa_u8; plaintext.len()];
        assert!(open_into_with_nonce(
            &key,
            &nonce,
            &aad,
            &buf,
            &tag,
            &mut opened
        ));
        assert_eq!(opened.as_slice(), plaintext.as_slice());

        // Flip 1 bit in tag -> must return false AND volatile-zero `opened`!
        let mut bad_tag = tag;
        bad_tag[15] ^= 0x01;
        opened.fill(0xcc);
        assert!(!open_into_with_nonce(
            &key,
            &nonce,
            &aad,
            &buf,
            &bad_tag,
            &mut opened
        ));
        assert!(opened.iter().all(|&b| b == 0));

        // Flip 1 bit in AAD -> must also fail and zero `opened`.
        let mut bad_aad = aad;
        bad_aad[0] ^= 0x80;
        opened.fill(0xdd);
        assert!(!open_into_with_nonce(
            &key,
            &nonce,
            &bad_aad,
            &buf,
            &tag,
            &mut opened
        ));
        assert!(opened.iter().all(|&b| b == 0));
    }

    #[test]
    fn stream_cipher_handles_empty_frame_multi_chunk_framing_and_error_atomicity() {
        let mut sender = StreamCipher::new();
        let mut receiver = StreamCipher::new();
        let mut out = std::vec![0u8; MAX_FRAME * 3];

        // Inactive cipher refuses seal/open.
        assert!(sender.seal_frames(b"hi", &mut out).is_none());
        assert!(receiver.open_frame(&[0; 18], &mut out).is_none());

        let mut sender_keys = [0u8; 64];
        let mut receiver_keys = [0u8; 64];
        for i in 0..32 {
            let a = (i as u8).wrapping_mul(3).wrapping_add(1);
            let b = (i as u8).wrapping_mul(7).wrapping_add(5);
            sender_keys[i] = a; // sender read
            sender_keys[32 + i] = b; // sender write
            receiver_keys[i] = b; // receiver read == sender write
            receiver_keys[32 + i] = a; // receiver write == sender read
        }
        sender.init(&sender_keys);
        receiver.init(&receiver_keys);

        // 1. Empty payload emits one 18-byte frame and advances counter by 1.
        let empty_len = sender.seal_frames(&[], &mut out).unwrap();
        assert_eq!(empty_len, 18);
        assert_eq!(&out[..2], &[0, 0]);
        assert_eq!(sender.write_count(), 1);
        let mut plain_out = [0xff_u8; 8];
        assert_eq!(receiver.open_frame(&out[..18], &mut plain_out), Some(0));
        assert_eq!(receiver.read_count(), 1);

        // 2. Output buffer too small MUST NOT advance write_count.
        assert!(sender.seal_frames(&[1, 2, 3, 4], &mut [0u8; 21]).is_none());
        assert_eq!(sender.write_count(), 1);

        // 3. Multi-frame payload spanning 2 full 0x4000 chunks + 199 trailing bytes (3 frames).
        let big: Vec<u8> = (0..(MAX_PAYLOAD * 2 + 199))
            .map(|i| (i.wrapping_mul(31) & 0xff) as u8)
            .collect();
        let sealed_total = sender.seal_frames(&big, &mut out).unwrap();
        assert_eq!(sealed_total, big.len() + 3 * 18);
        assert_eq!(sender.write_count(), 4);

        // Corrupting the first frame must NOT advance receiver.read_count and must zero output!
        let first_len = peek_frame_len(&out[..sealed_total]).unwrap();
        assert_eq!(first_len, MAX_FRAME);
        let mut bad_frame = out[..first_len].to_vec();
        bad_frame[10] ^= 0x40;
        let mut recovered = std::vec![0x55_u8; big.len()];
        assert!(receiver.open_frame(&bad_frame, &mut recovered).is_none());
        assert_eq!(receiver.read_count(), 1);
        assert!(recovered[..MAX_PAYLOAD].iter().all(|&b| b == 0));

        // Now open all 3 valid frames sequentially.
        let mut at = 0usize;
        let mut plain_at = 0usize;
        while at < sealed_total {
            let flen = peek_frame_len(&out[at..sealed_total]).unwrap();
            let got = receiver
                .open_frame(&out[at..at + flen], &mut recovered[plain_at..])
                .unwrap();
            at += flen;
            plain_at += got;
        }
        assert_eq!(plain_at, big.len());
        assert_eq!(recovered, big);
        assert_eq!(receiver.read_count(), 4);

        // 4. clear() wipes keys/counters and deactivates.
        assert!(!sender.cleared_for_test());
        sender.clear();
        assert!(sender.cleared_for_test());
        assert!(!sender.is_active());
        assert_eq!(sender.write_count(), 0);
        assert_eq!(sender.read_count(), 0);
    }
}
