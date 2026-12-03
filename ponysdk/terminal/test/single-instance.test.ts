/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

import assert from 'node:assert/strict';
import { test } from 'node:test';

import { claim, published } from '../src/single-instance.ts';

// The host page loads terminal.js?v=X while the chunks import ../terminal.js: the browser makes two module instances
// of one file, and only one of them may start the terminal and own the core the chunks use.

test('the same terminal file under two URLs is claimed once', () => {
    const api = { name: 'first' };
    assert.equal(claim('https://h/app/ponyterminal/terminal.js?v=12.1-GA', api), true);
    assert.equal(claim('https://h/app/ponyterminal/terminal.js', { name: 'second' }), false);
    assert.equal(claim('https://h/app/ponyterminal/terminal.js?v=other#x', { name: 'third' }), false);
});

test('a chunk gets the core of the instance that started, whatever the URL', () => {
    const api = { name: 'core' };
    claim('https://h/a/ponyterminal/terminal.js?v=1', api);
    assert.equal(published('https://h/a/ponyterminal/terminal.js'), api);
});

test('the terminal of another path stays apart', () => {
    claim('https://h/x/ponyterminal/terminal.js', { n: 1 });
    assert.equal(claim('https://h/y/ponyterminal/terminal.js', { n: 2 }), true);
});

test('a core nobody published is an error', () => {
    assert.throws(() => published('https://h/none/ponyterminal/terminal.js'));
});
