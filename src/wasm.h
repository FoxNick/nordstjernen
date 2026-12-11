/* Nordstjernen — WebAssembly JS API implemented over the vendored wasm3 interpreter.
 * Copyright 2026 Andreas Røsdal
 * SPDX-License-Identifier: LicenseRef-NSL-1.0
 */

#ifndef NS_WASM_H
#define NS_WASM_H

#include "ns_quickjs.h"

void ns_wasm_install(JSContext *ctx, JSValueConst global);

bool ns_wasm_compile_allowed(JSContext *ctx);
JSValue ns_wasm_wire_handle(JSContext *ctx, JSValueConst v, const char **kind);
JSValue ns_wasm_wire_restore(JSContext *ctx, const char *kind,
                             JSValueConst sab);
void nx_wasm_stats(int *instances, int *modules, int *memories, long *pages);

#endif
