//! LPD1. Every length is checked against the input or the bounded output before it is used.
use super::md5;

pub const MAX_OUT: usize = 12 << 20;
const MAX_RAW: usize = 16 << 20;

fn word(data: &[u8], at: usize) -> Result<u32, String> {
    let bytes = data.get(at..).and_then(<[_]>::first_chunk).ok_or("truncated LPD1 word")?;
    Ok(u32::from_le_bytes(*bytes))
}

pub fn payload(delta: &[u8]) -> Result<Vec<u8>, String> {
    let data = delta.get(52..).ok_or("truncated LPD1 header")?;
    if delta.get(..4) != Some(b"LPD1") || word(delta, 48)? as usize != data.len() {
        return Err("invalid LPD1 header or payload length".into());
    }
    match word(delta, 44)? {
        0 if data.len() <= MAX_RAW => Ok(data.to_vec()),
        1 => miniz_oxide::inflate::decompress_to_vec_with_limit(data, MAX_RAW)
            .map_err(|_| "invalid or oversized LPD1 DEFLATE stream".into()),
        _ => Err("unsupported LPD1 compression".into()),
    }
}

pub fn apply(
    source: &[u8],
    delta: &[u8],
    input_md5: &str,
    output_md5: &str,
) -> Result<Vec<u8>, String> {
    let data = payload(delta)?;
    let size = word(delta, 24)? as usize;
    if word(delta, 4)? as usize != source.len()
        || size > MAX_OUT
        || super::hex(&delta[8..24]) != input_md5
        || super::hex(&delta[28..44]) != output_md5
    {
        return Err("LPD1 disagrees with the approved input or output".into());
    }
    let controls = word(&data, 0)? as usize;
    let (table, body) = data.get(4..).and_then(|s| s.split_at_checked(controls.checked_mul(12)?))
        .ok_or("truncated LPD1 controls")?;
    let diff_len = word(body, 0)? as usize;
    let (mut diff, literals) = body.get(4..).and_then(|s| s.split_at_checked(diff_len))
        .ok_or("truncated LPD1 differences")?;
    let extra_len = word(literals, 0)? as usize;
    let mut extra = literals.get(4..).ok_or("truncated LPD1 literals")?;
    if extra_len != extra.len() {
        return Err("truncated LPD1 literals".into());
    }
    let mut output = Vec::with_capacity(size);
    let mut old = 0i64;
    for control in table.as_chunks::<12>().0 {
        let (x, y, z) = (
            word(control, 0)? as i32,
            word(control, 4)? as i32,
            word(control, 8)? as i32,
        );
        if x < 0 || y < 0 {
            return Err("invalid LPD1 control".into());
        }
        let (x, y) = (x as usize, y as usize);
        let remaining = size.checked_sub(output.len()).ok_or("LPD1 output exceeds limit")?;
        if x > remaining || y > remaining - x {
            return Err("LPD1 control exceeds output".into());
        }
        let (run, tail) = diff.split_at_checked(x).ok_or("truncated LPD1 differences")?;
        diff = tail;
        let (literal, tail) = extra.split_at_checked(y).ok_or("truncated LPD1 literals")?;
        extra = tail;
        // Intersect in signed coordinates. The control table is bounded by
        // MAX_RAW and each seek is i32, so the running offset fits in i64.
        let begin = output.len();
        output.extend_from_slice(run);
        let lo = old.max(0);
        let hi = (old + x as i64).min(source.len() as i64);
        if lo < hi {
            let at = begin + (lo - old) as usize;
            let target = output.get_mut(at..).ok_or("LPD1 output position")?;
            let base = source.get(lo as usize..hi as usize).ok_or("LPD1 input position")?;
            for (v, base) in target.iter_mut().zip(base) {
                *v = v.wrapping_add(*base);
            }
        }
        output.extend_from_slice(literal);
        old += x as i64 + i64::from(z);
    }
    if output.len() != size || !diff.is_empty() || !extra.is_empty() || md5(&output) != output_md5 {
        return Err("LPD1 output or payload consumption mismatch".into());
    }
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_seeks_zero_fill_and_preserve_literal_boundaries() {
        let source = [255u8, 7, 23];
        // Walk through both edges, then beyond usize::MAX on ARM and back.
        let controls: [(i32, i32, i32); 7] = [
            (0, 1, -2),
            (7, 1, i32::MAX),
            (0, 0, i32::MAX),
            (1, 0, -i32::MAX),
            (0, 0, -i32::MAX),
            (1, 0, -7),
            (2, 0, 0),
        ];
        let expected = [44u8, 1, 1, 0, 8, 24, 1, 1, 55, 1, 1, 0, 8];
        let mut body = (controls.len() as u32).to_le_bytes().to_vec();
        for (x, y, z) in controls {
            for v in [x, y, z] {
                body.extend_from_slice(&v.to_le_bytes());
            }
        }
        body.extend_from_slice(&11u32.to_le_bytes());
        body.extend_from_slice(&[1; 11]);
        body.extend_from_slice(&2u32.to_le_bytes());
        body.extend_from_slice(&[44, 55]);
        let mut patch = b"LPD1".to_vec();
        patch.extend_from_slice(&(source.len() as u32).to_le_bytes());
        patch.extend_from_slice(&::md5::compute(source).0);
        patch.extend_from_slice(&(expected.len() as u32).to_le_bytes());
        patch.extend_from_slice(&::md5::compute(expected).0);
        patch.extend_from_slice(&0u32.to_le_bytes());
        patch.extend_from_slice(&(body.len() as u32).to_le_bytes());
        patch.extend_from_slice(&body);
        let restore = |p: &[u8]| apply(&source, p, &md5(&source), &md5(&expected));
        assert_eq!(restore(&patch).unwrap(), expected);
        // Recompute the outer length so truncation reaches the control,
        // difference and literal readers rather than just the header guard.
        for end in 52..patch.len() {
            let mut short = patch[..end].to_vec();
            short[48..52].copy_from_slice(&((end - 52) as u32).to_le_bytes());
            assert!(restore(&short).is_err(), "accepted prefix {end}");
        }
        patch[56..60].copy_from_slice(&(-1i32).to_le_bytes());
        assert!(restore(&patch).is_err());
    }
}
