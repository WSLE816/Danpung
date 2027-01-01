// SPDX-License-Identifier: GPL-3.0-or-later
//! AA and CarPlay share one cue duration. Only a drained guidance queue
//! can request it. No Android properties are consulted on the audio path.
pub const LEAD_MS: u32 = 100;
