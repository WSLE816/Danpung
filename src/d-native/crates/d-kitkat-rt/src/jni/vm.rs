// SPDX-License-Identifier: GPL-3.0-or-later
//! JNI_OnLoad must already have a JNIEnv. Only callbacks on a detached
//! native thread may acquire and subsequently release their own attachment.

use super::{
    slots::{Detach, VmTable},
    JavaVm, JniEnv, JniError, JNI_VERSION_1_6,
};
use core::ptr;

const DETACHED: i32 = -2;

/// # Safety
/// vm must be the current process's live JavaVM from JNI_OnLoad.
pub unsafe fn get_env(vm: JavaVm) -> Result<JniEnv, JniError> {
    // SAFETY: this interface is the live JavaVM, not a JNIEnv table.
    let get = unsafe { VmTable::open(vm) }?.get_env()?;
    let mut env = ptr::null_mut();
    // SAFETY: GetEnv receives a local out pointer and the supported JNI version.
    if unsafe { get(vm, &mut env, JNI_VERSION_1_6) } != 0 || env.is_null() {
        return Err(JniError);
    }
    Ok(env)
}

#[must_use]
pub struct ThreadEnv {
    vm: JavaVm,
    env: JniEnv,
    detach: Option<Detach>,
}

impl ThreadEnv {
    /// # Safety
    /// The JavaVM and its invocation table must remain alive for the guard.
    /// The caller must keep this guard on the callback thread and may not
    /// independently detach that thread while the guard is alive.
    pub unsafe fn current(vm: JavaVm) -> Option<Self> {
        // SAFETY: the caller pins this VM for the callback.
        let table = unsafe { VmTable::open(vm) }.ok()?;
        let get = table.get_env().ok()?;
        let mut env = ptr::null_mut();
        // SAFETY: GetEnv only writes the local out parameter.
        let status = unsafe { get(vm, &mut env, JNI_VERSION_1_6) };
        let detach = match status {
            0 => None,
            DETACHED => {
                // Resolve both functions before taking ownership.
                let attach = table.attach().ok()?;
                let detach = table.detach().ok()?;
                env = ptr::null_mut();
                // SAFETY: only the detached thread calls AttachCurrentThread,
                // using a local out parameter and the default arguments.
                if unsafe { attach(vm, &mut env, ptr::null_mut()) } != 0 {
                    return None;
                }
                Some(detach)
            }
            _ => return None,
        };
        let thread = Self { vm, env, detach };
        // A broken successful attach with a null JNIEnv still owns a detach.
        (!env.is_null()).then_some(thread)
    }

    pub fn env(&self) -> JniEnv {
        self.env
    }
}

impl Drop for ThreadEnv {
    fn drop(&mut self) {
        if let Some(detach) = self.detach {
            // SAFETY: only this thread's successful attach installed detach.
            unsafe { detach(self.vm) };
        }
    }
}
