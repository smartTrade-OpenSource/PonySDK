/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

// The terminal's scripts (docs/decisions/0004-terminal-chunks.md), in build/dist:
// - terminal.js, the core, an ES module; it loads each module on demand from chunks/<name>.js, and exports what they
//   use of it (src/core-api.ts);
// - chunks/<name>.js, one per module loaded on demand, taking the core from the terminal that started (src/single-instance.ts): they share no
//   code of their own, so terminal.js imports nothing before the page is built; pony-app.js, the <pony-app> element, is one
//   (docs/decisions/0008-embedded-application.md);
// - legacy.js, the legacy layer, a classic script.
import { build } from 'esbuild';
import { basename, resolve } from 'node:path';

const OUT = 'build/dist';
const ON_DEMAND = ['date-picker', 'rich-text', 'layout', 'stack-layout-panel', 'tree', 'menu', 'suggest']
    .map(name => `src/objects/${name}.ts`).concat('src/pony-app.ts', 'src/child-bridge.ts', 'src/inspector.ts', 'src/chart.ts');
/** Modules a chunk keeps for itself: no other module uses them. */
const OWNED = new Set(['src/runtime/date-format.ts', 'src/runtime/locale.ts', 'src/objects/host.ts', 'src/runtime/embedding.ts', 'src/runtime/memory-history.ts', 'src/embedded-styles.ts',
    'src/parent-bridge.ts', 'src/chart-model.ts', 'src/single-instance.ts']
    .map(f => resolve(f)));
const common = { bundle: true, target: 'es2022', minify: true, sourcemap: true, logLevel: 'warning', metafile: true };
const onDemand = new Set(ON_DEMAND.map(file => resolve(file)));

/** In the core, an import of a module loaded on demand goes to its chunk. */
const toChunks = {
    name: 'to-chunks',
    setup(b) {
        b.onResolve({ filter: /^\.\.?\// }, args => {
            const path = resolve(args.resolveDir, args.path);
            if (!onDemand.has(path)) return undefined;
            if (args.kind !== 'dynamic-import') throw new Error(`${args.importer} imports ${args.path} statically`);
            return { path: `./chunks/${basename(path, '.ts')}.js`, external: true };
        });
    },
};

/** In a chunk, what is not the chunk's own comes from the core. */
const fromCore = {
    name: 'from-core',
    setup(b) {
        b.onResolve({ filter: /.*/ }, args => {
            if (args.kind === 'entry-point' || args.namespace === 'core') return undefined;
            const path = args.path === '#model' ? '#model' : resolve(args.resolveDir, args.path);
            if (onDemand.has(path) && args.importer === path) return undefined;
            if (OWNED.has(path)) return undefined;
            return { path: 'core', namespace: 'core' };
        });
        // The core of the terminal that started (single-instance.ts), never an import of ../terminal.js: the host page
        // loads that file under another URL, which is another module instance
        b.onLoad({ filter: /.*/, namespace: 'core' }, () => ({
            resolveDir: resolve('src'),
            contents: `import { published } from './single-instance.ts';
const core = published(new URL('../terminal.js', import.meta.url).href);
${coreNames.map(name => `export const ${name} = core.${name};`).join('\n')}`,
        }));
    },
};

let coreNames = [];
const core = await build({ ...common, entryPoints: { terminal: 'src/main.ts' }, format: 'esm', outdir: OUT, plugins: [toChunks] });
coreNames = core.metafile.outputs[`${OUT}/terminal.js`].exports.filter(name => name !== 'default');
await build({
    ...common, format: 'esm', outdir: OUT, plugins: [fromCore],
    entryPoints: Object.fromEntries(ON_DEMAND.map(file => [`chunks/${basename(file, '.ts')}`, file])),
});
await build({ ...common, entryPoints: { legacy: 'src/legacy.ts' }, format: 'iife', outdir: OUT });
