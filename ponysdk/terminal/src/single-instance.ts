/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

// One terminal file is one terminal per page, whatever its URL: the host page loads terminal.js?v=X while the chunks
// import ../terminal.js, which the browser makes two module instances of. The first to run claims the file; the
// chunks take the core from it (build.mjs).

/** The key of a terminal file: its URL without the query and the fragment, so that another version's file stays apart. */
function keyOf(url: string): symbol {
    const file = new URL(url);
    return Symbol.for(`ponysdk.terminal ${file.origin}${file.pathname}`);
}

type Registry = Record<symbol, unknown>;

/** True when this module instance is the first of its file: it starts the terminal and publishes its core. */
export function claim(url: string, core: unknown): boolean {
    const registry = globalThis as unknown as Registry;
    const key = keyOf(url);
    if (key in registry) return false;
    registry[key] = core;
    return true;
}

/** The core of the instance that claimed the file (a chunk imports it from there, never from its own copy). */
export function published(url: string): Record<string, unknown> {
    const core = (globalThis as unknown as Registry)[keyOf(url)];
    if (core === undefined) throw new Error(`The terminal ${url} has not started`);
    return core as Record<string, unknown>;
}
