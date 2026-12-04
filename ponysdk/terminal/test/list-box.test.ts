/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

import assert from 'node:assert/strict';
import { test } from 'node:test';

import { ServerToClientModel as K } from '#model';
import { ListBox } from '../src/objects/list-box.ts';
import type { Reader } from '../src/protocol/reader.ts';
import type { Context } from '../src/runtime/object.ts';

// A list box option carries its text as value, as GWT addItem(text) did: PListBox sends no other value, and
// Selenium's Select.selectByValue("1M") of the TAF suites finds an option by it.

class FakeOption {
    text: string;
    value: string;
    constructor(text = '', value?: string) {
        this.text = text;
        this.value = value ?? text; // the DOM default, a value attribute absent: the text; kept apart below
    }
    remove(): void { /* not used */ }
}

class FakeSelect extends EventTarget {
    readonly classList = { add: () => undefined };
    readonly options: FakeOption[] = [];
    add(option: FakeOption, before: FakeOption | null): void {
        const at = before === null ? this.options.length : this.options.indexOf(before);
        this.options.splice(at, 0, option);
    }
    append(group: { options: FakeOption[] }): void {
        this.options.push(...group.options);
    }
}

function setup(): { box: ListBox; select: FakeSelect } {
    // Option as the DOM builds it: without a value argument, the value attribute is absent and reads back as ''
    // here, so a missing value shows in the assertions (a browser would answer the text for .value, not for the attribute)
    (globalThis as { Option: unknown }).Option = class extends FakeOption {
        constructor(text = '', value?: string) {
            super(text, value ?? '');
        }
    };
    (globalThis as { document: unknown }).document = {
        createElement: () => {
            const group = { label: '', options: [] as FakeOption[], append: (...o: FakeOption[]) => { group.options.push(...o); } };
            return group;
        },
    };
    const select = new FakeSelect();
    const context = { session: { tabindexOnlyFormField: false }, send: () => undefined, guard: (action: () => void) => action() } as unknown as Context;
    return { box: new ListBox(context, 1, 0, select as unknown as HTMLSelectElement, 'pony-ListBox'), select };
}

function reader(key: number, ...values: Partial<Reader>[]): Reader {
    // every value is readable at once; read() answers INDEX when a second model follows the first, as the server writes it
    const state = Object.assign({ key }, ...values);
    return Object.assign(state, {
        read: () => (values.length > 1 ? K.INDEX : -1),
        rewind: () => undefined,
    }) as unknown as Reader;
}

test('an inserted item has its text as value', () => {
    const { box, select } = setup();
    box.insertItem('1M', -1);
    box.insertItem('2M', 0);
    assert.deepEqual(select.options.map(o => [o.text, o.value]), [['2M', '2M'], ['1M', '1M']]);
});

test('the items of a group have their text as value', () => {
    const { box, select } = setup();
    box.update(reader(K.ITEM_ADD, { array: ['1W', '1M'], str: 'Tenors' }));
    assert.deepEqual(select.options.map(o => [o.text, o.value]), [['1W', '1W'], ['1M', '1M']]);
});

test('an updated item has its new text as value', () => {
    const { box, select } = setup();
    box.insertItem('1M', -1);
    box.update(reader(K.ITEM_UPDATED, { str: '3M' }, { int: 0 }));
    assert.deepEqual(select.options.map(o => [o.text, o.value]), [['3M', '3M']]);
});
