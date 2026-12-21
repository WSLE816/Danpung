// SPDX-License-Identifier: GPL-3.0-or-later
//! Product syntax shared by DCore and the standalone Native DEX porter.
//! Parsing a version is not evidence that any particular rule set fits.

pub fn domestic(product: &str) -> Option<[&str; 5]> {
    let mut parts = product.split('.');
    let [head, region, variant, generation, rev, date] =
        core::array::from_fn(|_| parts.next().unwrap_or(""));
    let ident = |s: &str| {
        !s.is_empty()
            && s.bytes()
                .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b == b'_')
    };
    let digits = |s: &str, len| s.len() == len && s.bytes().all(|b| b.is_ascii_digit());
    let numeric_version = |s: &str| s.strip_prefix('V').is_some_and(|n| digits(n, 3));
    (parts.next().is_none()
        && region == "KOR"
        && ident(head)
        && ident(variant)
        && !numeric_version(variant)
        && numeric_version(generation)
        && generation != "V000"
        && digits(rev, 3)
        && digits(date, 6))
    .then_some([head, variant, generation, rev, date])
}

#[cfg(test)]
mod tests {
    extern crate std;
    use super::domestic;

    #[test]
    fn generation_is_positional_and_only_a_hint() {
        for variant in ["0000", "S5W_M"] {
            for generation in [
                "V001", "V036", "V038", "V039", "V040", "V041", "V100", "V999",
            ] {
                let product = std::format!("NEEV.KOR.{variant}.{generation}.001.261103");
                assert_eq!(
                    domestic(&product),
                    Some(["NEEV", variant, generation, "001", "261103"])
                );
            }
        }
        for p in [
            "NEEV.USA.0000.V041.001.261103",
            "NEEV.KOR.V040.V041.001.261103",
            "NEEV.KOR.0000.V000.001.261103",
            "NEEV.KOR.0000.V41.001.261103",
            "NEEV.KOR.0000.V041.001.261103.",
            "NEEV.KOR.0000.V041.001.26110A",
            "NEEV.KOR.0000.V04X.001.261103",
            "A/B.KOR.0000.V041.001.261103",
            "NEEV.KOR.0000.V041.1.261103",
            "NEEV.KOR.0000.V041.001",
        ] {
            assert!(domestic(p).is_none(), "{p}");
        }
    }
}
