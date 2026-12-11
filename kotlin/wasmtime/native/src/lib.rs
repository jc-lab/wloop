// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! JNI bridge for `kr.jclab.wloop.wasmtime.Native`.
//!
//! The Kotlin side owns all wloop logic; this crate only compiles modules, instantiates them with host functions
//! that call back into Java, calls exports and exposes linear memory.
//!
//! Values cross the boundary through a per-instance array of `u64` slots that Java sees as a direct `ByteBuffer`
//! (native byte order), so neither direction allocates Java arrays per call:
//!
//! - `slots[0]`, `slots[1]`: the exported memory's current size in bytes and base address. Rewritten before every
//!   upcall into Java and after every call, so Java can tell when its memory view is stale.
//! - `slots[2..]`: arguments in, results out. i32 is sign-extended, f32/f64 are raw bits.
//!
//! Every entry point runs on the instance's loop thread; host functions call back into Java on that same thread.

use std::cell::Cell;
use std::mem::MaybeUninit;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;

use jni::JNIEnv;
use jni::objects::{GlobalRef, JByteArray, JClass, JMethodID, JObject, JString, JValueOwned};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jint, jlong, jobject, jobjectArray, jvalue};
use wasmtime::{
    AsContextMut, Caller, Config, Engine, ExternType, Func, FuncType, Instance, Memory, Module, OptLevel,
    Store, StoreContextMut, Trap, ValRaw, ValType,
};

const EXCEPTION: &str = "kr/jclab/wloop/wasmtime/WasmtimeException";
const HEADER: usize = 2;

/// Per-store data.
struct Host {
    /// JNIEnv of the thread currently inside this store (set at every entry point).
    env: *mut jni::sys::JNIEnv,
    dispatcher: GlobalRef,
    invoke: JMethodID,
    slots: *mut u64,
    memory: Option<Memory>,
    /// The innermost active `Caller` while Java runs inside a host function; nested calls go through it.
    caller: *const Cell<*mut ()>,
}

struct Inst {
    store: Store<Host>,
    exports: Vec<Option<(Func, Vec<u8>, Vec<u8>)>>,
    slots: Box<[u64]>,
    caller: Box<Cell<*mut ()>>,
    error: Option<String>,
}

impl Inst {
    /// The context to run in: the active `Caller` when re-entered from a host function, else the store itself.
    fn ctx(&mut self) -> StoreContextMut<'_, Host> {
        let c = self.caller.get();
        if c.is_null() {
            self.store.as_context_mut()
        } else {
            // SAFETY: set by `host_call` to a `Caller` that outlives the Java upcall we are nested in.
            unsafe { (*(c as *mut Caller<'_, Host>)).as_context_mut() }
        }
    }
}

fn code(t: &ValType) -> u8 {
    match t {
        ValType::I32 => b'i',
        ValType::I64 => b'I',
        ValType::F32 => b'f',
        ValType::F64 => b'F',
        ValType::V128 => b'v',
        ValType::Ref(_) => b'r',
    }
}

fn codes(ft: &FuncType) -> (Vec<u8>, Vec<u8>) {
    (ft.params().map(|t| code(&t)).collect(), ft.results().map(|t| code(&t)).collect())
}

fn to_raw(v: u64, t: u8) -> ValRaw {
    match t {
        b'i' => ValRaw::i32(v as i32),
        b'I' => ValRaw::i64(v as i64),
        b'f' => ValRaw::f32(v as u32),
        _ => ValRaw::f64(v),
    }
}

fn from_raw(v: &ValRaw, t: u8) -> u64 {
    match t {
        b'i' => v.get_i32() as i64 as u64,
        b'I' => v.get_i64() as u64,
        b'f' => v.get_f32() as u64,
        _ => v.get_f64(),
    }
}

fn write_header(ctx: &mut StoreContextMut<'_, Host>) {
    let (size, base) = match ctx.data().memory {
        Some(m) => (m.data_size(&*ctx) as u64, m.data_ptr(&*ctx) as u64),
        None => (0, 0),
    };
    let slots = ctx.data().slots;
    // SAFETY: `slots` points at the instance's slot array, at least HEADER long.
    unsafe {
        *slots = size;
        *slots.add(1) = base;
    }
}

fn describe(e: &wasmtime::Error) -> String {
    if let Some(t) = e.downcast_ref::<Trap>() {
        return t.to_string();
    }
    format!("{e:#}")
}

fn throw(env: &mut JNIEnv, msg: &str) {
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new(EXCEPTION, msg);
    }
}

/// Runs `f`, turning errors and panics into a pending Java exception and `default`.
fn guard<'a, T>(env: &mut JNIEnv<'a>, default: T, f: impl FnOnce(&mut JNIEnv<'a>) -> Result<T, String>) -> T {
    match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(v)) => v,
        Ok(Err(msg)) => {
            throw(env, &msg);
            default
        }
        Err(p) => {
            let msg = p
                .downcast_ref::<&str>()
                .map(|s| s.to_string())
                .or_else(|| p.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown panic".into());
            throw(env, &format!("wloop-wasmtime-jni panicked: {msg}"));
            default
        }
    }
}

fn err<E: std::fmt::Display>(e: E) -> String {
    e.to_string()
}

/// # Safety
/// `h` must come from `engineNew`/`moduleNew`/`instanceNew` and not be freed.
unsafe fn borrow<'a, T>(h: jlong) -> &'a mut T {
    unsafe { &mut *(h as *mut T) }
}

// ---------------------------------------------------------------------------------------------------------------
// Engine and module
// ---------------------------------------------------------------------------------------------------------------

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_engineNew(
    mut env: JNIEnv,
    _: JClass,
    signals_based_traps: jboolean,
    max_wasm_stack: jlong,
    optimize: jboolean,
) -> jlong {
    guard(&mut env, 0, |_| {
        let mut c = Config::new();
        let signals = signals_based_traps != 0;
        c.signals_based_traps(signals);
        if !signals {
            // Spectre mitigations for heap/table bounds checks rely on faulting loads (see Config::signals_based_traps).
            unsafe {
                c.cranelift_flag_set("enable_heap_access_spectre_mitigation", "false");
                c.cranelift_flag_set("enable_table_access_spectre_mitigation", "false");
            }
        }
        // Engine::new checks max_wasm_stack against async_stack_size even though async is not compiled in.
        c.async_stack_size(max_wasm_stack as usize);
        c.max_wasm_stack(max_wasm_stack as usize);
        c.cranelift_opt_level(if optimize != 0 { OptLevel::Speed } else { OptLevel::None });
        c.parallel_compilation(true);
        let engine = Engine::new(&c).map_err(|e| format!("{e:#}"))?;
        Ok(Box::into_raw(Box::new(engine)) as jlong)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_engineFree(_: JNIEnv, _: JClass, engine: jlong) {
    if engine != 0 {
        drop(unsafe { Box::from_raw(engine as *mut Engine) });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_moduleNew(
    mut env: JNIEnv,
    _: JClass,
    engine: jlong,
    wasm: JByteArray,
) -> jlong {
    guard(&mut env, 0, |env| {
        let engine = unsafe { borrow::<Engine>(engine) };
        let bytes = env.convert_byte_array(&wasm).map_err(err)?;
        let module = Module::new(engine, &bytes).map_err(|e| format!("{e:#}"))?;
        Ok(Box::into_raw(Box::new(module)) as jlong)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_moduleFree(_: JNIEnv, _: JClass, module: jlong) {
    if module != 0 {
        drop(unsafe { Box::from_raw(module as *mut Module) });
    }
}

fn extern_desc(t: &ExternType) -> String {
    match t {
        ExternType::Func(ft) => {
            let (p, r) = codes(ft);
            format!("func\0{}\0{}", String::from_utf8_lossy(&p), String::from_utf8_lossy(&r))
        }
        ExternType::Memory(_) => "memory\0\0".into(),
        ExternType::Table(_) => "table\0\0".into(),
        ExternType::Global(_) => "global\0\0".into(),
        ExternType::Tag(_) => "tag\0\0".into(),
    }
}

fn string_array(env: &mut JNIEnv, items: Vec<String>) -> Result<jobjectArray, String> {
    let arr = env.new_object_array(items.len() as i32, "java/lang/String", JObject::null()).map_err(err)?;
    for (i, s) in items.iter().enumerate() {
        let js = env.new_string(s).map_err(err)?;
        env.set_object_array_element(&arr, i as i32, &js).map_err(err)?;
        env.delete_local_ref(js).map_err(err)?;
    }
    Ok(arr.into_raw())
}

/// Each entry: `module \0 name \0 kind \0 params \0 results` (value types as i/I/f/F/v/r).
#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_moduleImports(
    mut env: JNIEnv,
    _: JClass,
    module: jlong,
) -> jobjectArray {
    guard(&mut env, ptr::null_mut(), |env| {
        let module = unsafe { borrow::<Module>(module) };
        let items = module.imports().map(|i| format!("{}\0{}\0{}", i.module(), i.name(), extern_desc(&i.ty()))).collect();
        string_array(env, items)
    })
}

/// Each entry: `name \0 kind \0 params \0 results`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_moduleExports(
    mut env: JNIEnv,
    _: JClass,
    module: jlong,
) -> jobjectArray {
    guard(&mut env, ptr::null_mut(), |env| {
        let module = unsafe { borrow::<Module>(module) };
        let items = module.exports().map(|e| format!("{}\0{}", e.name(), extern_desc(&e.ty()))).collect();
        string_array(env, items)
    })
}

// ---------------------------------------------------------------------------------------------------------------
// Instance
// ---------------------------------------------------------------------------------------------------------------

/// Upcall for import `idx`: arguments to the slots, `dispatcher.invoke(idx)`, results from the slots.
fn host_call(mut caller: Caller<'_, Host>, vals: &mut [MaybeUninit<ValRaw>], idx: i32, params: &[u8], results: &[u8]) -> wasmtime::Result<()> {
    {
        let mut ctx = caller.as_context_mut();
        write_header(&mut ctx);
    }
    let h = caller.data();
    let (env, slots, dispatcher, invoke, cell) = (h.env, h.slots, h.dispatcher.as_obj().as_raw(), h.invoke, h.caller);
    for (k, &t) in params.iter().enumerate() {
        // SAFETY: wasmtime initialised the parameters; the slot array is sized for every signature of the module.
        unsafe { *slots.add(HEADER + k) = from_raw(vals[k].assume_init_ref(), t) };
    }
    // SAFETY: `cell` lives in the boxed Inst that owns this store.
    let cell = unsafe { &*cell };
    let prev = cell.replace(&mut caller as *mut Caller<'_, Host> as *mut ());
    let r = {
        // SAFETY: `env` is the JNIEnv of this thread, set by the entry point that started this wasm call.
        let mut env = unsafe { JNIEnv::from_raw(env) }.map_err(|e| wasmtime::format_err!("{e}"))?;
        let obj = unsafe { JObject::from_raw(dispatcher) };
        let r = unsafe { env.call_method_unchecked(&obj, invoke, ReturnType::Primitive(Primitive::Int), &[jvalue { i: idx }]) };
        std::mem::forget(obj); // borrowed global reference: not ours to delete
        match r {
            Ok(JValueOwned::Int(0)) => Ok(()),
            Ok(_) => Err(wasmtime::format_err!("host function failed")),
            Err(_) => {
                // An exception escaped the dispatcher (it catches everything it can): drop it and trap.
                let _ = env.exception_clear();
                Err(wasmtime::format_err!("host function threw"))
            }
        }
    };
    cell.set(prev);
    r?;
    for (k, &t) in results.iter().enumerate() {
        vals[k] = MaybeUninit::new(to_raw(unsafe { *slots.add(HEADER + k) }, t));
    }
    Ok(())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_instanceNew(
    mut env: JNIEnv,
    _: JClass,
    engine: jlong,
    module: jlong,
    dispatcher: JObject,
) -> jlong {
    guard(&mut env, 0, |env| {
        let engine = unsafe { borrow::<Engine>(engine) };
        let module = unsafe { borrow::<Module>(module) };
        let class = env.get_object_class(&dispatcher).map_err(err)?;
        let invoke = env.get_method_id(&class, "invoke", "(I)I").map_err(err)?;
        let dispatcher = env.new_global_ref(&dispatcher).map_err(err)?;

        let mut width = 1usize;
        for i in module.imports() {
            if let ExternType::Func(ft) = i.ty() {
                width = width.max(ft.params().len()).max(ft.results().len());
            }
        }
        for e in module.exports() {
            if let ExternType::Func(ft) = e.ty() {
                width = width.max(ft.params().len()).max(ft.results().len());
            }
        }
        let mut inst = Box::new(Inst {
            store: Store::new(
                engine,
                Host {
                    env: env.get_raw(),
                    dispatcher,
                    invoke,
                    slots: ptr::null_mut(),
                    memory: None,
                    caller: ptr::null(),
                },
            ),
            exports: Vec::new(),
            slots: vec![0u64; HEADER + width].into_boxed_slice(),
            caller: Box::new(Cell::new(ptr::null_mut())),
            error: None,
        });
        let slots = inst.slots.as_mut_ptr();
        let caller: *const Cell<*mut ()> = &*inst.caller;
        {
            let h = inst.store.data_mut();
            h.slots = slots;
            h.caller = caller;
        }

        let mut externs = Vec::new();
        for (idx, i) in module.imports().enumerate() {
            let ExternType::Func(ft) = i.ty() else {
                return Err(format!("import {}.{}: only function imports are supported", i.module(), i.name()));
            };
            let (params, results) = codes(&ft);
            let idx = idx as i32;
            // SAFETY: host_call reads exactly `params` and writes exactly `results` with the types of `ft`.
            let f = unsafe {
                Func::new_unchecked(&mut inst.store, ft, move |c, v| host_call(c, v, idx, &params, &results))
            };
            externs.push(f.into());
        }
        let instance = match Instance::new(&mut inst.store, module, &externs) {
            Ok(i) => i,
            Err(e) => {
                if env.exception_check().unwrap_or(false) {
                    return Ok(0);
                }
                return Err(describe(&e));
            }
        };
        let memory = instance.get_memory(&mut inst.store, "memory");
        inst.store.data_mut().memory = memory;
        let mut exports = Vec::new();
        for e in module.exports() {
            exports.push(match e.ty() {
                ExternType::Func(ft) => {
                    let (p, r) = codes(&ft);
                    instance.get_func(&mut inst.store, e.name()).map(|f| (f, p, r))
                }
                _ => None,
            });
        }
        inst.exports = exports;
        write_header(&mut inst.store.as_context_mut());
        Ok(Box::into_raw(inst) as jlong)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_instanceFree(_: JNIEnv, _: JClass, inst: jlong) {
    if inst != 0 {
        drop(unsafe { Box::from_raw(inst as *mut Inst) });
    }
}

/// The slot array as a direct ByteBuffer (owned by the instance).
#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_slots(mut env: JNIEnv, _: JClass, inst: jlong) -> jobject {
    guard(&mut env, ptr::null_mut(), |env| {
        let inst = unsafe { borrow::<Inst>(inst) };
        let len = inst.slots.len() * 8;
        let buf = unsafe { env.new_direct_byte_buffer(inst.slots.as_mut_ptr() as *mut u8, len) }.map_err(err)?;
        Ok(buf.into_raw())
    })
}

/// Calls export `idx` with arguments from the slots. 0: results are in the slots; 1: failed (see `takeError`, or the
/// exception Java recorded in a host function).
#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_call(mut env: JNIEnv, _: JClass, inst: jlong, idx: jint) -> jint {
    let raw_env = env.get_raw();
    guard(&mut env, 1, |_| {
        let inst = unsafe { borrow::<Inst>(inst) };
        let Some(Some((f, params, results))) = inst.exports.get(idx as usize) else {
            return Err(format!("export {idx} is not a function"));
        };
        let (f, params, results) = (*f, params.clone(), results.clone());
        let slots = inst.slots.as_mut_ptr();
        let mut buf = vec![ValRaw::i64(0); params.len().max(results.len())];
        for (k, &t) in params.iter().enumerate() {
            buf[k] = to_raw(unsafe { *slots.add(HEADER + k) }, t);
        }
        let r = {
            let mut ctx = inst.ctx();
            let prev_env = std::mem::replace(&mut ctx.data_mut().env, raw_env);
            // SAFETY: `buf` holds the parameters with the types of `f` and has room for its results.
            let r = unsafe { f.call_unchecked(&mut ctx, &mut buf[..] as *mut [ValRaw]) };
            ctx.data_mut().env = prev_env;
            write_header(&mut ctx);
            r
        };
        match r {
            Ok(()) => {
                for (k, &t) in results.iter().enumerate() {
                    unsafe { *slots.add(HEADER + k) = from_raw(&buf[k], t) };
                }
                Ok(0)
            }
            Err(e) => {
                inst.error = Some(describe(&e));
                Ok(1)
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_takeError<'a>(mut env: JNIEnv<'a>, _: JClass, inst: jlong) -> jobject {
    guard(&mut env, ptr::null_mut(), |env| {
        let inst = unsafe { borrow::<Inst>(inst) };
        match inst.error.take() {
            Some(msg) => Ok(env.new_string(msg).map_err(err)?.into_raw()),
            None => Ok(JString::default().into_raw()),
        }
    })
}

/// A direct ByteBuffer over the exported memory as it is now (capped at 2 GiB - 1), or null if it is empty.
#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_memoryView(mut env: JNIEnv, _: JClass, inst: jlong) -> jobject {
    guard(&mut env, ptr::null_mut(), |env| {
        let inst = unsafe { borrow::<Inst>(inst) };
        let ctx = inst.ctx();
        let Some(m) = ctx.data().memory else { return Ok(ptr::null_mut()) };
        let (base, size) = (m.data_ptr(&ctx), m.data_size(&ctx).min(i32::MAX as usize));
        if size == 0 {
            return Ok(ptr::null_mut());
        }
        let buf = unsafe { env.new_direct_byte_buffer(base, size) }.map_err(err)?;
        Ok(buf.into_raw())
    })
}

/// Grows the exported memory. Returns the previous size in pages, or -1.
#[unsafe(no_mangle)]
pub extern "system" fn Java_kr_jclab_wloop_wasmtime_Native_memoryGrow(mut env: JNIEnv, _: JClass, inst: jlong, delta: jint) -> jint {
    guard(&mut env, -1, |_| {
        let inst = unsafe { borrow::<Inst>(inst) };
        let mut ctx = inst.ctx();
        let Some(m) = ctx.data().memory else { return Ok(-1) };
        let r = m.grow(&mut ctx, delta as u32 as u64).map(|old| old as jint).unwrap_or(-1);
        write_header(&mut ctx);
        Ok(r)
    })
}
