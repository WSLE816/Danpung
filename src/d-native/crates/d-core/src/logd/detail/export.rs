// SPDX-License-Identifier: GPL-3.0-or-later
//! USB export also accepts segments written by older builds. Revalidate
//! their headers, run privacy checks, and reuse bounded scratch storage.
use super::{
    cat, dig_le, folded, has, has2, has_identifier, ifs, possible_name_cut, private_label,
    scan::scan_export, scrub_probe_prefix, secret_payload, sh, sub, typed_probe_header_clean,
    typed_probe_line, wc, wn, Masker, B, NAMEK_INDEX, PRIV_INDEX,
};
use crate::logd::records;
use std::borrow::Cow;

#[derive(Clone, Copy)]
enum ExportClass {
    Borrowed,
    Typed,
    General,
    Withheld,
}

#[derive(Clone, Copy)]
enum ExportReason {
    Unchanged,
    Schema,
    Number,
    Mask,
    Private,
    Secret,
    Identity,
    Long,
}

enum ExportValue {
    Raw,
    Scratch,
    Owned(B),
    Rejected,
}

#[derive(Default)]
pub(crate) struct DetailExport {
    edits: Vec<(usize, usize)>,
    row: B,
    classes: [u64; 4],
    reasons: [u64; 8],
    input_bytes: u64,
    output_bytes: u64,
    scratch_growths: u64,
    owned_rows: u64,
}

impl DetailExport {
    fn prepare(&mut self, logical: &str, raw: &[u8]) -> ExportValue {
        let caps = (self.edits.capacity(), self.row.capacity());
        let (value, class, reason) = self.classify(logical, raw);
        self.scratch_growths +=
            u64::from(caps.0 != self.edits.capacity()) + u64::from(caps.1 != self.row.capacity());
        self.classes[class as usize] += 1;
        self.reasons[reason as usize] += 1;
        self.input_bytes += raw.len() as u64;
        self.output_bytes += match &value {
            ExportValue::Raw => raw.len() as u64,
            ExportValue::Scratch => self.row.len() as u64,
            ExportValue::Owned(row) => {
                self.owned_rows += 1;
                row.len() as u64
            }
            ExportValue::Rejected => 10,
        };
        value
    }

    fn classify(&mut self, logical: &str, raw: &[u8]) -> (ExportValue, ExportClass, ExportReason) {
        let scan = scan_export(raw, &mut self.edits);
        let stamped = sh::stamp_shape(sub(raw, 0, 18));
        if scan.schema {
            if let Some(value) = typed_export(raw, scan.separator, stamped) {
                return match value {
                    Cow::Borrowed(b"<WITHHELD>") => (
                        ExportValue::Rejected,
                        ExportClass::Withheld,
                        ExportReason::Schema,
                    ),
                    Cow::Borrowed(_) => {
                        (ExportValue::Raw, ExportClass::Typed, ExportReason::Schema)
                    }
                    Cow::Owned(bytes) => (
                        ExportValue::Owned(bytes),
                        ExportClass::Typed,
                        ExportReason::Schema,
                    ),
                };
            }
        }
        if scan.legacy {
            let (row, reason) = export_line_sanitized(logical, raw, stamped, true);
            let class = match reason {
                ExportReason::Private | ExportReason::Secret | ExportReason::Identity => {
                    ExportClass::Withheld
                }
                _ => ExportClass::General,
            };
            let value = match row {
                Cow::Borrowed(bytes) if core::ptr::eq(bytes, raw) => ExportValue::Raw,
                other => ExportValue::Owned(other.into_owned()),
            };
            return (value, class, reason);
        }
        if self.edits.is_empty() {
            return (
                ExportValue::Raw,
                ExportClass::Borrowed,
                ExportReason::Unchanged,
            );
        }
        // The oracle rejoins IFS words with single spaces only if a substitution
        // took place. Accumulate each unchanged span before copying it once.
        self.row.clear();
        let mut pos = 0;
        let mut edit = self.edits.iter().peekable();
        for token in raw.split(ifs) {
            if !token.is_empty() {
                if !self.row.is_empty() {
                    self.row.push(b' ');
                }
                let end = pos + token.len();
                let mut start = pos;
                while let Some(&&(a, b)) = edit.peek() {
                    if a >= end {
                        break;
                    }
                    let Some(span) = raw.get(start..a).filter(|_| a < b && b <= end) else {
                        return (
                            ExportValue::Rejected,
                            ExportClass::Withheld,
                            ExportReason::Mask,
                        );
                    };
                    self.row.extend_from_slice(span);
                    self.row.extend_from_slice(b"<NUM>");
                    start = b;
                    edit.next();
                }
                let Some(span) = raw.get(start..end) else {
                    return (
                        ExportValue::Rejected,
                        ExportClass::Withheld,
                        ExportReason::Mask,
                    );
                };
                self.row.extend_from_slice(span);
            }
            pos += token.len() + 1;
        }
        (
            ExportValue::Scratch,
            ExportClass::General,
            ExportReason::Number,
        )
    }

    pub(crate) fn line<'a>(&'a mut self, logical: &str, raw: &'a [u8]) -> Cow<'a, [u8]> {
        match self.prepare(logical, raw) {
            ExportValue::Raw => Cow::Borrowed(raw),
            ExportValue::Scratch => Cow::Borrowed(&self.row),
            ExportValue::Owned(row) => Cow::Owned(row),
            ExportValue::Rejected => Cow::Borrowed(b"<WITHHELD>"),
        }
    }

    pub(crate) fn long_line(&mut self, consumed_bytes: usize) {
        self.classes[ExportClass::Withheld as usize] += 1;
        self.reasons[ExportReason::Long as usize] += 1;
        self.input_bytes += consumed_bytes as u64;
        self.output_bytes += 10;
    }

    pub(crate) fn report(&self) -> String {
        let [borrowed, typed, general, withheld] = self.classes;
        let [unchanged, schema, number, mask, private, secret, identity, long] = self.reasons;
        format!(
            "SANITIZE borrowed={borrowed} typed={typed} general={general} withheld={withheld} input_line_bytes={} output_line_bytes={} scratch_growths={} owned_rows={} unchanged={unchanged} schema={schema} number={number} mask={mask} private={private} secret={secret} identity={identity} long={long}",
            self.input_bytes, self.output_bytes, self.scratch_growths, self.owned_rows,
        )
    }
}

/// Reapply privacy rules to older archives before copying text to USB.
pub(crate) fn export_line<'a>(name: &str, raw: &'a [u8]) -> Cow<'a, [u8]> {
    let mut scratch = DetailExport::default();
    match scratch.prepare(name, raw) {
        ExportValue::Raw => Cow::Borrowed(raw),
        ExportValue::Scratch => Cow::Owned(scratch.row),
        ExportValue::Owned(row) => Cow::Owned(row),
        ExportValue::Rejected => Cow::Borrowed(b"<WITHHELD>"),
    }
}

#[cfg(test)]
pub(crate) fn export_line_oracle<'a>(name: &str, raw: &'a [u8]) -> Cow<'a, [u8]> {
    let separator = raw.windows(2).position(|pair| pair == b": ");
    let stamped = sh::stamp_shape(sub(raw, 0, 18));
    typed_export(raw, separator, stamped)
        .unwrap_or_else(|| export_line_sanitized(name, raw, stamped, false).0)
}

fn typed_export(raw: &[u8], separator: Option<usize>, stamped: bool) -> Option<Cow<'_, [u8]>> {
    if let Some(i) = separator {
        let header = sub(raw, 0, i);
        let body = sub(raw, i.wrapping_add(2), raw.len());
        let tag = if stamped && header.get(18) == Some(&b' ') && wc(header) >= 6 {
            wn(header, 5)
        } else {
            sh::trim_start(header)
        };
        if typed_probe_header_clean(header) && records::validated_diagnostic(wn(header, 5), body) {
            return Some(Cow::Borrowed(raw));
        }
        if let Some(verified_body) = records::verified_probe_body(tag, body)
            .filter(|_| !raw.iter().any(|c| c.is_ascii_control() && *c != b'\t'))
        {
            let (clean_header, _) = scrub_probe_prefix(header);
            return Some(Cow::Owned(cat(&[&clean_header, b": ", &verified_body])));
        }
        if records::lossless_probe_candidate(tag, body) {
            return Some(Cow::Borrowed(b"<WITHHELD>"));
        }
    } else if typed_probe_line(raw) {
        return Some(Cow::Borrowed(raw));
    }
    None
}

/// The recorder writes `MM-DD HH:MM:SS.mmm PID TID L TAG: `. A clock that ends
/// in `.0xx` in front of two four-digit ids looks like a phone number. Leave
/// out the clock alone and only for that exact start. PID, TID, tag and
/// message are still checked, and so is the whole of any other line.
fn past_recorder_clock(line: &[u8]) -> Option<&[u8]> {
    let (clock, rest) = line.split_at_checked(19)?;
    let mut words = rest.splitn(4, |c| *c == b' ');
    let mut id = || {
        words
            .next()
            .is_some_and(|w| dig_le(w, 7) && !w.starts_with(b"0"))
    };
    (clock.last() == Some(&b' ')
        && sh::stamp_shape(sub(clock, 0, 18))
        && id()
        && id()
        && matches!(
            words.next(),
            Some([b'V' | b'D' | b'I' | b'W' | b'E' | b'F'])
        )
        && words.next().is_some())
    .then_some(rest)
}

fn export_line_sanitized<'a>(
    name: &str,
    raw: &'a [u8],
    stamped: bool,
    fast: bool,
) -> (Cow<'a, [u8]>, ExportReason) {
    let mut space = [0; 512];
    let lc = folded(raw, &mut space);
    let stamp = if stamped { sub(raw, 0, 18) } else { b"" };
    let withheld = || {
        if stamp.is_empty() {
            b"<WITHHELD>".to_vec()
        } else {
            cat(&[stamp, b" <WITHHELD>"])
        }
    };
    if has(raw, b"media v=2 ") {
        return (Cow::Owned(withheld()), ExportReason::Secret);
    }
    if private_label(&lc) || sh::private_detail_field(&lc) {
        return (
            Cow::Owned(cat(&[&withheld(), &sh::private_detail_numbers(&lc)])),
            ExportReason::Private,
        );
    }
    if (name.starts_with("conn.txt") && has(&lc, b"btdump v=1"))
        || PRIV_INDEX.occurs_in(&lc)
        || has2(&lc, b"avwidget", b"filename")
        || sh::private_network_text(&lc)
        || lc.starts_with(b"pi=")
        || lc.starts_with(b"pi:")
        || lc.starts_with(b"pi ")
        || secret_payload(&lc)
        || raw.iter().any(|c| c.is_ascii_control() && *c != b'\t')
    {
        return (Cow::Owned(withheld()), ExportReason::Secret);
    }
    let mut line = sh::mask_phone_spans(raw);
    let phone_changed = matches!(line, Cow::Owned(_));
    if sh::private_detail_identity(past_recorder_clock(&line).unwrap_or(&line)) {
        return (Cow::Owned(withheld()), ExportReason::Identity);
    }
    let mut masker = Masker::default();
    let check_names = if fast {
        possible_name_cut(&line)
    } else {
        NAMEK_INDEX.occurs_in(&line)
    };
    if check_names && !masker.mask_names(line.to_mut())
        // Name redaction can expose a new pattern. Scan the edited line
        // before skipping the token walk. The oracle always walks all words.
        || (!fast || has_identifier(&line)) && !masker.mask_line_impl(&mut line, fast)
    {
        return (Cow::Owned(withheld()), ExportReason::Secret);
    }
    let changed = phone_changed || masker.hits != 0 || masker.nhits != 0;
    (
        line,
        if changed {
            ExportReason::Mask
        } else {
            ExportReason::Unchanged
        },
    )
}
