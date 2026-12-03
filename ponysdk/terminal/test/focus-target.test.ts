/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

import assert from 'node:assert/strict';
import { test } from 'node:test';

import { CheckBox, RadioButton } from '../src/objects/check-box.ts';
import { FocusWidget } from '../src/objects/focus-widget.ts';
import type { Context } from '../src/runtime/object.ts';

// The tab index of the focus target when tabindexOnlyFormField is on: a check box's target is its input, built before
// the base constructor runs, so the tab index must land on it whatever the order of the fields.

class FakeElement extends EventTarget {
    readonly classList = { add: () => undefined };
    readonly children: FakeElement[] = [];
    tabIndex = 0;
    readonly tag: string;
    constructor(tag: string) {
        super();
        this.tag = tag;
    }
    append(...nodes: FakeElement[]): void {
        this.children.push(...nodes);
    }
    querySelector(selector: string): FakeElement | null {
        return this.children.find(child => child.tag === selector) ?? null;
    }
}

function context(tabindexOnlyFormField: boolean): Context {
    return { session: { tabindexOnlyFormField }, send: () => undefined, guard: (action: () => void) => action() } as unknown as Context;
}

function withFakeDocument<T>(body: () => T): T {
    const saved = Object.getOwnPropertyDescriptor(globalThis, 'document');
    Object.defineProperty(globalThis, 'document', { value: { createElement: (tag: string) => new FakeElement(tag) }, configurable: true });
    try {
        return body();
    } finally {
        if (saved) Object.defineProperty(globalThis, 'document', saved);
        else delete (globalThis as { document?: unknown }).document;
    }
}

const inputOf = (widget: FocusWidget): FakeElement => widget.focusTarget as unknown as FakeElement;

test('a check box takes tab index -1 on its input when tabindexOnlyFormField is on', () => {
    withFakeDocument(() => {
        const box = CheckBox.create(context(true), 1, 0);
        assert.equal(inputOf(box).tag, 'input');
        assert.equal(inputOf(box).tabIndex, -1);
    });
});

test('a radio button takes tab index -1 on its input when tabindexOnlyFormField is on', () => {
    withFakeDocument(() => {
        const radio = RadioButton.create(context(true), 1, 0);
        assert.equal(inputOf(radio).tabIndex, -1);
    });
});

test('a check box keeps the default tab index when tabindexOnlyFormField is off', () => {
    withFakeDocument(() => {
        const box = CheckBox.create(context(false), 1, 0);
        assert.equal(inputOf(box).tabIndex, 0);
    });
});
