// Local terminal pages only. Chromium 69 predates these APIs used by xterm 5.5.
if (!window.globalThis) window.globalThis = window;
if (!window.queueMicrotask) window.queueMicrotask = fn => Promise.resolve().then(fn);
for (const type of [Element, DocumentFragment]) {
  if (!type.prototype.replaceChildren) {
    type.prototype.replaceChildren = function (...nodes) {
      this.textContent = '';
      this.append(...nodes);
    };
  }
}
