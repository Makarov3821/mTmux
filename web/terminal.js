/* Trusted bundled terminal only. Links are classified by native UI, never navigated here. */
const terminal = new Terminal({
  cursorBlink: true, fontSize: 14, scrollback: 3000,
  theme: { background: '#111916', foreground: '#e2eee8' },
  allowProposedApi: false
});
const fit = new FitAddon.FitAddon();
terminal.loadAddon(fit);
terminal.open(document.getElementById('terminal'));
// xterm 5.5 falls back to reserving 15px for a scrollbar when the measured width is 0.
// Android WebView uses overlay scrollbars, so that reservation left a blank strip of
// one to two columns on the right. Only drop it when the scrollbar really takes no width.
{
  const viewport = document.querySelector('.xterm-viewport');
  if (viewport && viewport.offsetWidth - viewport.clientWidth === 0) terminal._core.viewport.scrollBarWidth = 0;
}
let connected = false;
let connectionToken = '';
let draftData = null;
let writes = Promise.resolve();
let gesture = null;
let remoteTouch = true;
let wideTablesAvailable = false;
let scrollSensitivity = 1;
let scrollFrame = 0;
let fixedCols = 0;
let fixedRows = 0;
let fitFixedWidth = false;
let gridScale = 1;
let panX = 0;
let panY = 0;
let viewOnly = false;
window.setViewOnly = value => { if (viewOnly !== !!value) cancelGesture(); viewOnly = !!value; };
let suppressAutoReplies = false;
function cancelGesture() {
  gesture = null;
  if (scrollFrame) cancelAnimationFrame(scrollFrame);
  scrollFrame = 0;
}
terminal.textarea?.setAttribute("inputmode", "none");
// The Android IME owns composing text. Never write a local echo into the remote screen.
const composing = document.createElement('div');
Object.assign(composing.style, {position:'absolute', zIndex:'7', pointerEvents:'none',
  display:'none', whiteSpace:'pre', maxWidth:'95%', overflow:'hidden',
  borderBottom:'2px solid currentColor', background:'var(--composition-bg, #263b32)',
  color:'inherit', padding:'1px 3px', borderRadius:'3px'});
terminal.element.appendChild(composing);
window.showComposition = text => {
  composing.textContent = text;
  composing.style.display = text ? 'block' : 'none';
  positionComposition();
};
function positionComposition() {
  const screen = terminal.element.querySelector('.xterm-screen');
  if (!screen || !composing.textContent) return;
  const buffer = terminal.buffer.active;
  const cellWidth = screen.clientWidth / terminal.cols;
  const cellHeight = screen.clientHeight / terminal.rows;
  composing.style.left = `${Math.max(0, Math.min(buffer.cursorX * cellWidth, screen.clientWidth - composing.offsetWidth))}px`;
  composing.style.top = `${Math.max(0, Math.min((buffer.baseY + buffer.cursorY - buffer.viewportY) * cellHeight, screen.clientHeight - cellHeight))}px`;
  composing.style.fontSize = `${terminal.options.fontSize}px`;
  composing.style.lineHeight = `${cellHeight}px`;
  composing.style.background = terminal.options.theme.background;
  composing.style.color = terminal.options.theme.foreground;
  if (fitFixedWidth) updateVisibleArea();
}
terminal.onCursorMove(positionComposition);
terminal.onResize(positionComposition);
terminal.onData(data => {
  if (draftData !== null) { draftData.push(data); return; }
  if (suppressAutoReplies || viewOnly) return;
  if (connected) NativeTerminal.input(connectionToken, data);
});
terminal.onBinary(data => {
  if (suppressAutoReplies || viewOnly) return;
  if (connected) NativeTerminal.binaryInput(connectionToken, btoa(data));
});
// On attach and after a PTY resize the remote may repaint in many writes.
// Keep only the last painted rows visible while xterm parses the burst. Never
// hold parser acknowledgements, and bound the wait for continuously busy jobs.
const screen = terminal.element.querySelector('.xterm-screen');
let firstPaint = false;
let repaintUntil = 0;
let heldRows = null;
let revealTimer = 0;
let revealLimit = 0;
function revealGrid() {
  clearTimeout(revealLimit);
  clearTimeout(revealTimer);
  revealLimit = 0;
  heldRows?.remove();
  heldRows = null;
  screen.style.visibility = '';
}
function beginRepaint() {
  clearTimeout(revealTimer);
  if (revealLimit) return;
  cancelGesture();
  if (!firstPaint) {
    heldRows = screen.querySelector('.xterm-rows')?.cloneNode(true);
    if (heldRows) {
      heldRows.setAttribute('aria-hidden', 'true');
      Object.assign(heldRows.style, {position: 'absolute', left: '0', top: '0',
        pointerEvents: 'none', transformOrigin: 'top left', transform: screen.style.transform});
      screen.after(heldRows);
    }
  }
  screen.style.visibility = 'hidden';
  revealLimit = setTimeout(revealGrid, 550);
}
terminal.onResize(({cols, rows}) => {
  if (fixedCols) return;
  if (connected) repaintUntil = performance.now() + 900;
  NativeTerminal.resize(cols, rows);
});
function reportLocalSize() {
  const size = fit.proposeDimensions();
  if (size) NativeTerminal.resize(size.cols, size.rows);
}
let layoutTimer;
new ResizeObserver(([entry]) => {
  clearTimeout(layoutTimer);
  if (!entry.contentRect.width || !entry.contentRect.height) return;
  if (fixedCols) { updateVisibleArea(); reportLocalSize(); return; }
  if (!connected) { fit.fit(); return; }
  // Android rotation can report several intermediate sizes, each of which
  // would reflow scrollback and request a fresh remote redraw.
  cancelGesture();
  layoutTimer = setTimeout(() => {
    if (fixedCols) return;
    const size = fit.proposeDimensions();
    if (!size || (size.cols === terminal.cols && size.rows === terminal.rows)) return;
    // fit clears the DOM rows synchronously, before the next onRender.
    if (connected && !firstPaint && !revealLimit) {
      beginRepaint();
      revealTimer = setTimeout(revealGrid, 180);
    }
    fit.fit();
  }, 85);
}).observe(document.getElementById('terminal'));
function enqueueOutput(base64, id, token, snapshot) {
  writes = writes.then(() => new Promise(resolve => {
    if (token !== connectionToken) { NativeTerminal.ack(id); resolve(); return; }
    if (connected && (firstPaint || snapshot || revealLimit || performance.now() < repaintUntil)) {
      beginRepaint();
      firstPaint = false;
      repaintUntil = 0;
    }
    fileLinks.invalidate();
    if (snapshot) {
      suppressAutoReplies = true;
      terminal.reset();
    }
    terminal.write(TerminalProtocol.decode(base64), () => {
      suppressAutoReplies = false;
      if (token === connectionToken && revealLimit) revealTimer = setTimeout(revealGrid, 75);
      NativeTerminal.ack(id);
      resolve();
    });
  }));
}
window.receive = (base64, id, token = connectionToken) => enqueueOutput(base64, id, token, false);
window.receiveSnapshot = (base64, id, token = connectionToken) => enqueueOutput(base64, id, token, true);
window.setFixedGeometry = (cols, rows, fitWidth = false) => {
  const c = Math.max(0, Math.floor(Number(cols) || 0));
  const r = Math.max(0, Math.floor(Number(rows) || 0));
  const scaleToWidth = c > 0 && r > 0 && fitWidth;
  if (fixedCols === c && fixedRows === r && fitFixedWidth === scaleToWidth) return;
  cancelGesture();
  fitFixedWidth = scaleToWidth;
  fixedCols = c;
  fixedRows = r;
  panX = panY = 0;
  if (fixedCols > 0 && fixedRows > 0) {
    terminal.resize(fixedCols, fixedRows);
    reportLocalSize();
    updateVisibleArea();
  } else {
    updateVisibleArea();
    fit.fit();
  }
};
window.setConnection = (token, tablesAvailable = false) => {
  cancelGesture();
  viewOnly = false;
  wideTablesAvailable = tablesAvailable;
  window.showComposition('');
  revealGrid();
  repaintUntil = 0;
  connected = token !== '';
  firstPaint = connected;
  inputFocused = false;
  revealBottom = false;
  updateVisibleArea();
  connectionToken = token;
  terminal.options.disableStdin = !connected;
};
window.pasteDraft = (text, token) => {
  try {
    if (!connected || token !== connectionToken) return NativeTerminal.notice('CONNECTION_CHANGED');
    const error = TerminalProtocol.validatePaste(text, terminal.modes.bracketedPasteMode);
    if (error) return NativeTerminal.notice(error);
    terminal.paste(text);
  } finally {
    // Native UI enables Enter only after the paste's input callback has been queued.
    NativeTerminal.pasteFinished(token);
  }
};
window.sendDraft = (text, token, id, enter) => {
  if (!connected || token !== connectionToken) {
    NativeTerminal.notice('CONNECTION_CHANGED');
    return NativeTerminal.pasteFinished(token);
  }
  const error = TerminalProtocol.validatePaste(text, terminal.modes.bracketedPasteMode);
  if (error) {
    NativeTerminal.notice(error);
    return NativeTerminal.pasteFinished(token);
  }
  // Encode with xterm's actual bracketed-paste mode, then write text + Enter
  // as one ordered native operation. No command or shell quoting is involved.
  draftData = [];
  let data;
  try { terminal.paste(text); data = draftData.join(''); }
  finally { draftData = null; }
  NativeTerminal.draftInput(token, id, data + (enter ? '\r' : ''));
};
window.setFont = size => {
  terminal.options.fontSize = size;
  if (fixedCols > 0 && fixedRows > 0) {
    terminal.resize(fixedCols, fixedRows);
    reportLocalSize();
    updateVisibleArea();
  } else {
    fit.fit();
  }
};
window.copySelection = () => NativeTerminal.copy(terminal.getSelection());
let visibleHeight = window.innerHeight;
let revealBottom = false;
let inputFocused = false;
function maxPanX() {
  if (fitFixedWidth || fixedCols <= 0 || fixedRows <= 0) return 0;
  const s = terminal.element.querySelector('.xterm-screen');
  if (!s) return 0;
  return Math.max(0, s.scrollWidth - window.innerWidth);
}
function updateVisibleArea() {
  const offsetY = revealBottom ? Math.max(0, window.innerHeight - visibleHeight) : 0;
  panX = Math.max(0, Math.min(maxPanX(), panX));
  const grid = terminal.element.querySelector('.xterm-screen');
  // Preserve the source grid when the remote PTY cannot be resized.
  gridScale = fitFixedWidth ? Math.min(1, window.innerWidth / Math.max(1, grid.offsetWidth)) : 1;
  const maxY = fixedRows ? Math.max(0, grid.clientHeight * gridScale - visibleHeight) : 0;
  panY = revealBottom ? maxY : Math.max(0, Math.min(maxY, panY));
  // Keep the clipping viewport and touch surface stationary while moving the grid.
  const shift = `translate(${-panX}px, ${fixedRows ? -panY : 0}px)`;
  grid.style.transformOrigin = 'top left';
  grid.style.transform = shift + (gridScale === 1 ? '' : ` scale(${gridScale})`);
  composing.style.transformOrigin = 'top left';
  composing.style.transform = gridScale === 1 ? shift :
    `translate(${composing.offsetLeft * (gridScale - 1)}px, ${composing.offsetTop * (gridScale - 1) - panY}px) scale(${gridScale})`;
  document.getElementById('terminal').style.transform = fixedRows ? '' : `translateY(${-offsetY}px)`;
}
window.setVisibleHeight = height => {
  visibleHeight = Math.max(1, Number(height) || window.innerHeight);
  if (visibleHeight >= window.innerHeight) revealBottom = false;
  updateVisibleArea();
  if (inputFocused) window.revealInputCursor();
};
// Focus can arrive before the IME's first viewport update; remember it through the animation.
window.setInputFocus = focused => {
  inputFocused = connected && Boolean(focused);
  if (inputFocused) window.revealInputCursor();
};
window.scrollLatest = () => { terminal.scrollToBottom(); revealBottom = true; updateVisibleArea(); };
window.revealInputCursor = () => {
  const buffer = terminal.buffer.active;
  if (buffer.viewportY < buffer.baseY) return;
  const screen = terminal.element.querySelector('.xterm-screen');
  if (screen && (buffer.cursorY + 1) * screen.clientHeight * gridScale / terminal.rows > visibleHeight) {
    revealBottom = true; updateVisibleArea();
  }
};
window.resetTerminal = () => { writes = writes.then(() => terminal.reset()); };
// Let xterm encode the currently negotiated mouse protocol (SGR, legacy, etc.).
// Never substitute arrow keys when the application has not requested a mouse.
const container = document.getElementById('terminal');
function hitWideTable(x, y) {
  if (!connected || !wideTablesAvailable || terminal.cols > 300) return null;
  const bounds = screen.getBoundingClientRect();
  const buffer = terminal.buffer.active;
  const row = Math.floor((y - bounds.top) * terminal.rows / bounds.height);
  const column = Math.floor((x - bounds.left) * terminal.cols / bounds.width);
  if (row < 0 || row >= terminal.rows || column < 0 || column >= terminal.cols ||
      buffer.viewportY !== buffer.baseY) return null;
  const read = index => buffer.getLine(buffer.viewportY + index)?.translateToString(true) || '';
  const text = read(row);
  if (!text.trim()) return null;
  const nearby = [text];
  for (const direction of [-1, 1]) {
    for (let step = 1; step <= 10; step++) {
      const index = row + step * direction;
      if (index < 0 || index >= terminal.rows) break;
      const line = read(index);
      if (!line.trim()) break;
      nearby.push(line);
    }
  }
  const edge = /[│┌┐└┘├┤┬┼┴╭╮╰╯]|─{3}/;
  const hasJunction = nearby.some(line => /[┬┼┴]/.test(line) && /─{3}/.test(line));
  const columnRows = nearby.filter(line => (line.match(/│/g) || []).length >= 3).length;
  if ((!hasJunction && columnRows < 2) ||
      (!edge.test(text) && !(row > 0 && row + 1 < terminal.rows &&
        edge.test(read(row - 1)) && edge.test(read(row + 1))))) return null;
  return {row, column, text, columns: terminal.cols, baseY: buffer.baseY};
}
function selectWideTableRow({row, column}) {
  const buffer = terminal.buffer.active;
  const firstRow = Math.max(0, row - 10);
  const cells = [];
  for (let index = firstRow; index <= Math.min(terminal.rows - 1, row + 10); index++) {
    const line = buffer.getLine(buffer.viewportY + index);
    cells.push(Array.from({ length: terminal.cols }, (_, col) => {
      const cell = line?.getCell(col);
      return cell?.getWidth() === 0 ? '' : cell?.getChars() || ' ';
    }));
  }
  NativeTerminal.selectWideTable(connectionToken, JSON.stringify({
    columns: terminal.cols, row, column, firstRow, cells
  }));
}
const fileLinks = TerminalLinks.install(terminal,screen,uri=> {
  if(connected) NativeTerminal.openLink?.(connectionToken,uri);
});
// Touch targets must outlive xterm's replaceChildren() on every text redraw.
// Otherwise a finger starting on a glyph remains targeted at a detached span
// and subsequent touchmove events never reach our container.
const touchSurface = document.createElement('div');
touchSurface.className = 'terminal-touch-surface';
touchSurface.setAttribute('aria-hidden', 'true');
Object.assign(touchSurface.style, {position: 'absolute', left: '0', top: '0', right: '0', bottom: '0', zIndex: '5', touchAction: 'none'});
terminal.element.appendChild(touchSurface);
window.setRemoteTouch = enabled => { remoteTouch = enabled; cancelGesture(); };
window.setScrollSensitivity = value => {
  scrollSensitivity = TerminalProtocol.normalizeScrollSpeed(value);
  cancelGesture();
};
function hasRemoteMouse() { return connected && !viewOnly && remoteTouch && terminal.modes.mouseTrackingMode !== 'none'; }
function mouse(type, x, y, button = 0) {
  screen.dispatchEvent(new MouseEvent(type, {bubbles: true, cancelable: true,
    ...TerminalLinks.gridPoint(screen, x, y), button, buttons: type === 'mousedown' ? (button === 2 ? 2 : 1) : 0}));
}
// Keep fractional movement, and pace wheel notches over frames rather than
// sending a burst for every coalesced move. No momentum after release.
function scrollThreshold(g) {
  return g.remote ? g.cell * (g.firstWheel ? 1 : 3) : g.cell;
}
function queueScroll() {
  if (!scrollFrame) scrollFrame = requestAnimationFrame(drainScroll);
}
function drainScroll() {
  scrollFrame = 0;
  const g = gesture;
  if (!g || g.token !== connectionToken || !g.moved) return;
  if (g.remote) {
    // Convert each baseline notch to N mouse events. A bounded per-frame budget
    // prevents a 10x setting from flooding the native writer in one callback.
    if (!hasRemoteMouse()) return;
    while (Math.abs(g.pending) >= scrollThreshold(g)) {
      const direction = Math.sign(g.pending);
      g.pending -= direction * scrollThreshold(g);
      g.wheelCredits = Math.max(-80, Math.min(80, g.wheelCredits + direction * scrollSensitivity));
      g.firstWheel = false;
    }
    for (let count = 0; count < Math.min(8, scrollSensitivity) && g.wheelCredits; count++) {
      const direction = Math.sign(g.wheelCredits);
      screen.dispatchEvent(new WheelEvent('wheel', {bubbles: true, cancelable: true,
        ...TerminalLinks.gridPoint(screen, g.x, g.y), deltaY: direction, deltaMode: 1}));
      g.wheelCredits -= direction;
    }
  } else {
    const lines = Math.max(-2, Math.min(2, Math.trunc(g.pending / g.cell)));
    terminal.scrollLines(lines);
    g.pending -= lines * g.cell;
  }
  if (Math.abs(g.pending) >= scrollThreshold(g) || (g.remote && g.wheelCredits)) queueScroll();
}
container.addEventListener('touchstart', event => {
  cancelGesture();
  // Let the first swipe or link tap finish the initial paint immediately.
  // Swiping also works over a held frame, but its tap targets may have moved.
  const previousFrame = !!heldRows;
  if (revealLimit) revealGrid();
  gesture = event.touches.length === 1 ? {previousFrame, x: event.touches[0].clientX,
    y: event.touches[0].clientY, lastX: event.touches[0].clientX, lastY: event.touches[0].clientY, pending: 0, direction: 0,
    axis: '', cell: Math.max(1, screen.getBoundingClientRect().height / terminal.rows),
    remote: hasRemoteMouse(), firstWheel: true, wheelCredits: 0,
    started: performance.now(), moved: false, token: connectionToken,
    link:fileLinks.hit(event.touches[0].clientX,event.touches[0].clientY)} : null;
  if (gesture && !gesture.link) gesture.table = hitWideTable(gesture.x, gesture.y);
  event.preventDefault();
  event.stopImmediatePropagation();
}, {capture: true, passive: false});
container.addEventListener('touchmove', event => {
  if (gesture && event.touches.length === 1 && gesture.token === connectionToken) {
    const current = event.touches[0];
    if (Math.hypot(current.clientX - gesture.x, current.clientY - gesture.y) > 8) {
      gesture.moved = true;
      if (!gesture.axis) {
        gesture.axis = (maxPanX() > 0 && Math.abs(current.clientX - gesture.x) > Math.abs(current.clientY - gesture.y) * 1.2) ? 'x' : 'y';
      }
    }
    if (gesture.moved && gesture.axis === 'x') {
      const dx = gesture.lastX - current.clientX;
      gesture.lastX = current.clientX;
      panX += dx;
      updateVisibleArea();
    } else if (gesture.moved) {
      let delta = gesture.lastY - current.clientY;
      if (fixedRows && !gesture.remote) {
        const before = panY;
        revealBottom = false;
        panY += delta;
        updateVisibleArea();
        delta -= panY - before;
      }
      gesture.lastY = current.clientY;
      if (delta) {
        if (gesture.direction && Math.sign(delta) !== gesture.direction) {
          gesture.pending = 0; gesture.wheelCredits = 0; // reversing must not fight an old backlog
          gesture.firstWheel = true;
        }
        gesture.direction = Math.sign(delta);
        gesture.pending += delta;
        // Bound latency if the remote temporarily disables mouse reporting.
        gesture.pending = Math.max(-gesture.cell * 24, Math.min(gesture.cell * 24, gesture.pending));
        queueScroll();
      }
    }
  } else { cancelGesture(); }
  event.preventDefault();
  event.stopImmediatePropagation();
}, {capture: true, passive: false});
container.addEventListener('touchend', event => {
  if (gesture?.previousFrame && !gesture.moved) cancelGesture();
  if(gesture && !gesture.moved && gesture.token===connectionToken && connected && performance.now()-gesture.started<550 && gesture.link) {
    const target=fileLinks.hit(gesture.x,gesture.y);
    if(target?.uri && !(target.pending && gesture.link.pending) && target.uri===gesture.link.uri &&
        target.line===gesture.link.line && target.row===gesture.link.row) {
      NativeTerminal.openLink?.(connectionToken,target.uri);
      cancelGesture();event.preventDefault();event.stopImmediatePropagation();return;
    }
    // Output changed under the finger: do not click a different Agent control instead.
    cancelGesture();event.preventDefault();event.stopImmediatePropagation();return;
  }
  if (gesture?.table && !gesture.moved && gesture.token === connectionToken && connected &&
      performance.now() - gesture.started < 550) {
    const target = hitWideTable(gesture.x, gesture.y);
    if (target && Object.keys(target).every(key => target[key] === gesture.table[key]) && !fileLinks.hit(gesture.x, gesture.y)) {
      selectWideTableRow(target);
    }
    cancelGesture(); event.preventDefault(); event.stopImmediatePropagation(); return;
  }
  // A quick stroke can finish before the browser's next animation frame.
  // Commit at most one bounded frame now, then discard all backlog on release.
  if (gesture?.moved) {
    if (scrollFrame) cancelAnimationFrame(scrollFrame);
    scrollFrame = 0;
    drainScroll();
  }
  if (gesture && !gesture.moved && gesture.token === connectionToken && hasRemoteMouse()) {
    const button = performance.now() - gesture.started > 550 ? 2 : 0;
    mouse('mousedown', gesture.x, gesture.y, button);
    mouse('mouseup', gesture.x, gesture.y, button);
  }
  if (!viewOnly && gesture && !gesture.moved && gesture.token === connectionToken && connected && performance.now() - gesture.started < 550)
    NativeTerminal.focusInput?.();
  cancelGesture();
  event.preventDefault();
  event.stopImmediatePropagation();
}, {capture: true, passive: false});
container.addEventListener('touchcancel', cancelGesture, {capture: true});
// Prevent WebView from opening its context menu or generating a second click.
container.addEventListener('contextmenu', event => event.preventDefault());
terminal.onScroll(() => NativeTerminal.reading?.(terminal.buffer.active.viewportY < terminal.buffer.active.baseY));
fit.fit();
setConnection('');
NativeTerminal.ready(terminal.cols, terminal.rows);

// A bounded, immutable text export; never requests remote history or emits input.
window.terminalSnapshot = () => {
  const buffer = terminal.buffer.active;
  let text = '', viewportOffset = 0, clipped = false;
  for (let i = 0; i < buffer.length; i++) {
    const line = buffer.getLine(i);
    if (i > 0 && !line.isWrapped) text += '\n';
    if (i === buffer.viewportY) viewportOffset = text.length;
    const nextWrapped = buffer.getLine(i + 1)?.isWrapped;
    text += line.translateToString(!nextWrapped);
    if (text.length > 200000) {
      let removed = text.length - 200000;
      // Do not split a surrogate pair at the retained boundary.
      if (text.charCodeAt(removed) >= 0xDC00 && text.charCodeAt(removed) <= 0xDFFF) removed++;
      text = text.slice(removed);
      viewportOffset = Math.max(0, viewportOffset - removed);
      clipped = true;
    }
  }
  text = text.replace(/\n+$/, '');
  return {text, clipped, viewportOffset: Math.min(viewportOffset, text.length)};
};

window.setTerminalAppearance = (dark, palette) => {
  const background = palette?.background || (dark ? '#111916' : '#f7faf8');
  document.documentElement.style.background = background;
  document.body.style.background = background;
  terminal.options.minimumContrastRatio = 4.5;
  terminal.options.theme = palette || (dark ? {
    background, foreground:'#e2eee8',cursor:'#79d5b0',cursorAccent:background,selectionBackground:'#426b59',
    black:'#26352c',red:'#ed7777',green:'#79d5a0',yellow:'#e6ce75',blue:'#83adf2',magenta:'#ce9aed',cyan:'#75cdd5',white:'#dce8e0',
    brightBlack:'#8b9e90',brightRed:'#ff9b9b',brightGreen:'#a0efb6',brightYellow:'#f4e09b',brightBlue:'#aecaff',brightMagenta:'#e2b7f7',brightCyan:'#9ae6ee',brightWhite:'#ffffff'
  } : {
    background, foreground:'#18251e',cursor:'#176b4d',cursorAccent:background,selectionBackground:'#badbca',
    black:'#18251e',red:'#af2525',green:'#176b39',yellow:'#795900',blue:'#245caf',magenta:'#823f9b',cyan:'#086b76',white:'#586b60',
    brightBlack:'#63766a',brightRed:'#a82d35',brightGreen:'#206d37',brightYellow:'#806000',brightBlue:'#355eb0',brightMagenta:'#8c459a',brightCyan:'#176875',brightWhite:'#374c40'
  });
};
