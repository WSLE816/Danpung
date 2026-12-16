//! LPD1. Every length is checked against the input or the bounded output before it is used.
use super::md5;

pub const MAX_OUT: usize = 12 << 20;
const MAX_RAW: usize = 16 << 20;

fn word(data: &[u8], at: usize) -> Result<u32, String> {
    let bytes = data.get(at..at + 4).ok_or("truncated LPD1 word")?;
    Ok(u32::from_le_bytes(bytes.try_into().unwrap()))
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
    if controls > data.len().saturating_sub(4) / 12 {
        return Err("truncated LPD1 controls".into());
    }
    let diff_at = 4 + controls * 12;
    let diff_len = word(&data, diff_at)? as usize;
    let start = diff_at + 4;
    let extra_at = start
        .checked_add(diff_len)
        .filter(|&i| i <= data.len())
        .ok_or("truncated LPD1 differences")?;
    let diff = &data[start..extra_at];
    let extra_len = word(&data, extra_at)? as usize;
    let extra = &data[extra_at + 4..];
    if extra_len != extra.len() {
        return Err("truncated LPD1 literals".into());
    }
    let mut output = Vec::with_capacity(size);
    let (mut old, mut di, mut ei) = (0i64, 0usize, 0usize);
    for control in data[4..diff_at].chunks_exact(12) {
        let (x, y, z) = (
            word(control, 0)? as i32,
            word(control, 4)? as i32,
            word(control, 8)? as i32,
        );
        if x < 0 || y < 0 {
            return Err("invalid LPD1 control".into());
        }
        let (x, y) = (x as usize, y as usize);
        if x > size - output.len()
            || y > size - output.len() - x
            || x > diff.len() - di
            || y > extra.len() - ei
        {
            return Err("LPD1 control exceeds input or output".into());
        }
        // BSDIFF treats source bytes outside the file as zero. Intersect each
        // run once in signed coordinates, including seeks beyond 32-bit usize.
        let run = &diff[di..di + x];
        let begin = output.len();
        output.extend_from_slice(run);
        let lo = old.max(0);
        let hi = (old + x as i64).min(source.len() as i64);
        if lo < hi {
            let at = begin + (lo - old) as usize;
            for (v, base) in output[at..].iter_mut().zip(&source[lo as usize..hi as usize]) {
                *v = v.wrapping_add(*base);
            }
        }
        output.extend_from_slice(&extra[ei..ei + y]);
        old += x as i64 + i64::from(z);
        di += x;
        ei += y;
    }
    if output.len() != size || di != diff.len() || ei != extra.len() || md5(&output) != output_md5 {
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
        patch[56..60].copy_from_slice(&(-1i32).to_le_bytes());
        assert!(restore(&patch).is_err());
    }
}
