// SPDX-License-Identifier: GPL-3.0-or-later
//! Dalvik 등록과 포터의 DPJNI01 정적 검사가 같은 이름과 서명을 사용한다.
use super::{find_class, register_natives, JniEnv, JniError, NativeMethod};
use core::ffi::CStr;

// jni_registry! 안의 정적 초기화에서만 사용한다. 중간 NUL이나 길이 오류는 빌드 시점에 거부한다.
#[doc(hidden)]
#[macro_export]
macro_rules! jni_symbol_bytes {
    ($value:expr) => {
        const {
            const SYMBOL: &str = $value;
            assert!(
                SYMBOL.len() > 1
                    && SYMBOL.is_ascii()
                    && core::ffi::CStr::from_bytes_with_nul(SYMBOL.as_bytes()).is_ok()
            );
            let mut out = [0; SYMBOL.len()];
            out.copy_from_slice(SYMBOL.as_bytes());
            out
        }
    };
}

/// 첫 번째로 실제 등록에 성공한 클래스만 사용한다. 같은 이름의 순정 클래스가
/// 존재해도 등록에 실패하면 포터가 개명한 다음 클래스를 확인한다.
///
/// # Safety
/// 현재 로컬 프레임의 JNIEnv와 유효한 메서드 표가 필요하다.
pub unsafe fn register_owner<const N: usize>(
    env: JniEnv,
    mut candidate: [u8; N],
    methods: &[NativeMethod],
) -> Result<bool, JniError> {
    // 원래 이름과 $nms1..8을 모두 저장하지 않고 끝의 6바이트만 바꾼다.
    for index in b'0'..=b'8' {
        let [.., marker, b'n', b'm', b's', digit, 0] = &mut candidate[..] else {
            return Err(JniError);
        };
        *marker = if index == b'0' { 0 } else { b'$' };
        *digit = index;
        let name = CStr::from_bytes_until_nul(&candidate).map_err(|_| JniError)?;
        // SAFETY: the owner hook holds the current frame and supplies a terminated candidate.
        if let Some(class) = unsafe { find_class(env, name) }? {
            // SAFETY: the bridge methods match the candidate owner and stay loaded.
            if unsafe { register_natives(env, class, methods) }.is_ok() {
                return Ok(true);
            }
        }
    }
    Ok(false)
}

/// 라이브러리마다 한 번 선언한다. 각 그룹은 별도 앱에서 찾을 클래스 이름,
/// 메서드 배열 생성 함수, 개수 상수와 (Rust 함수, Java 이름, JNI 서명) 목록이다.
/// 클래스명으로 서명표의 L…; 표기와 FindClass의 원래 이름 및 개명 후보를 함께 만든다.
/// 행은 포인터나 내부 패딩 없이 연속하고 표의 시작만 4바이트 정렬한다.
#[macro_export]
macro_rules! jni_registry {
    ($(
        $owner:literal, $methods:ident, $count:ident => [
            $(($function:ident, $name:literal, $signature:literal)),+ $(,)?
        ]
    ),+ $(,)?) => {
        #[repr(C)]
        struct Row<const CLASS: usize, const NAME: usize, const PROTO: usize> {
            class: [u8; CLASS],
            name: [u8; NAME],
            proto: [u8; PROTO],
        }
        $(const $count: usize = [$($name),+].len();)+
        #[repr(C, align(4))]
        struct Table {
            magic: [u8; 8],
            count: u32,
            size: u32,
            $($($function: Row<{ $owner.len() + 3 }, { $name.len() + 1 }, { $signature.len() + 1 }>,)+)+
        }
        static TABLE: Table = Table {
            magic: *b"DPJNI01\0",
            count: (0usize $(+ $count)+) as u32,
            size: (0usize $($(+ core::mem::size_of::<Row<
                { $owner.len() + 3 }, { $name.len() + 1 }, { $signature.len() + 1 }
            >>())+)+) as u32,
            $($($function: Row {
                class: $crate::jni_symbol_bytes!(concat!("L", $owner, ";\0")),
                name: $crate::jni_symbol_bytes!(concat!($name, "\0")),
                proto: $crate::jni_symbol_bytes!(concat!($signature, "\0")),
            },)+)+
        };
        $(fn $methods() -> [$crate::jni::NativeMethod; $count] {
            [$($crate::jni::NativeMethod {
                name: TABLE.$function.name.as_ptr().cast(),
                signature: TABLE.$function.proto.as_ptr().cast(),
                function: $function as *mut core::ffi::c_void,
            }),+]
        })+

        // JNI_OnLoad의 로컬 프레임 안에서만 부른다. DiPO와 iAP2는 서로 다른
        // 앱에 있으므로 첫 성공 뒤에도 다른 소유자 그룹을 검사해야 한다.
        unsafe fn register_bridges(env: $crate::jni::JniEnv) -> Result<(), $crate::jni::JniError> {
            let mut registered = false;
            $(
                // SAFETY: the JNI_OnLoad caller supplies the live local frame.
                // The static table and native method list share this signature.
                registered |= unsafe { $crate::jni::register_owner(
                    env,
                    $crate::jni_symbol_bytes!(concat!($owner, "$nms1\0")),
                    &$methods(),
                ) }?;
            )+
            if registered { Ok(()) } else { Err($crate::jni::JniError) }
        }
    };
}
