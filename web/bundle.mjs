import { copyFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { transform } from 'esbuild-wasm';
const destination = '../app/src/main/assets/terminal';
mkdirSync(destination, { recursive: true });
for (const [source, name] of [
  ['node_modules/@xterm/xterm/lib/xterm.js', 'xterm.js'],
  ['node_modules/@xterm/xterm/css/xterm.css', 'xterm.css'],
  ['node_modules/@xterm/addon-fit/lib/addon-fit.js', 'addon-fit.js'],
  ['node_modules/@xterm/xterm/LICENSE', 'LICENSE-xterm.txt'],
  ['node_modules/@xterm/addon-fit/LICENSE', 'LICENSE-addon-fit.txt'],
  ['webview-compat.js', 'webview-compat.js'], ['terminal.js', 'terminal.js'], ['terminal-links.js', 'terminal-links.js'], ['protocol.js', 'protocol.js'], ['index.html', 'index.html'],
  ['wide-table.html', 'wide-table.html'], ['wide-table.js', 'wide-table.js']
]) {
  const output = `${destination}/${name}`;
  // API 26 Google APIs ships Chromium 69. Lower syntax without changing xterm's global API.
  if (['xterm.js', 'terminal.js', 'terminal-links.js', 'wide-table.js'].includes(name)) {
    const { code } = await transform(readFileSync(source, 'utf8'), {
      target: 'chrome69', charset: 'utf8', legalComments: 'inline',
      minifyWhitespace: name === 'xterm.js'
    });
    writeFileSync(output, code);
  } else copyFileSync(source, output);
}
const preview='../app/src/main/assets/preview';
mkdirSync(preview,{recursive:true});
for(const [source,name] of [
  ['node_modules/marked/lib/marked.umd.js','marked.js'],
  ['node_modules/marked/LICENSE','LICENSE-marked.txt'],
  ['node_modules/dompurify/dist/purify.min.js','purify.js'],
  ['node_modules/dompurify/LICENSE','LICENSE-dompurify.txt'],
  ['preview.js','preview.js'],['preview-paths.js','preview-paths.js'],['preview-lazy.js','preview-lazy.js']
]) copyFileSync(source,`${preview}/${name}`);
