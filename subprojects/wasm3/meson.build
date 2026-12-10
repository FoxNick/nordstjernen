project('wasm3', 'c', license: 'MIT', meson_version: '>=0.60')

cc = meson.get_compiler('c')

# wasm3 — vendored wasm3 interpreter, exposed as the `libwasm3` declared dependency.
#
# wasm3 is a fast WebAssembly interpreter. This meson.build builds the core
# interpreter + WASI API (meta_wasi for non-POSIX, regular wasi for POSIX).
# The extensions module provides additional native bindings.

wasm3_system = host_machine.system()

wasm3_c_args = cc.get_supported_arguments(['-w', '-O2']) + [
  '-DWASM3_NO_DEPRECATED_API=1',
]

# Platform configuration
if wasm3_system == 'windows'
  wasm3_c_args += ['-Dd_m3PlatformWindows=1']
elif wasm3_system == 'darwin'
  wasm3_c_args += ['-Dd_m3PlatformDarwin=1', '-Dd_m3UseSignalHandler=0']
else
  wasm3_c_args += ['-Dd_m3PlatformLinux=1', '-D_GNU_SOURCE', '-Dd_m3UseSignalHandler=0']
endif

# Enable WASI support
wasm3_c_args += ['-Dd_m3HasWASI=1']

wasm3_srcs = files(
  'm3_api_libc.c',
  'm3_api_wasi.c',
  'm3_api_meta_wasi.c',
  'm3_bind.c',
  'm3_code.c',
  'm3_compile.c',
  'm3_core.c',
  'm3_env.c',
  'm3_exec.c',
  'm3_function.c',
  'm3_info.c',
  'm3_module.c',
  'm3_parse.c',
  'extensions/m3_extensions.c',
)

wasm3_incs = include_directories(
  '.',
  'extensions',
  'extra',
)

wasm3_sys_deps = [
  cc.find_library('m', required: false),
  dependency('threads', required: false),
]

if host_machine.system() == 'android'
  wasm3_sys_deps += dependency('openssl', required: false)
endif

wasm3_lib = static_library(
  'wasm3',
  wasm3_srcs,
  c_args: wasm3_c_args,
  include_directories: wasm3_incs,
  dependencies: wasm3_sys_deps,
  gnu_symbol_visibility: 'hidden',
)

libwasm3 = declare_dependency(
  link_with: wasm3_lib,
  dependencies: wasm3_sys_deps,
  include_directories: include_directories('.', 'extensions'),
  compile_args: ['-DNS_HAVE_WASM3=1'],
)
