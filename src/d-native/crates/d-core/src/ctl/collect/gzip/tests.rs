// SPDX-License-Identifier: GPL-3.0-or-later
//! Byte equivalence with the original encoder, decoder, tables and CRC.
use super::*;
use super::super::{oracle, samples::*};

fn same_decode(stream: &[u8], max_out: usize) {
    let new = gzip_decode(stream, max_out).ok();
    let old = oracle::gzip_decode(stream, max_out).ok();
    assert_eq!(new, old, "decoder diverged on {} byte stream", stream.len());
}

#[test]
fn crc_table_matches_bitwise_oracle_and_common() {
    let mut rng = Rng(0x1234_5678_9ABC_DEF1);
    for len in [0usize, 1, 2, 3, 7, 8, 63, 64, 65, 255, 256, 1000, 4109, 65_537] {
        let data = rng.bytes(len, 0);
        let lut = crc32_ieee(&data);
        assert_eq!(lut, oracle::crc32_ieee(&data), "len {len}");
        assert_eq!(lut, d_common::crc32(&data), "len {len}");
    }
    assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);
}

// 색인 없이 만든 상수 표가 이전의 색인 기반 생성기와 칸 단위로 같은지 확인한다.
#[test]
fn const_tables_equal_indexing_builders() {
    let mut crc = [0u32; 256];
    for (i, slot) in crc.iter_mut().enumerate() {
        let mut c = i as u32;
        for _ in 0..8 {
            c = if c & 1 != 0 { (c >> 1) ^ 0xEDB8_8320 } else { c >> 1 };
        }
        *slot = c;
    }
    assert_eq!(crc, CRC_TABLE);
    let mut lit = [0u32; 288];
    for (sym, slot) in lit.iter_mut().enumerate() {
        let s = sym as u32;
        let (code, len) = match sym {
            0..=143 => (0x30 + s, 8),
            144..=255 => (0x190 + (s - 144), 9),
            256..=279 => (s - 256, 7),
            _ => (0xC0 + (s - 280), 8),
        };
        *slot = (code.reverse_bits() >> (32 - len)) | (len << 16);
    }
    assert_eq!(lit, FIXED_LIT);
    let mut len_code = [0u8; 256];
    for (i, &(base, extra)) in LEN_TABLE.iter().enumerate() {
        for len in base..(base + (1 << extra)).min(259) {
            len_code[len - 3] = i as u8;
        }
    }
    assert_eq!(len_code, LEN_CODE);
    let mut dist_code_table = [0u8; 512];
    for (i, &(base, extra)) in DIST_TABLE.iter().enumerate() {
        for dist in base..base + (1 << extra) {
            let d = dist - 1;
            dist_code_table[if d < 256 { d } else { 256 + (d >> 7) }] = i as u8;
        }
    }
    assert_eq!(dist_code_table, DIST_CODE);
}

#[test]
fn length_and_distance_tables_match_linear_search() {
    for len in 3..=258usize {
        let li = usize::from(LEN_CODE[len - 3]);
        let (base, extra) = LEN_TABLE[li];
        assert_eq!(
            (257 + li, (len - base) as u32, extra),
            oracle::encode_len_code(len),
            "len {len}"
        );
    }
    for dist in 1..=32768usize {
        let di = dist_code(dist);
        let (base, extra) = DIST_TABLE[di];
        assert_eq!(
            (di as u32, (dist - base) as u32, extra),
            oracle::encode_dist_code(dist),
            "dist {dist}"
        );
    }
}

#[test]
fn encoder_is_byte_identical_to_bitwise_oracle() {
    for plain in plain_fixtures() {
        let new = gzip_encode(&plain);
        assert_eq!(new, oracle::gzip_encode(&plain), "plain {} bytes", plain.len());
        assert_eq!(gzip_decode(&new, MAX_GUNZIP_BYTES).unwrap(), plain);
    }
}

#[test]
fn decoder_matches_oracle_on_fixed_dynamic_stored_and_corrupt_streams() {
    let plain = zlib_plain();
    assert_eq!((ZLIB_DYNAMIC[10] >> 1) & 3, 2, "fixture must start with a dynamic block");
    assert_eq!((ZLIB_HUFFMAN_ONLY[10] >> 1) & 3, 2);
    assert_eq!(ZLIB_STORED[10] & 6, 0, "fixture must start with a stored block");
    assert_eq!(gzip_decode(ZLIB_DYNAMIC, MAX_GUNZIP_BYTES).unwrap(), plain);
    assert_eq!(gzip_decode(ZLIB_STORED, MAX_GUNZIP_BYTES).unwrap(), &plain[..300]);
    assert_eq!(gzip_decode(ZLIB_HUFFMAN_ONLY, MAX_GUNZIP_BYTES).unwrap(), &plain[..500]);
    let mut streams: Vec<Vec<u8>> = vec![
        ZLIB_DYNAMIC.to_vec(),
        ZLIB_STORED.to_vec(),
        ZLIB_HUFFMAN_ONLY.to_vec(),
        [ZLIB_DYNAMIC, ZLIB_STORED, &gzip_encode(b"tail\n")].concat(),
    ];
    streams.extend(plain_fixtures().iter().map(|p| gzip_encode(p)));
    for stream in &streams {
        for max_out in [MAX_GUNZIP_BYTES, 0, 1, 299, 300, 4096] {
            same_decode(stream, max_out);
        }
    }
    // 잘림과 비트 반전: 표 기반 해독기는 기존 해독기와 같은 입력만 받아들여야 한다.
    let mut rng = Rng(0xD1CE_5EED_0BAD_F00D);
    let small: Vec<Vec<u8>> = vec![
        ZLIB_DYNAMIC.to_vec(),
        ZLIB_STORED.to_vec(),
        ZLIB_HUFFMAN_ONLY.to_vec(),
        gzip_encode(&zlib_plain()),
    ];
    for stream in &small {
        for cut in 0..stream.len() {
            same_decode(&stream[..cut], MAX_GUNZIP_BYTES);
        }
        for pos in 0..stream.len() {
            for bit in 0..8 {
                let mut bad = stream.clone();
                bad[pos] ^= 1 << bit;
                same_decode(&bad, MAX_GUNZIP_BYTES);
            }
        }
        for _ in 0..2000 {
            let mut bad = stream.clone();
            for _ in 0..3 {
                let pos = (rng.next() % stream.len() as u64) as usize;
                bad[pos] = rng.next() as u8;
            }
            same_decode(&bad, MAX_GUNZIP_BYTES);
        }
    }
    for _ in 0..3000 {
        let mut noisy = ZLIB_DYNAMIC.to_vec();
        let len = noisy.len();
        let start = 10 + (rng.next() % 40) as usize;
        for b in &mut noisy[start..(start + 4).min(len)] {
            *b = rng.next() as u8;
        }
        same_decode(&noisy, MAX_GUNZIP_BYTES);
    }
}

#[test]
fn huffman_fast_table_agrees_with_canonical_decoder_on_incomplete_codes() {
    let mut rng = Rng(0x0DDB_A11C_AFE5_1234);
    for round in 0..400 {
        let n = 2 + (rng.next() % 287) as usize;
        let lengths: Vec<u8> = (0..n)
            .map(|_| match rng.next() % 4 {
                0 => 0,
                _ => (1 + rng.next() % 15) as u8,
            })
            .collect();
        let (Ok(table), Ok(old)) = (HuffTable::build(&lengths), oracle::HuffTable::build(&lengths)) else {
            assert!(HuffTable::build(&lengths).is_err() && oracle::HuffTable::build(&lengths).is_err());
            continue;
        };
        let data = rng.bytes(64 + round % 7, 0);
        for start in 0..16 {
            let mut a = Bits::new(data.as_slice());
            let mut b = oracle::Bits::new(&data);
            for _ in 0..start {
                let _ = a.read_lsb(1);
                let _ = b.read_lsb(1);
            }
            for _ in 0..200 {
                let x = table.decode(&mut a).ok();
                let y = old.decode(&mut b).ok();
                assert_eq!(x, y, "round {round} start {start}");
                if x.is_none() {
                    break;
                }
                assert_eq!(a.pos * 8 - a.cnt as usize, b.pos * 8 - b.cnt as usize);
            }
        }
    }
}
