// SPDX-License-Identifier: GPL-3.0-or-later
//! Sole pattern catalogue. Only the manifest is linked into DCore. The
//! encoder is a host tool and a unit test, never an input parser in the HU.
pub const CASES: [(&str, u8, &str); 12] = [
    ("a", 11, "lane,tbt"),
    ("b", 9, "lane,tbt"),
    ("c", 9, "lane,tbt"),
    ("d", 9, "lane,tbt,remain"),
    ("f", 5, "lane,tbt,sub"),
    ("g", 4, "lane,tbt"),
    ("h", 17, "lane,tbt"),
    ("i", 5, "lane,tbt"),
    ("j", 4, "lane,tbt"),
    ("k", 11, "lane,tbt"),
    ("l", 8, "lane,tbt,trap"),
    ("e", 7, "lane,tbt,clunew"),
];
