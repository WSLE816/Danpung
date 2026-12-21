// SPDX-License-Identifier: GPL-3.0-or-later
//! USB staging, sanitization, space accounting, and end-to-end collection tests.
use super::*;
use super::{gzip::{crc32_ieee, gzip_decode, gzip_encode}, samples::*};

#[test]
fn snapshot_pin_waits_for_a_short_prune_and_never_steals_the_lock() {
    let path = std::env::temp_dir().join(format!("dp-collect-pin-{}", std::process::id()));
    let pruning = File::create_new(&path).unwrap();
    let collecting = File::open(&path).unwrap();
    let observer = File::open(&path).unwrap();
    fs::remove_file(path).unwrap();
    lock_snapshot(&pruning, Duration::ZERO).unwrap();
    let start = Instant::now();
    let limit = Duration::from_millis(30);
    assert_eq!(lock_snapshot(&collecting, limit).unwrap_err().kind(), io::ErrorKind::WouldBlock);
    assert!(start.elapsed() >= limit);
    let release = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(60));
        drop(pruning);
    });
    lock_snapshot(&collecting, Duration::from_secs(1)).unwrap();
    release.join().unwrap();
    assert_eq!(lock_snapshot(&observer, Duration::ZERO).unwrap_err().kind(), io::ErrorKind::WouldBlock);
    // fork can keep another descriptor alive until exec. Make that
    // case deterministic and retain the immediate reacquisition check.
    let duplicate = collecting.try_clone().unwrap();
    drop(collecting);
    assert_eq!(lock_snapshot(&observer, Duration::ZERO).unwrap_err().kind(), io::ErrorKind::WouldBlock);
    duplicate.unlock().unwrap();
    lock_snapshot(&observer, Duration::ZERO).unwrap();
}

#[test]
fn gzip_codec_round_trips_all_lengths_distances_and_scrubs_events_pii() {
    assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);

    // Exercise every match length 3..=258 and wide distance buckets up to 32768.
    let mut synthetic = Vec::with_capacity(80_000);
    for len in 3..=258 {
        synthetic.extend((0..len).map(|k| b'a' + (k % 23) as u8));
        synthetic.push(b'|');
        synthetic.extend((0..len).map(|k| b'a' + (k % 23) as u8));
        synthetic.push(b'\n');
    }
    let filler: Vec<u8> = (0..30_000).map(|i| ((i * 73 + 19) & 0x7f) as u8).collect();
    synthetic.extend_from_slice(&filler);
    synthetic.extend_from_slice(&filler[..258]);
    let gz = gzip_encode(&synthetic);
    let round = gzip_decode(&gz, MAX_GUNZIP_BYTES).expect("decode own encode");
    assert_eq!(round, synthetic);

    assert!(is_scrubbed_log_name("events.txt"));
    assert!(is_scrubbed_log_name("events.txt.1"));
    assert!(is_scrubbed_log_name("events.txt.1.gz"));
    assert!(is_scrubbed_log_name("navlog.txt.2"));
    assert!(!is_scrubbed_log_name("filter.stats"));
    assert!(!is_scrubbed_log_name("live.kv"));

    let dir = std::env::temp_dir().join(format!("dcore-collect-gz-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let plain_events = dir.join("events.txt");
    let gz_events = dir.join("events.txt.1.gz");
    let raw_payload = b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766 or (202) 555-0199\n";
    fs::write(&plain_events, raw_payload).unwrap();
    fs::write(&gz_events, gzip_encode(raw_payload)).unwrap();

    let mut out_plain = Vec::new();
    render(&plain_events, Format::Detail, &mut out_plain).unwrap();
    let text_plain = String::from_utf8(out_plain).unwrap();
    assert_eq!(
        text_plain,
        "12-10 09:00:00.100 100 101 I Foo: dial <PHONE> or <PHONE>\n"
    );

    let mut out_gz = Vec::new();
    render(&gz_events, Format::DetailGz, &mut out_gz).unwrap();
    let mut out_gz_second = Vec::new();
    render(&gz_events, Format::DetailGz, &mut out_gz_second).unwrap();
    assert_eq!(out_gz, out_gz_second, "DetailGz must be deterministic for verify()");
    let text_gz = String::from_utf8(gzip_decode(&out_gz, MAX_GUNZIP_BYTES).unwrap()).unwrap();
    assert_eq!(
        text_gz,
        "12-10 09:00:00.100 100 101 I Foo: dial <PHONE> or <PHONE>\n"
    );
    assert!(!text_gz.contains("010-9988-7766"));
    assert!(!text_gz.contains("555-0199"));

    let corrupt_gz = dir.join("events.txt.2.gz");
    fs::write(&corrupt_gz, b"not-a-valid-gzip").unwrap();
    let mut out_corrupt = Vec::new();
    render(&corrupt_gz, Format::DetailGz, &mut out_corrupt).unwrap();
    assert_eq!(
        gzip_decode(&out_corrupt, MAX_GUNZIP_BYTES).unwrap(),
        b"<WITHHELD>\n"
    );
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn gzip_large_spilled_member_validates_before_releasing_scrubbed_bytes() {
    let row = [b"ordinary ready ".repeat(80), vec![b'\n']].concat();
    let plain = row.repeat(900);
    let mut compressed = oracle::gzip_encode(&plain);
    let mut out = Vec::new();
    render_reader(compressed.as_slice(), "events.txt.gz", Format::DetailGz, &mut out).unwrap();
    assert!(compressed == out, "spilled input must keep identical encoded bytes");

    let crc = compressed.len() - 8;
    compressed[crc] ^= 1;
    out.clear();
    render_reader(compressed.as_slice(), "events.txt.gz", Format::DetailGz, &mut out).unwrap();
    assert_eq!(out, oracle::gzip_encode(b"<WITHHELD>\n"));
}

#[test]
fn gzip_staging_errors_fail_collection() {
    struct FailedSink;
    impl Write for FailedSink {
        fn write(&mut self, _: &[u8]) -> io::Result<usize> { Err(bad()) }
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }
    let gzip = gzip_encode(b"ordinary ready\n");
    let err = gzip_decode_to(gzip.as_slice(), MAX_GUNZIP_BYTES, &mut FailedSink).unwrap_err();
    assert_ne!(err.kind(), io::ErrorKind::InvalidData);

    struct LateReadError(bool);
    impl Read for LateReadError {
        fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
            if self.0 { return Err(io::ErrorKind::BrokenPipe.into()); }
            self.0 = true;
            bytes[..16].fill(0);
            Ok(16)
        }
    }
    let err = render_reader(LateReadError(false), "events.txt.gz", Format::DetailGz,
                            &mut Vec::new()).unwrap_err();
    assert_eq!(err.kind(), io::ErrorKind::BrokenPipe);
}

#[test]
fn staging_io_counts_only_real_local_file_work() {
    let before = STAGE_IO.get();
    let mut prepared = Prepared::default();
    prepared.write_all(b"x").unwrap();
    let mut byte = [0];
    prepared.reader().unwrap().read_exact(&mut byte).unwrap();
    assert_eq!(&byte, b"x");
    assert_eq!(STAGE_IO.get(), before);
    prepared.write_all(&vec![b'y'; PREPARED_MEMORY]).unwrap();
    let written = STAGE_IO.get();
    assert!(written > before);
    prepared.reader().unwrap().read_exact(&mut byte).unwrap();
    assert_eq!(&byte, b"x");
    assert!(STAGE_IO.get() > written);
}

#[test]
fn failed_usb_writer_counts_only_bytes_accepted_before_error() {
    struct TwoBytes(bool);
    impl Write for TwoBytes {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            if self.0 { return Err(io::ErrorKind::BrokenPipe.into()); }
            self.0 = true;
            Ok(bytes.len().min(2))
        }
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }
    let mut out = Digest::new(TwoBytes(false));
    assert!(out.write_all(b"12345").is_err());
    let (_, n, sha) = out.finish();
    assert_eq!((n, sha), (2, d_common::sha256(b"12")));
}

#[test]
fn sha256_streaming_matches_common_for_random_splits() {
    let mut rng = Rng(0x5EED_CAFE_F00D_0001);
    for len in [0usize, 1, 55, 56, 57, 63, 64, 65, 119, 120, 128, 1000, 70_001] {
        let data = rng.bytes(len, 0);
        let mut sink = Digest::new(Vec::new());
        let mut rest = data.as_slice();
        while !rest.is_empty() {
            let take = 1 + (rng.next() % 150) as usize;
            let (head, tail) = rest.split_at(take.min(rest.len()));
            sink.write_all(head).unwrap();
            rest = tail;
        }
        let (copy, n, sha) = sink.finish();
        assert_eq!(copy, data);
        assert_eq!(n, len as u64);
        assert_eq!(sha, d_common::sha256(&data), "len {len}");
    }
}

#[test]
fn render_and_member_digest_are_byte_identical_to_oracle_for_every_format() {
    let dir = std::env::temp_dir().join(format!("dcore-collect-render-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    let mut rng = Rng(0xFACE_B00C_1234_5678);
    let mut pii = Vec::new();
    pii.extend_from_slice(b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766 or (202) 555-0199\n");
    pii.extend_from_slice(b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Teheran-ro 45 road=x:1 road=77: road=8:a\troad=9:b\n");
    pii.extend_from_slice(b"road=1:\nroad=:2 road=12 road=12:\n");
    pii.extend_from_slice(b"12-10 09:00:00.300 100 101 I Wifi: ssid=\"HomeNet\" psk=secret bssid 00:11:22:33:44:55 ip 192.168.0.7\n");
    pii.extend(std::iter::repeat_n(b'z', 16_384));
    pii.push(b'\n');
    pii.extend(std::iter::repeat_n(b'y', 16_385));
    pii.extend_from_slice(b"\nafter-long road=5:x\n");
    pii.extend(std::iter::repeat_n(b'w', 40_000));
    pii.extend_from_slice(b"\r\n\x01\x02 bin\xff\xfe\n");
    pii.extend_from_slice(&log_fixture(2000));
    pii.extend_from_slice(b"no trailing newline road=6:tail");
    let mut sources: Vec<(String, Vec<u8>)> = vec![
        ("events.txt".into(), pii.clone()),
        ("detail.txt.3".into(), log_fixture(500)),
        ("nav.txt".into(), pii.clone()),
        ("aa.1.log".into(), pii.clone()),
        ("blob.bin".into(), rng.bytes(100_000, 0)),
        ("events.txt.1.gz".into(), gzip_encode(&pii)),
        ("events.txt.2.gz".into(), ZLIB_DYNAMIC.to_vec()),
        ("events.txt.3.gz".into(), [ZLIB_STORED, ZLIB_HUFFMAN_ONLY].concat()),
        ("events.txt.4.gz".into(), b"not-a-valid-gzip".to_vec()),
        ("events.txt.5.gz".into(), Vec::new()),
        ("aa.log.gz".into(), gzip_encode(&pii)),
        ("empty.txt".into(), Vec::new()),
    ];
    let mut truncated = gzip_encode(&pii);
    truncated.truncate(truncated.len() / 2);
    sources.push(("events.txt.6.gz".into(), truncated));
    for (name, body) in &sources {
        let src = dir.join(name);
        fs::write(&src, body).unwrap();
        for fmt in [Format::Bytes, Format::Detail, Format::DetailGz, Format::Own, Format::OwnGz] {
            let mut old = Vec::new();
            oracle::render(&src, fmt, &mut old).unwrap();
            let mut new = Digest::new(Vec::new());
            render(&src, fmt, &mut new).unwrap();
            let (new, len, sha) = new.finish();
            assert!(new == old, "{name} {:?} diverged", fmt as u8);
            assert_eq!(len, old.len() as u64);
            assert_eq!(sha, d_common::sha256(&old));
        }
    }
    // Own 형식 출력에는 도로 원문과 전화번호가 남지 않는다.
    let mut own = Vec::new();
    render(&dir.join("aa.1.log"), Format::Own, &mut own).unwrap();
    let own = String::from_utf8_lossy(&own);
    assert!(!own.contains("123:Teheran-ro"));
    assert!(!own.contains("010-9988-7766"));
    assert!(!own.contains("Gangnam-daero"));
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn road_masking_reuses_scratch_and_matches_oracle_line_by_line() {
    let mut row = b"road=123:Teheran-ro 45 road=x:1 road=77: road=8:a\troad=9:b road=".to_vec();
    mask_roads(&mut row);
    assert_eq!(
        row,
        b"road=<masked> 45 road=x:1 road=<masked> road=<masked>\troad=<masked> road=".to_vec()
    );
    let lines: [&[u8]; 9] = [
        b"",
        b"road=",
        b"road=1:",
        b"xroad=12:ab cd road=3:z",
        b"road=:2 road=12 road=12:",
        b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Teheran-ro 45",
        b"12-10 09:00:00.300 100 101 I Foo: lane=2 road=55:x dial 010-9988-7766",
        b"road=99999999999999999999:very-long-name-without-space",
        b"\xffroad=1:\xfe tail",
    ];
    let mut scratch = Vec::new();
    for name in ["aa.1.log", "cp.log", "navi.1.log", "fault-1.txt", "events.txt", "nav.txt.gz"] {
        let logical = name.strip_suffix(".gz").unwrap_or(name);
        for line in lines {
            for (own, fmt) in [(true, Format::Own), (true, Format::OwnGz), (false, Format::Detail), (false, Format::DetailGz)] {
                assert_eq!(
                    normalized(logical, line, own, &mut scratch),
                    oracle::normalized(name, line, fmt),
                    "{name} {}",
                    String::from_utf8_lossy(line)
                );
            }
        }
    }
}

#[test]
fn usb_read_back_digest_drops_file_cache_and_detects_a_flipped_byte() {
    let dir = std::env::temp_dir().join(format!("dcore-collect-readback-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    let file = dir.join("member.bin");
    let body = Rng(0x0BAD_CAFE_0000_0001).bytes(3 * COPY_BLOCK + 17, 0);
    let mut out = Digest::new(BufWriter::with_capacity(COPY_BLOCK, File::create(&file).unwrap()));
    out.write_all(&body).unwrap();
    let (out, len, sha) = out.finish();
    let f = out.into_inner().map_err(io::IntoInnerError::into_error).unwrap();
    f.sync_all().unwrap();
    assert!(drop_cache(&f), "posix_fadvise(DONTNEED) must succeed on a regular file");
    drop(f);
    let reopened = File::open(&file).unwrap();
    assert!(drop_cache(&reopened));
    assert_eq!(digest_file(reopened).unwrap(), (len, sha));
    assert_eq!((len, sha), (body.len() as u64, d_common::sha256(&body)));
    let mut flipped = body.clone();
    flipped[COPY_BLOCK + 5] ^= 0x01;
    fs::write(&file, &flipped).unwrap();
    assert_ne!(digest_file(File::open(&file).unwrap()).unwrap(), (len, sha));
    fs::write(&file, &body[..body.len() - 1]).unwrap();
    assert_ne!(digest_file(File::open(&file).unwrap()).unwrap().0, len);
    fs::remove_dir_all(dir).unwrap();
}

// 실제 마운트 위 Usb로 copy → verify 전 과정을 확인한다. 환경 변수를 바꾸지 않도록
// DANPUNG_ROOT가 없고 /dev/shm이 마운트되어 있을 때만 수행한다.
struct ShmDir(PathBuf);
impl Drop for ShmDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
#[test]
fn staging_limit_preserves_all_pending_spools() {
    let base = std::env::temp_dir().join(format!("dcore-spool-limit-{}", std::process::id()));
    fs::create_dir(&base).unwrap();
    let _guard = ShmDir(base.clone());
    let spool = base.join("spool");
    let faults = base.join("faults");
    fs::create_dir(&spool).unwrap();
    fs::create_dir(&faults).unwrap();
    for seq in 1..=8 {
        fs::write(base.join("seq"), format!("{seq}\n")).unwrap();
        fs::write(faults.join("fault-test.txt"), [seq as u8; 1024]).unwrap();
        stage_own(&base, Vec::new(), true).unwrap();
    }
    fs::write(faults.join("fault-test.txt"), b"pending").unwrap();
    assert_eq!(stage_own(&base, Vec::new(), true).unwrap_err().kind(), io::ErrorKind::StorageFull);
    assert_eq!(entries(&spool).len(), 8);
    assert_eq!(fs::read(faults.join("fault-test.txt")).unwrap(), b"pending");
    assert!(base.join("spool/c000001/fault-test.txt").exists());
}

#[test]
fn export_prepares_legacy_member_bytes_and_detects_source_mutation() {
    let dir = std::env::temp_dir().join(format!("dcore-collect-export-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let _guard = ShmDir(dir.clone());
    let mut pii = b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766\n".to_vec();
    pii.extend_from_slice(b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Sample 45\n");
    pii.extend_from_slice(&log_fixture(300));
    let sources = [
        ("events.txt", pii.clone(), Format::Detail),
        ("events.txt.1.gz", gzip_encode(&pii), Format::DetailGz),
        ("aa.1.log", pii.clone(), Format::Own),
        ("aa.log.gz", gzip_encode(&pii), Format::OwnGz),
        ("blob.bin", Rng(0x5EED_0000_0000_0007).bytes(3 * COPY_BLOCK + 9, 0), Format::Bytes),
    ];
    let mut exp = Export::new().unwrap();
    for (name, body, fmt) in &sources {
        let src = dir.join(name);
        fs::write(&src, body).unwrap();
        exp.copy(src, Path::new("seg").join(name), *fmt);
    }
    exp.check_sources().unwrap();
    exp.stage.rewind().unwrap();
    assert_eq!(exp.files.len(), sources.len());
    for (m, (name, _, fmt)) in exp.files.iter().zip(&sources) {
        let mut expected = Vec::new();
        oracle::render(&m.source.as_ref().unwrap().0, *fmt, &mut expected).unwrap();
        let mut staged = vec![0; expected.len()];
        exp.stage.read_exact(&mut staged).unwrap();
        assert_eq!(staged, expected, "{name}");
        assert_eq!((m.len, m.sha, m.crc), (expected.len() as u64, d_common::sha256(&expected), crc32_ieee(&expected)));
    }
    fs::write(dir.join("events.txt"), b"new source").unwrap();
    assert!(exp.check_sources().is_err());
}

#[test]
fn only_fixed_aa_slots_are_eligible_for_binary_export() {
    let dir = std::env::temp_dir().join(format!("dcore-collect-raw-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let _guard = ShmDir(dir.clone());
    fs::write(dir.join("aa-raw.0.bin"), b"TEST_RAW_CAPTURE").unwrap();
    fs::write(dir.join("aa-raw.2.bin"), b"UNKNOWN_SLOT").unwrap();
    fs::write(dir.join("aa-raw.other.bin"), b"UNKNOWN_MEMBER").unwrap();
    fs::write(dir.join("AA-RAW.0.BIN"), b"UNKNOWN_ALIAS").unwrap();
    fs::write(dir.join("detail.txt"), b"ordinary ready\n").unwrap();
    let mut exp = Export::new().unwrap();
    exp.dir(&dir, Path::new("seg/s000001"), false).unwrap();
    assert_eq!(exp.files.len(), 2);
    assert!(exp.files[0].relative.ends_with("aa-raw.0.bin"));
    assert!(exp.files[1].relative.ends_with("detail.txt"));
    assert_eq!(fs::read(dir.join("aa-raw.0.bin")).unwrap(), b"TEST_RAW_CAPTURE");
    assert!(raw_destination(Path::new("spool/c000013-4/aa-raw.1.bin")));
    assert!(!raw_destination(Path::new("spool/unrelated/aa-raw.0.bin")));
    assert!(!raw_destination(Path::new("seg/s000001/other/aa-raw.0.bin")));
    let too_big = dir.join("aa-raw.1.bin");
    File::create(&too_big).unwrap().set_len(MAX_RAW_SLOT + 1).unwrap();
    exp.copy(too_big.clone(), "spool/pending/aa-raw.1.bin".into(), Format::Bytes);
    assert!(exp.check_sources().is_err());
    assert_eq!(too_big.metadata().unwrap().len(), MAX_RAW_SLOT + 1);
}

#[test]
fn trace_labels_never_export_unrecognized_path_components() {
    for rel in ["spool/c000004-1/cp.1.log", "seg/s000004/detail.txt.1.gz", "nemesis/usb-handler.log"] {
        assert_eq!(trace_name(Path::new(rel), 3), rel);
    }
    for rel in ["spool/c000004/fault-private.txt", "seg/sVIN/events.txt", "/events.txt", "../aa.log"] {
        assert_eq!(trace_name(Path::new(rel), 3), "member-3");
    }
}

#[test]
fn mount_summary_only_exposes_filesystem_and_safe_mount_options() {
    let row = "80 30 8:1 /private /mnt/media_rw/usb0 rw,noatime,context=test,uid=42 shared:45 - vfat /dev/private rw,iocharset=utf8";
    assert_eq!(mount_summary(row, "/mnt/media_rw/usb0"), ("vfat", "rw,noatime".into()));
    let fuse = "81 30 0:1 / /storage/usb0 rw,relatime - fuse.private test rw";
    assert_eq!(mount_summary(fuse, "/storage/usb0"), ("fuse", "rw,relatime".into()));
    assert_eq!(mount_summary(row, "/storage/usb0"), ("unknown", "unknown".into()));
    assert_eq!(mount_summary(&format!("{row}\n{row}"), "/mnt/media_rw/usb0"), ("unknown", "unknown".into()));
}

#[test]
#[ignore = "수동 성능 측정: cargo test --release -- --ignored --nocapture"]
fn bench_render_old_vs_new() {
    let dir = std::env::temp_dir().join(format!("dcore-collect-bench-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    let plain = log_fixture(40_000);
    let gz = dir.join("events.txt.1.gz");
    let txt = dir.join("events.txt");
    fs::write(&gz, gzip_encode(&plain)).unwrap();
    fs::write(&txt, &plain).unwrap();
    for (src, fmt) in [(&txt, Format::Detail), (&gz, Format::DetailGz)] {
        // 이전 경로: render로 쓰고, 복사 직후 검증과 마지막 재검증에서 render를 두 번 더 돌려 비교.
        let out = dir.join("old.out");
        let _ = fs::remove_file(&out);
        let t = Instant::now();
        let mut w = BufWriter::with_capacity(COPY_BLOCK, File::create(&out).unwrap());
        oracle::render(src, fmt, &mut w).unwrap();
        w.into_inner().unwrap().sync_all().unwrap();
        for _ in 0..2 {
            let mut cmp = Compare(BufReader::new(File::open(&out).unwrap()));
            oracle::render(src, fmt, &mut cmp).unwrap();
            assert!(cmp.0.fill_buf().unwrap().is_empty());
        }
        let old_t = t.elapsed();
        let old = fs::read(&out).unwrap();
        // 새 경로: render 한 번 + 쓰기 중 SHA-256, fsync·fadvise, 매체 재읽기 SHA-256 한 번.
        let out = dir.join("new.out");
        let _ = fs::remove_file(&out);
        let t = Instant::now();
        let mut w = Digest::new(BufWriter::with_capacity(WRITE_BLOCK, File::create(&out).unwrap()));
        render(src, fmt, &mut w).unwrap();
        let (w, len, sha) = w.finish();
        let f = w.into_inner().unwrap();
        f.sync_all().unwrap();
        drop_cache(&f);
        drop(f);
        assert_eq!(digest_file(File::open(&out).unwrap()).unwrap(), (len, sha));
        let new_t = t.elapsed();
        assert_eq!(fs::read(&out).unwrap(), old);
        replyln!(
            "{} plain={} out={} old(write+2 re-render)={:?} new(write+sha+fsync+1 readback)={:?}",
            src.file_name().unwrap().to_string_lossy(),
            plain.len(),
            old.len(),
            old_t,
            new_t
        );
    }
    let t = Instant::now();
    let enc_old = oracle::gzip_encode(&plain);
    let a = t.elapsed();
    let t = Instant::now();
    let enc_new = gzip_encode(&plain);
    let b = t.elapsed();
    assert_eq!(enc_old, enc_new);
    let t = Instant::now();
    let d_old = oracle::gzip_decode(&enc_old, MAX_GUNZIP_BYTES).unwrap();
    let c = t.elapsed();
    let t = Instant::now();
    let d_new = gzip_decode(&enc_new, MAX_GUNZIP_BYTES).unwrap();
    let d = t.elapsed();
    assert_eq!(d_old, d_new);
    let big = Rng(1).bytes(16 << 20, 0);
    let t = Instant::now();
    let mut s = Sha256::new();
    s.update(&big);
    let _ = s.finish();
    replyln!("encode old={a:?} new={b:?} decode old={c:?} new={d:?} sha256(16MiB)={:?}", t.elapsed());
    fs::remove_dir_all(dir).unwrap();
}
