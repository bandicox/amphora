//! Minimal `wasmi 2.0.6` zero-import WebAssembly sandbox with per-call fuel
//! and linear-memory caps (Fable P1, P2, Appendix B).

use amphora_plugin_proto::{pack_ptr_len, unpack_ptr_len};
use wasmi::{
    Config, Engine, ExternType, Linker, Memory, Module, Store, StoreLimits, StoreLimitsBuilder, TypedFunc, ValType,
};

use crate::plugin::runtime::PluginRuntimeError;

const MAX_EVENT_BYTES: usize = 4 * 1024 * 1024;
const MAX_EFFECT_BATCH_BYTES: usize = 4 * 1024 * 1024;
const MAX_TABLE_ELEMENTS: usize = 4_096;
/// Dedicated fuel budget replenished for `amphora_dealloc` cleanup calls so a guest
/// that finished `amphora_handle` with near-zero remaining fuel never traps mid-free.
const DEALLOC_FUEL_BUDGET: u64 = 100_000;

struct SandboxState {
    limits: StoreLimits,
}

fn sandbox_engine_config() -> Config {
    let mut config = Config::default();
    config.consume_fuel(true);
    config.wasm_multi_memory(false);
    config.wasm_custom_page_sizes(false);
    config
}

/// Validates a raw `.wasm` module before installation: must parse under `wasmi`
/// with multi-memory/memory64 disabled, declare ZERO host imports, and export
/// the required Amphora v1 ABI symbols with exact types and memory ceiling.
pub fn validate_wasm_module(wasm_bytes: &[u8], max_memory_bytes: u32) -> Result<(), PluginRuntimeError> {
    let config = sandbox_engine_config();
    let engine = Engine::new(&config);
    let module = Module::new(&engine, wasm_bytes)
        .map_err(|e| PluginRuntimeError::WasmInvalid { reason: format!("module validation failed: {e}") })?;
    if let Some(imp) = module.imports().next() {
        return Err(PluginRuntimeError::ImportsDisallowed { name: format!("{}::{}", imp.module(), imp.name()) });
    }

    let mut has_memory = false;
    let mut has_alloc = false;
    let mut has_dealloc = false;
    let mut has_handle = false;

    for exp in module.exports() {
        match (exp.name(), exp.ty()) {
            ("memory", ExternType::Memory(mem_ty)) => {
                if mem_ty.is_64() {
                    return Err(PluginRuntimeError::WasmInvalid { reason: "memory64 export is disallowed".to_owned() });
                }
                let min_bytes = mem_ty.minimum().saturating_mul(65_536);
                if min_bytes > u64::from(max_memory_bytes) {
                    return Err(PluginRuntimeError::WasmInvalid {
                        reason: format!(
                            "module initial memory {min_bytes} B exceeds manifest maxMemoryBytes {max_memory_bytes}"
                        ),
                    });
                }
                has_memory = true;
            }
            ("memory", _) => {
                return Err(PluginRuntimeError::WasmInvalid {
                    reason: "export 'memory' must be a linear memory".to_owned(),
                });
            }
            ("amphora_alloc", ExternType::Func(ft)) => {
                if ft.params() != [ValType::I32] || ft.results() != [ValType::I32] {
                    return Err(PluginRuntimeError::WasmInvalid {
                        reason: "export 'amphora_alloc' must have signature (i32) -> (i32)".to_owned(),
                    });
                }
                has_alloc = true;
            }
            ("amphora_alloc", _) => {
                return Err(PluginRuntimeError::WasmInvalid {
                    reason: "export 'amphora_alloc' must be a function".to_owned(),
                });
            }
            ("amphora_dealloc", ExternType::Func(ft)) => {
                if ft.params() != [ValType::I32, ValType::I32] || !ft.results().is_empty() {
                    return Err(PluginRuntimeError::WasmInvalid {
                        reason: "export 'amphora_dealloc' must have signature (i32, i32) -> ()".to_owned(),
                    });
                }
                has_dealloc = true;
            }
            ("amphora_dealloc", _) => {
                return Err(PluginRuntimeError::WasmInvalid {
                    reason: "export 'amphora_dealloc' must be a function".to_owned(),
                });
            }
            ("amphora_handle", ExternType::Func(ft)) => {
                if ft.params() != [ValType::I32, ValType::I32] || ft.results() != [ValType::I64] {
                    return Err(PluginRuntimeError::WasmInvalid {
                        reason: "export 'amphora_handle' must have signature (i32, i32) -> (i64)".to_owned(),
                    });
                }
                has_handle = true;
            }
            ("amphora_handle", _) => {
                return Err(PluginRuntimeError::WasmInvalid {
                    reason: "export 'amphora_handle' must be a function".to_owned(),
                });
            }
            _ => {}
        }
    }

    for (name, present) in [
        ("memory", has_memory),
        ("amphora_alloc", has_alloc),
        ("amphora_dealloc", has_dealloc),
        ("amphora_handle", has_handle),
    ] {
        if !present {
            return Err(PluginRuntimeError::WasmInvalid { reason: format!("missing required Wasm export '{name}'") });
        }
    }
    Ok(())
}

/// Live isolated `wasmi 2.0.6` plugin instance (zero imports, fuel-capped, memory-capped).
pub struct WasmPluginInstance {
    store: Store<SandboxState>,
    memory: Memory,
    alloc_fn: TypedFunc<u32, u32>,
    dealloc_fn: TypedFunc<(u32, u32), ()>,
    handle_fn: TypedFunc<(u32, u32), u64>,
    max_fuel_per_call: u64,
    total_calls: u64,
    total_fuel_used: u64,
    poisoned: bool,
}

impl WasmPluginInstance {
    pub fn instantiate(
        wasm_bytes: &[u8],
        max_memory_bytes: u32,
        max_fuel_per_call: u64,
    ) -> Result<Self, PluginRuntimeError> {
        let config = sandbox_engine_config();
        let engine = Engine::new(&config);
        let module = Module::new(&engine, wasm_bytes)
            .map_err(|e| PluginRuntimeError::WasmInvalid { reason: format!("module compile failed: {e}") })?;
        if let Some(imp) = module.imports().next() {
            return Err(PluginRuntimeError::ImportsDisallowed { name: format!("{}::{}", imp.module(), imp.name()) });
        }

        let limits = StoreLimitsBuilder::new()
            .memories(1)
            .memory_size(max_memory_bytes as usize)
            .tables(4)
            .table_elements(MAX_TABLE_ELEMENTS)
            .instances(1)
            .build();
        let mut store = Store::new(&engine, SandboxState { limits });
        store.limiter(|s| &mut s.limits);
        store
            .set_fuel(max_fuel_per_call)
            .map_err(|e| PluginRuntimeError::Trap { reason: format!("set_fuel failed: {e}") })?;

        let linker = Linker::<SandboxState>::new(&engine);
        let instance =
            linker.instantiate_and_start(&mut store, &module).map_err(|e| map_wasmi_err("instantiate", e))?;

        let memory = instance
            .get_memory(&store, "memory")
            .ok_or_else(|| PluginRuntimeError::WasmInvalid { reason: "export 'memory' is not a Memory".to_owned() })?;
        let alloc_fn = instance
            .get_typed_func::<u32, u32>(&store, "amphora_alloc")
            .map_err(|e| PluginRuntimeError::WasmInvalid { reason: format!("bad export 'amphora_alloc': {e}") })?;
        let dealloc_fn = instance
            .get_typed_func::<(u32, u32), ()>(&store, "amphora_dealloc")
            .map_err(|e| PluginRuntimeError::WasmInvalid { reason: format!("bad export 'amphora_dealloc': {e}") })?;
        let handle_fn = instance
            .get_typed_func::<(u32, u32), u64>(&store, "amphora_handle")
            .map_err(|e| PluginRuntimeError::WasmInvalid { reason: format!("bad export 'amphora_handle': {e}") })?;

        Ok(Self {
            store,
            memory,
            alloc_fn,
            dealloc_fn,
            handle_fn,
            max_fuel_per_call,
            total_calls: 0,
            total_fuel_used: 0,
            poisoned: false,
        })
    }

    pub fn is_poisoned(&self) -> bool {
        self.poisoned
    }

    /// Invokes `amphora_handle` with raw protobuf `PluginEvent` bytes and returns
    /// raw protobuf `PluginEffectBatch` bytes alongside the fuel consumed.
    ///
    /// On any guest trap, fuel exhaustion, or failed deallocation, marks the instance
    /// as poisoned so the session cleanly re-instantiates rather than reusing corrupted
    /// guest heap or locked static mutexes.
    pub fn handle_raw(&mut self, event_bytes: &[u8]) -> Result<(Vec<u8>, u64), PluginRuntimeError> {
        if self.poisoned {
            return Err(PluginRuntimeError::Trap { reason: "Wasm instance is poisoned after prior trap".to_owned() });
        }
        if event_bytes.len() > MAX_EVENT_BYTES {
            return Err(PluginRuntimeError::Trap {
                reason: format!("event payload {} exceeds {MAX_EVENT_BYTES} B limit", event_bytes.len()),
            });
        }

        self.store
            .set_fuel(self.max_fuel_per_call)
            .map_err(|e| PluginRuntimeError::Trap { reason: format!("set_fuel failed: {e}") })?;

        let in_len = event_bytes.len() as u32;
        let in_ptr = if in_len > 0 {
            let ptr = match self.alloc_fn.call(&mut self.store, in_len) {
                Ok(p) => p,
                Err(e) => {
                    self.poisoned = true;
                    return Err(map_wasmi_err("amphora_alloc", e));
                }
            };
            if let Err(err) = write_guest_slice(&mut self.memory, &mut self.store, ptr, event_bytes) {
                self.poisoned = true;
                return Err(err);
            }
            ptr
        } else {
            0
        };

        let call_res = self.handle_fn.call(&mut self.store, (in_ptr, in_len));
        let remaining_after_handle = self.store.get_fuel().unwrap_or(0);
        let fuel_used = self.max_fuel_per_call.saturating_sub(remaining_after_handle);

        let packed = match call_res {
            Ok(p) => p,
            Err(e) => {
                // Instance may have trapped mid-mutation or while holding a static Mutex: poison immediately.
                self.poisoned = true;
                return Err(map_wasmi_err("amphora_handle", e));
            }
        };

        if in_len > 0
            && let Err(err) = self.dealloc_with_fuel(in_ptr, in_len)
        {
            self.poisoned = true;
            return Err(err);
        }

        let (out_ptr, out_len) = unpack_ptr_len(packed);
        if out_len as usize > MAX_EFFECT_BATCH_BYTES {
            let _ = self.dealloc_with_fuel(out_ptr, out_len);
            self.poisoned = true;
            return Err(PluginRuntimeError::Trap {
                reason: format!("plugin output {} exceeds {MAX_EFFECT_BATCH_BYTES} B limit", out_len),
            });
        }
        let out_bytes = if out_len > 0 {
            let copied = match read_guest_slice(&self.memory, &self.store, out_ptr, out_len) {
                Ok(c) => c,
                Err(err) => {
                    self.poisoned = true;
                    return Err(err);
                }
            };
            if let Err(err) = self.dealloc_with_fuel(out_ptr, out_len) {
                self.poisoned = true;
                return Err(err);
            }
            copied
        } else {
            Vec::new()
        };

        self.total_calls = self.total_calls.saturating_add(1);
        self.total_fuel_used = self.total_fuel_used.saturating_add(fuel_used);
        let _ = pack_ptr_len;
        Ok((out_bytes, fuel_used))
    }

    fn dealloc_with_fuel(&mut self, ptr: u32, len: u32) -> Result<(), PluginRuntimeError> {
        self.store
            .set_fuel(DEALLOC_FUEL_BUDGET)
            .map_err(|e| PluginRuntimeError::Trap { reason: format!("set_fuel(dealloc) failed: {e}") })?;
        self.dealloc_fn.call(&mut self.store, (ptr, len)).map_err(|e| map_wasmi_err("amphora_dealloc", e))
    }

    pub fn total_calls(&self) -> u64 {
        self.total_calls
    }

    pub fn total_fuel_used(&self) -> u64 {
        self.total_fuel_used
    }
}

fn write_guest_slice(
    memory: &mut Memory,
    store: &mut Store<SandboxState>,
    ptr: u32,
    bytes: &[u8],
) -> Result<(), PluginRuntimeError> {
    let start = ptr as usize;
    let end = start
        .checked_add(bytes.len())
        .ok_or_else(|| PluginRuntimeError::Trap { reason: "guest write pointer overflow".to_owned() })?;
    let data = memory.data_mut(store);
    if end > data.len() {
        return Err(PluginRuntimeError::Trap {
            reason: format!("guest write {start}..{end} out of memory bounds ({})", data.len()),
        });
    }
    data[start..end].copy_from_slice(bytes);
    Ok(())
}

fn read_guest_slice(
    memory: &Memory,
    store: &Store<SandboxState>,
    ptr: u32,
    len: u32,
) -> Result<Vec<u8>, PluginRuntimeError> {
    let start = ptr as usize;
    let end = start
        .checked_add(len as usize)
        .ok_or_else(|| PluginRuntimeError::Trap { reason: "guest read pointer overflow".to_owned() })?;
    let data = memory.data(store);
    if end > data.len() {
        return Err(PluginRuntimeError::Trap {
            reason: format!("guest read {start}..{end} out of memory bounds ({})", data.len()),
        });
    }
    Ok(data[start..end].to_vec())
}

fn map_wasmi_err(phase: &str, err: wasmi::Error) -> PluginRuntimeError {
    let msg = err.to_string();
    if msg.to_ascii_lowercase().contains("fuel") {
        PluginRuntimeError::FuelExhausted { phase: phase.to_owned() }
    } else {
        PluginRuntimeError::Trap { reason: format!("{phase}: {msg}") }
    }
}
