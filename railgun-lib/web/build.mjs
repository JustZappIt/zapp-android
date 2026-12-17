// Bundles src/ into the assets the hidden WebView loads: `npm ci --ignore-scripts && npm run build`.
import { build } from 'esbuild';
import { copyFile, mkdir, rm } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { artifactMirror } from './artifact-mirror-plugin.mjs';
import { engineHooks } from './engine-hooks-plugin.mjs';
import { sepoliaList } from './sepolia-list-plugin.mjs';

const require = createRequire(import.meta.url);
// From this file, not the working directory: the output is deleted before each build.
const here = path.dirname(fileURLToPath(import.meta.url));
const out = path.join(here, '../src/main/assets/railgun');

// wasm-bindgen's loaders fetch these next to the bundle (`new URL(file, import.meta.url)`).
const wasm = [
  '@railgun-community/poseidon-hash-wasm/pkg-esm/poseidon_hash_wasm_bg.wasm',
  '@railgun-community/curve25519-scalarmult-wasm/pkg-esm/curve25519_scalarmult_wasm_bg.wasm',
];

const browserBuilds = {
  name: 'browser-builds',
  setup(build) {
    // require() would get the Node builds, which read their wasm from disk; use wasm-bindgen's web builds.
    const web = {
      '@railgun-community/poseidon-hash-wasm': '@railgun-community/poseidon-hash-wasm/index.mjs',
      '@railgun-community/curve25519-scalarmult-wasm':
        '@railgun-community/curve25519-scalarmult-wasm/pkg-esm/curve25519_scalarmult_wasm.js',
    };
    build.onResolve({ filter: /^@railgun-community\/(poseidon-hash-wasm|curve25519-scalarmult-wasm)$/ }, (args) => ({
      path: require.resolve(web[args.path]),
    }));
    // micro-ftch (circomlibjs → web3-utils → @ethereumjs/util) requires these only in its Node path.
    build.onResolve({ filter: /^(http|https|url|zlib)$/ }, (args) => ({ path: args.path, namespace: 'node-stub' }));
    build.onLoad({ filter: /.*/, namespace: 'node-stub' }, () => ({ contents: 'module.exports = {};' }));
  },
};

const target = ['chrome100'];

// The note keys worker (src/note-keys.js), bundled on its own and put in place of src/note-keys-worker-source.js.
const worker = await build({
  absWorkingDir: here,
  entryPoints: ['src/note-keys-worker.js'],
  bundle: true,
  format: 'esm',
  platform: 'browser',
  target,
  minify: true,
  legalComments: 'none',
  write: false,
  logLevel: 'warning',
});
const noteKeysWorker = {
  name: 'note-keys-worker',
  setup(build) {
    build.onLoad({ filter: /src[\\/]note-keys-worker-source\.js$/ }, () => ({
      contents: `export default ${JSON.stringify(worker.outputFiles[0].text)};`,
      loader: 'js',
    }));
  },
};

await rm(out, { recursive: true, force: true });
await mkdir(out, { recursive: true });

const result = await build({
  absWorkingDir: here,
  entryPoints: ['src/index.js'],
  outfile: path.join(out, 'railgun.js'),
  bundle: true,
  format: 'esm',
  platform: 'browser',
  target,
  minify: true,
  legalComments: 'external',
  metafile: true,
  inject: ['src/shims.js'],
  define: {
    global: 'globalThis',
    'process.env.NODE_ENV': '"production"',
  },
  alias: {
    crypto: 'crypto-browserify',
    stream: 'stream-browserify',
  },
  // The SDK's circuit artifacts come from its own gateway, and from our mirror when that fails; Sepolia's transaction
  // list comes from our repaired copy; parts of the engine's sync run the page's code (engine-hooks-plugin.mjs), and
  // its note keys are worked out in a worker.
  plugins: [browserBuilds, artifactMirror, sepoliaList, engineHooks, noteKeysWorker],
  logLevel: 'warning',
});

await copyFile(path.join(here, 'src/index.html'), path.join(out, 'index.html'));
for (const file of wasm) {
  await copyFile(require.resolve(file), path.join(out, path.basename(file)));
}

const bytes = Object.values(result.metafile.outputs).reduce((sum, { bytes }) => sum + bytes, 0);
console.log(`railgun.js and legal notices: ${(bytes / 1024 / 1024).toFixed(2)} MiB in ${out}`);
