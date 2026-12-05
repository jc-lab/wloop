// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Single-threaded async runtime (spec/ABI.md section 6).
//!
//! - **Executor**: task slab + ready queue. Tasks run only when the Host calls `wloop_poll(budget)`.
//! - **Guest promise**: a pending async export creates a [`PromiseCell`] and returns `PROMISE_G`,
//!   then notifies the Host via `wloop.promise_settled` on completion.
//! - **Host promise**: when an import returns `PROMISE_H`, a [`HostCall`] future waits for `wloop_resolve`.
//!   Dropping the future cancels the Host operation via `wloop.cancel`.
//!
//! All state lives in `thread_local!`. A wasm instance is single-threaded, and wakers are only used on the same thread.

use crate::convert::free_tv;
use crate::error::Error;
use crate::tv::{category, kind, Tv};
use std::cell::RefCell;
use std::collections::{HashMap, HashSet, VecDeque};
use std::future::Future;
use std::pin::Pin;
use std::task::{Context, Poll, RawWaker, RawWakerVTable, Waker};

type BoxFut = Pin<Box<dyn Future<Output = Tv>>>;

/// PromiseCell state (spec 6.1).
pub mod state {
    pub const PENDING: u8 = 0;
    pub const RESOLVED: u8 = 1;
    pub const REJECTED: u8 = 2;
    pub const CANCELLED: u8 = 3;
}

/// Guest promise record read by the Host (spec 6.1). 16 bytes, 8-aligned.
#[repr(C, align(8))]
#[derive(Debug)]
pub struct PromiseCell {
    pub state: u8,
    pub flags: u8,
    pub generation: u16,
    pub task: u32,
    pub result: u64,
}

struct Task {
    /// Temporarily empty while running.
    fut: Option<BoxFut>,
    /// The async export's promise. null for background tasks.
    cell: *mut PromiseCell,
}

#[derive(Default)]
struct Tasks {
    slots: Vec<Option<Task>>,
    free: Vec<u32>,
    live: usize,
}

impl Tasks {
    fn insert(&mut self, fut: BoxFut) -> u32 {
        let task = Task { fut: Some(fut), cell: std::ptr::null_mut() };
        self.live += 1;
        if let Some(id) = self.free.pop() {
            self.slots[id as usize] = Some(task);
            id
        } else {
            self.slots.push(Some(task));
            (self.slots.len() - 1) as u32
        }
    }

    fn remove(&mut self, id: u32) -> Option<Task> {
        let t = self.slots.get_mut(id as usize)?.take()?;
        self.free.push(id);
        self.live -= 1;
        Some(t)
    }

    fn get(&mut self, id: u32) -> Option<&mut Task> {
        self.slots.get_mut(id as usize)?.as_mut()
    }
}

#[derive(Default)]
struct Ready {
    queue: VecDeque<u32>,
    queued: HashSet<u32>,
}

#[derive(Default)]
struct Cells {
    free: Vec<*mut PromiseCell>,
    all: HashSet<u32>,
    outstanding: usize,
}

/// An entry waiting on a Host promise. key = PROMISE_H TV bits.
#[derive(Default)]
struct HostWait {
    waker: Option<Waker>,
    result: Option<Tv>,
}

thread_local! {
    static TASKS: RefCell<Tasks> = RefCell::new(Tasks::default());
    static READY: RefCell<Ready> = RefCell::new(Ready::default());
    static CELLS: RefCell<Cells> = RefCell::new(Cells::default());
    static WAITS: RefCell<HashMap<u64, HostWait>> = RefCell::new(HashMap::new());
}

// ---------------------------------------------------------------------------
// Waker
// ---------------------------------------------------------------------------

fn schedule(id: u32) {
    READY.with(|r| {
        let mut r = r.borrow_mut();
        if r.queued.insert(id) {
            r.queue.push_back(id);
        }
    });
}

fn pop_ready() -> Option<u32> {
    READY.with(|r| {
        let mut r = r.borrow_mut();
        let id = r.queue.pop_front()?;
        r.queued.remove(&id);
        Some(id)
    })
}

fn has_ready() -> bool {
    READY.with(|r| !r.borrow().queue.is_empty())
}

static VTABLE: RawWakerVTable = RawWakerVTable::new(
    |p| RawWaker::new(p, &VTABLE),
    |p| schedule(p as usize as u32),
    |p| schedule(p as usize as u32),
    |_| {},
);

fn waker_for(id: u32) -> Waker {
    // SAFETY: data is just a task id, and the vtable functions are only called on a single thread.
    unsafe { Waker::from_raw(RawWaker::new(id as usize as *const (), &VTABLE)) }
}

// ---------------------------------------------------------------------------
// Task execution
// ---------------------------------------------------------------------------

/// Polls a task once. Returns `Some(result, cell)` if it finished.
fn poll_task(id: u32) -> Option<(Tv, *mut PromiseCell)> {
    let mut fut = TASKS.with(|t| t.borrow_mut().get(id).and_then(|task| task.fut.take()))?;
    let waker = waker_for(id);
    let mut cx = Context::from_waker(&waker);
    // No RefCell is borrowed during poll: the task is free to spawn, wake, and call imports.
    match fut.as_mut().poll(&mut cx) {
        Poll::Pending => {
            TASKS.with(|t| {
                if let Some(task) = t.borrow_mut().get(id) {
                    task.fut = Some(fut);
                }
            });
            None
        }
        Poll::Ready(tv) => {
            drop(fut);
            let task = TASKS.with(|t| t.borrow_mut().remove(id));
            Some((tv, task.map_or(std::ptr::null_mut(), |t| t.cell)))
        }
    }
}

fn settle(tv: Tv, cell: *mut PromiseCell) {
    if cell.is_null() {
        free_tv(tv); // discard the result of a background task
        return;
    }
    let promise = unsafe {
        (*cell).result = tv.0;
        (*cell).state = if tv.kind() == kind::ERROR { state::REJECTED } else { state::RESOLVED };
        promise_tv(cell)
    };
    crate::sys::promise_settled(promise);
}

/// `wloop_poll`: runs at most `budget` ready tasks. 0 = IDLE, 1 = YIELD.
pub fn poll(budget: u32) -> i32 {
    for _ in 0..budget.max(1) {
        let Some(id) = pop_ready() else { return 0 };
        if let Some((tv, cell)) = poll_task(id) {
            settle(tv, cell);
        }
    }
    has_ready() as i32
}

/// Async export entry point (used by the macro). Polls once immediately and returns the result if done, otherwise PROMISE_G.
#[doc(hidden)]
pub fn spawn_export(fut: impl Future<Output = Tv> + 'static) -> i64 {
    let id = TASKS.with(|t| t.borrow_mut().insert(Box::pin(fut)));
    if let Some((tv, _)) = poll_task(id) {
        return tv.to_raw();
    }
    let cell = alloc_cell(id);
    TASKS.with(|t| {
        if let Some(task) = t.borrow_mut().get(id) {
            task.cell = cell;
        }
    });
    unsafe { promise_tv(cell).to_raw() }
}

/// Starts a background task. It runs on the next `wloop_poll`.
pub fn spawn(fut: impl Future<Output = ()> + 'static) {
    let id = TASKS.with(|t| {
        t.borrow_mut().insert(Box::pin(async move {
            fut.await;
            Tv::UNIT
        }))
    });
    schedule(id);
}

// ---------------------------------------------------------------------------
// Guest promise (PROMISE_G)
// ---------------------------------------------------------------------------

fn alloc_cell(task: u32) -> *mut PromiseCell {
    CELLS.with(|c| {
        let mut c = c.borrow_mut();
        c.outstanding += 1;
        let cell = c.free.pop().unwrap_or_else(|| {
            let p = Box::into_raw(Box::new(PromiseCell { state: 0, flags: 0, generation: 0, task: 0, result: 0 }));
            c.all.insert(p as usize as u32);
            p
        });
        unsafe {
            let g = (*cell).generation.wrapping_add(1);
            (*cell).generation = if g == 0 { 1 } else { g };
            (*cell).state = state::PENDING;
            (*cell).task = task;
            (*cell).result = 0;
        }
        cell
    })
}

unsafe fn promise_tv(cell: *mut PromiseCell) -> Tv {
    unsafe { Tv::new(kind::PROMISE_G, 0, (*cell).generation, cell as usize as u32) }
}

/// The live cell pointed to by a PROMISE_G TV.
fn lookup_cell(promise: Tv) -> Option<*mut PromiseCell> {
    if promise.kind() != kind::PROMISE_G {
        return None;
    }
    let p = promise.payload();
    let known = CELLS.with(|c| c.borrow().all.contains(&p));
    let cell = p as usize as *mut PromiseCell;
    (known && unsafe { (*cell).generation } == promise.aux() && unsafe { (*cell).task } != u32::MAX).then_some(cell)
}

fn recycle_cell(cell: *mut PromiseCell) {
    unsafe {
        (*cell).task = u32::MAX; // mark as released
        (*cell).result = 0;
    }
    CELLS.with(|c| {
        let mut c = c.borrow_mut();
        c.outstanding -= 1;
        c.free.push(cell);
    });
}

/// `wloop_promise_release`: returns the cell after the Host has taken the result.
pub fn release(promise: Tv) {
    let Some(cell) = lookup_cell(promise) else { return };
    if unsafe { (*cell).state } == state::PENDING {
        return; // a promise still in progress cannot be released (use cancel instead)
    }
    recycle_cell(cell);
}

/// `wloop_cancel`: cancels a Guest promise and also returns its cell.
pub fn cancel(promise: Tv) {
    let Some(cell) = lookup_cell(promise) else { return };
    let (st, task, result) = unsafe { ((*cell).state, (*cell).task, (*cell).result) };
    if st == state::PENDING {
        unsafe { (*cell).state = state::CANCELLED };
        // drop after releasing the borrow: the future's drop may call an import (cancel) or wake other tasks.
        let t = TASKS.with(|t| t.borrow_mut().remove(task));
        drop(t);
    } else if st == state::RESOLVED || st == state::REJECTED {
        free_tv(Tv(result)); // result the Host did not take
    }
    recycle_cell(cell);
}

// ---------------------------------------------------------------------------
// Host promise (PROMISE_H)
// ---------------------------------------------------------------------------

/// `wloop_resolve`: a Host operation completed. Frees the result if no future is waiting on it.
pub fn resolve(promise: Tv, result: Tv) {
    let waker = WAITS.with(|w| {
        let mut w = w.borrow_mut();
        match w.get_mut(&promise.0) {
            Some(e) => {
                if let Some(old) = e.result.replace(result) {
                    free_tv(old);
                }
                e.waker.take()
            }
            None => {
                free_tv(result);
                None
            }
        }
    });
    if let Some(w) = waker {
        w.wake();
    }
}

/// A future that waits on a TV returned by an import. Finishes immediately for a plain value; for PROMISE_H it waits for `wloop_resolve`.
/// Ownership of the result TV passes to whoever awaits the future.
pub struct HostCall {
    inner: HostCallState,
}

enum HostCallState {
    Ready(Tv),
    Waiting(u64),
    Done,
}

impl HostCall {
    pub fn new(tv: Tv) -> Self {
        if tv.kind() == kind::PROMISE_H {
            WAITS.with(|w| w.borrow_mut().insert(tv.0, HostWait::default()));
            HostCall { inner: HostCallState::Waiting(tv.0) }
        } else {
            HostCall { inner: HostCallState::Ready(tv) }
        }
    }
}

impl Future for HostCall {
    type Output = Tv;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Tv> {
        match std::mem::replace(&mut self.inner, HostCallState::Done) {
            HostCallState::Ready(tv) => Poll::Ready(tv),
            HostCallState::Waiting(key) => {
                let got = WAITS.with(|w| {
                    let mut w = w.borrow_mut();
                    let e = w.get_mut(&key).expect("host wait entry");
                    match e.result.take() {
                        Some(tv) => {
                            w.remove(&key);
                            Some(tv)
                        }
                        None => {
                            e.waker = Some(cx.waker().clone());
                            None
                        }
                    }
                });
                match got {
                    Some(tv) => Poll::Ready(tv),
                    None => {
                        self.inner = HostCallState::Waiting(key);
                        Poll::Pending
                    }
                }
            }
            HostCallState::Done => panic!("HostCall polled after completion"),
        }
    }
}

impl Drop for HostCall {
    fn drop(&mut self) {
        match std::mem::replace(&mut self.inner, HostCallState::Done) {
            HostCallState::Ready(tv) => free_tv(tv),
            HostCallState::Waiting(key) => {
                let e = WAITS.with(|w| w.borrow_mut().remove(&key));
                match e.and_then(|e| e.result) {
                    Some(tv) => free_tv(tv), // already completed but nobody took it
                    None => crate::sys::cancel(Tv(key)),
                }
            }
            HostCallState::Done => {}
        }
    }
}

// ---------------------------------------------------------------------------
// Utilities
// ---------------------------------------------------------------------------

/// Finishes after `ms` milliseconds (`wloop.timer`).
pub fn sleep(ms: u32) -> impl Future<Output = ()> + 'static {
    let call = HostCall::new(crate::sys::timer(ms));
    async move {
        free_tv(call.await);
    }
}

/// Host monotonic clock (ms).
pub fn now_ms() -> i64 {
    crate::sys::now()
}

/// Yields once to other ready tasks.
pub fn yield_now() -> impl Future<Output = ()> {
    let mut yielded = false;
    std::future::poll_fn(move |cx| {
        if yielded {
            Poll::Ready(())
        } else {
            yielded = true;
            cx.waker().wake_by_ref();
            Poll::Pending
        }
    })
}

/// TIMEOUT error if `fut` does not finish within `ms`. On timeout, `fut` is dropped (cancelled).
pub async fn timeout<F: Future>(ms: u32, fut: F) -> Result<F::Output, Error> {
    let mut fut = std::pin::pin!(fut);
    let mut timer = std::pin::pin!(sleep(ms));
    std::future::poll_fn(move |cx| {
        if let Poll::Ready(v) = fut.as_mut().poll(cx) {
            return Poll::Ready(Ok(v));
        }
        if timer.as_mut().poll(cx).is_ready() {
            return Poll::Ready(Err(Error::new(category::TIMEOUT, 0, format!("timed out after {ms} ms"))));
        }
        Poll::Pending
    })
    .await
}

/// Drives all futures concurrently and collects their results in order.
pub async fn join_all<F: Future>(futs: impl IntoIterator<Item = F>) -> Vec<F::Output> {
    let mut futs: Vec<Pin<Box<F>>> = futs.into_iter().map(Box::pin).collect();
    let mut out: Vec<Option<F::Output>> = futs.iter().map(|_| None).collect();
    std::future::poll_fn(move |cx| {
        let mut pending = false;
        for (f, o) in futs.iter_mut().zip(out.iter_mut()) {
            if o.is_none() {
                match f.as_mut().poll(cx) {
                    Poll::Ready(v) => *o = Some(v),
                    Poll::Pending => pending = true,
                }
            }
        }
        if pending { Poll::Pending } else { Poll::Ready(out.iter_mut().map(|o| o.take().unwrap()).collect()) }
    })
    .await
}

/// Runtime statistics: `(live tasks, ready tasks, pending host promises, promise cells in use)`.
pub fn stats() -> (usize, usize, usize, usize) {
    (
        TASKS.with(|t| t.borrow().live),
        READY.with(|r| r.borrow().queue.len()),
        WAITS.with(|w| w.borrow().len()),
        CELLS.with(|c| c.borrow().outstanding),
    )
}
