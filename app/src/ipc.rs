use ipc_core::{AmServer, Dispatcher, MAX_OUTPUT_BYTES, Reply};
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JObjectArray, JValue};
use jni::{JNIEnv, JavaVM};
use rustix::io::Errno;
use std::io;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard};

const FAILED: i32 = -Errno::IO.raw_os_error();
const INVALID: i32 = -Errno::INVAL.raw_os_error();
const BUSY: i32 = -Errno::BUSY.raw_os_error();
const DISPATCH_FAILURE: &str = "Activity Manager dispatch failed";

enum Listener {
    Stopped,
    Starting,
    Listening(AmServer),
    Stopping,
    Failed(i32),
}

static LISTENER: Mutex<Listener> = Mutex::new(Listener::Stopped);

fn state() -> MutexGuard<'static, Listener> {
    LISTENER
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn errno(error: io::Error) -> i32 {
    -error
        .raw_os_error()
        .filter(|errno| *errno > 0)
        .unwrap_or(Errno::IO.raw_os_error())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_milesarch_rustermux_shared_termux_shell_am_TermuxAmSocketServer_nativeStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    files_root: JByteArray<'_>,
    socket_path: JByteArray<'_>,
    app_uid: i32,
    dispatcher: JObject<'_>,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let Ok(uid) = u32::try_from(app_uid) else {
            return INVALID;
        };
        let Some(files_root) = path(&mut env, files_root) else {
            return INVALID;
        };
        let Some(socket_path) = path(&mut env, socket_path) else {
            return INVALID;
        };
        if dispatcher.is_null() {
            return INVALID;
        }
        let (Ok(vm), Ok(object)) = (env.get_java_vm(), env.new_global_ref(dispatcher)) else {
            return FAILED;
        };
        let callback: Arc<Dispatcher> =
            Arc::new(move |request, uid, id| dispatch(&vm, &object, request, uid, id));

        {
            let mut listener = state();
            match &*listener {
                Listener::Listening(server) if server.is_running() => return 0,
                Listener::Starting | Listener::Stopping => return BUSY,
                _ => *listener = Listener::Starting,
            }
        }
        let outcome = catch_unwind(AssertUnwindSafe(|| {
            AmServer::start(
                Path::new(&files_root),
                Path::new(&socket_path),
                uid,
                callback,
            )
        }));
        let mut listener = state();
        match outcome {
            Ok(Ok(server)) => {
                *listener = Listener::Listening(server);
                0
            }
            Ok(Err(error)) => {
                let result = errno(error);
                *listener = Listener::Failed(result);
                result
            }
            Err(_) => {
                *listener = Listener::Failed(FAILED);
                FAILED
            }
        }
    }))
    .unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_milesarch_rustermux_shared_termux_shell_am_TermuxAmSocketServer_nativeStatus(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> i32 {
    catch_unwind(|| match &*state() {
        Listener::Stopped => 0,
        Listener::Starting => 1,
        Listener::Listening(server) if server.is_running() => 2,
        Listener::Listening(_) => FAILED,
        Listener::Stopping => 3,
        Listener::Failed(error) => *error,
    })
    .unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_milesarch_rustermux_shared_termux_shell_am_TermuxAmSocketServer_nativeStop(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> i32 {
    catch_unwind(|| {
        let server = {
            let mut listener = state();
            if matches!(*listener, Listener::Starting | Listener::Stopping) {
                return BUSY;
            }
            match std::mem::replace(&mut *listener, Listener::Stopping) {
                Listener::Listening(server) => server,
                _ => {
                    *listener = Listener::Stopped;
                    return 0;
                }
            }
        };
        // Joining the listener generation does not wait for Android Binder dispatch.
        let result = match catch_unwind(AssertUnwindSafe(|| server.stop())) {
            Ok(Ok(())) => 0,
            Ok(Err(error)) => errno(error),
            Err(_) => FAILED,
        };
        drop(server);
        *state() = if result == 0 {
            Listener::Stopped
        } else {
            Listener::Failed(result)
        };
        result
    })
    .unwrap_or(FAILED)
}

fn path(env: &mut JNIEnv<'_>, input: JByteArray<'_>) -> Option<String> {
    if input.is_null() || env.get_array_length(&input).ok()? > 4096 {
        return None;
    }
    let bytes = env.convert_byte_array(&input).ok()?;
    if bytes.contains(&0) {
        return None;
    }
    String::from_utf8(bytes).ok()
}

fn dispatch(vm: &JavaVM, object: &GlobalRef, request: &str, uid: u32, id: u64) -> Reply {
    let Ok(mut env) = vm.attach_current_thread() else {
        return Reply::failure(DISPATCH_FAILURE);
    };
    let result = env.with_local_frame(12, |env| {
        let data = env.byte_array_from_slice(request.as_bytes())?;
        let reply = env
            .call_method(
                object.as_obj(),
                "dispatch",
                "([BIJ)[[B",
                &[
                    JValue::Object(data.as_ref()),
                    JValue::Int(uid as i32),
                    JValue::Long(id as i64),
                ],
            )?
            .l()?;
        let reply = JObjectArray::from(reply);
        if reply.is_null() || env.get_array_length(&reply)? != 3 {
            return Ok(None);
        }
        let status = read_field(env, &reply, 0, 4)?;
        let stdout = read_field(env, &reply, 1, MAX_OUTPUT_BYTES)?;
        let stderr = read_field(env, &reply, 2, MAX_OUTPUT_BYTES)?;
        let (Some(status), Some(stdout), Some(stderr)) = (status, stdout, stderr) else {
            return Ok(None);
        };
        Ok::<_, jni::errors::Error>(<[u8; 4]>::try_from(status).ok().map(|status| Reply {
            status: i32::from_be_bytes(status),
            stdout,
            stderr,
        }))
    });
    match result {
        Ok(Some(reply)) => reply,
        _ => {
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            Reply::failure(DISPATCH_FAILURE)
        }
    }
}

fn read_field(
    env: &mut JNIEnv<'_>,
    fields: &JObjectArray<'_>,
    index: i32,
    limit: usize,
) -> jni::errors::Result<Option<Vec<u8>>> {
    let array = JByteArray::from(env.get_object_array_element(fields, index)?);
    if array.is_null() || env.get_array_length(&array)? as usize > limit {
        return Ok(None);
    }
    env.convert_byte_array(&array).map(Some)
}
