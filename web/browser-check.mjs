// Desktop Chromium smoke test of the actual bundled terminal, not an Android IME test.
import { chromium } from 'playwright-core';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { resolve, extname } from 'node:path';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';
const root = resolve('../app/src/main/assets/terminal');
const server = createServer(async (request, response) => {
  try {
    const path = resolve(root, '.' + (request.url === '/' ? '/index.html' : request.url));
    if (!path.startsWith(root + '/')) throw new Error('outside assets');
    response.setHeader('Content-Type', ({'.html':'text/html','.js':'text/javascript','.css':'text/css'})[extname(path)] || 'text/plain');
    response.end(await readFile(path));
  } catch { response.writeHead(404); response.end(); }
});
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
let browser;
try {
  browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome', headless: true, args: ['--no-sandbox'] });
  const page = await browser.newPage({ viewport: { width: 412, height: 500 } });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  await page.addInitScript(() => {
    window.events = [];
    window.NativeTerminal = Object.fromEntries(['ready','resize','input','draftInput','notice','ack','copy','pasteFinished','binaryInput','focusInput','openLink'].map(name => [name, (...args) => events.push([name, ...args])]));
  });
  await page.goto(process.env.TERMINAL_TEST_FILE ? pathToFileURL(resolve(root,'index.html')).href : `http://127.0.0.1:${server.address().port}/`);
  await page.waitForFunction(() => events.some(e => e[0] === 'ready'));
  async function feed(text, id) {
    await page.evaluate(([data, id]) => receive(data, id), [Buffer.from(text).toString('base64'), id]);
    await page.waitForFunction(id => events.some(e => e[0] === 'ack' && e[1] === id), id);
    await page.waitForFunction(() => getComputedStyle(screen).visibility === 'visible');
    // Touch assertions target a painted frame, not only the parser acknowledgement.
    await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));
  }
  // Simulate an attach delivered in pieces, each separated by an actual paint.
  await page.evaluate(async () => {
    setConnection('attach', true);
    for (let i = 0; i < 6; i++) {
      receive(btoa(('chunk-' + i + '\r\n').repeat(100)), 'part-' + i);
      await writes;
      await new Promise(requestAnimationFrame);
      if (getComputedStyle(screen).visibility === 'visible') throw Error('partial attach displayed');
    }
  });
  await page.waitForFunction(() => getComputedStyle(screen).visibility === 'visible');
  assert.deepEqual(await page.evaluate(() => [events.filter(e=>e[0]==='ack').length,
    terminal.buffer.active.viewportY === terminal.buffer.active.baseY,
    screen.textContent.includes('chunk-5'), terminalSnapshot().text.includes('chunk-0')]), [6,true,true,true]);
  const resizeCount = await page.evaluate(() => events.filter(e=>e[0]==='resize').length);
  for (const [width,height] of [[520,420],[710,410],[740,360]]) {
    await page.setViewportSize({width,height});
    await page.evaluate(() => new Promise(requestAnimationFrame));
  }
  await page.waitForFunction(() => terminal.cols===fit.proposeDimensions().cols && terminal.rows===fit.proposeDimensions().rows);
  assert.equal(await page.evaluate(() => events.filter(e=>e[0]==='resize').length)-resizeCount,1);
  await page.evaluate(async () => {
    receiveSnapshot(btoa('snapshot\r\n'.repeat(1000)+'\x1b[6n'), 'rotation');
    await writes;
    await new Promise(requestAnimationFrame);
    receive(btoa('live-tail'), 'tail');
    await writes;
  });
  assert.deepEqual(await page.evaluate(() => [getComputedStyle(screen).visibility,
    terminal.element.querySelector('.xterm-screen + .xterm-rows')?.textContent.includes('chunk-5')]),['hidden',true]);
  await page.waitForFunction(() => getComputedStyle(screen).visibility === 'visible');
  assert.deepEqual(await page.evaluate(() => [screen.textContent.includes('live-tail'),
    terminal.element.querySelectorAll('.xterm-rows').length, events.some(e=>e[0]==='input'||e[0]==='binaryInput')]),[true,1,false]);
  // Continuous output must become visible even if there is no quiet interval.
  const shownWhileBusy = await page.evaluate(async () => {
    setConnection('busy');
    const start = performance.now();
    do {
      receive(btoa('progress\r\n'), 'busy');
      await writes;
      if (getComputedStyle(screen).visibility === 'visible') return true;
      await new Promise(requestAnimationFrame);
    } while (performance.now() - start < 1500);
    return false;
  });
  assert.ok(shownWhileBusy, 'continuous output stayed hidden');
  // A first gesture should not be lost. A tap on a previous frame, however,
  // must never be applied to a different link at the same coordinates.
  await page.evaluate(async () => {
    setConnection('early-tap');
    resetTerminal();
    receive(btoa('first.md'), 'first-link');
    await writes;
    await new Promise(requestAnimationFrame);
  });
  await touch('touchstart',8,8); await touch('touchend',8,8);
  assert.deepEqual(await page.evaluate(()=>events.filter(e=>e[0]==='openLink').at(-1)),['openLink','early-tap','first.md']);
  await page.evaluate(async () => {
    receiveSnapshot(btoa('other.md'), 'changed-link');
    await writes;
    await new Promise(requestAnimationFrame);
  });
  await touch('touchstart',8,8); await touch('touchend',8,8);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='openLink').length),1);
  await page.evaluate(() => {
    events.length = 0;
    receiveSnapshot(btoa('previous'), 'old-frame');
    return writes.then(() => { setConnection(''); resetTerminal(); });
  });
  assert.equal(await page.evaluate(() => terminal.element.querySelectorAll('.xterm-rows').length),1);
  await page.setViewportSize({width:412,height:500});
  await page.waitForFunction(() => terminal.cols===fit.proposeDimensions().cols);
  await feed('\x1b[32m中文 Agent\x1b[0m', 'a');
  assert.equal(await page.evaluate(() => terminal.buffer.active.getLine(0).translateToString(true)), '中文 Agent');
  await page.evaluate(() => { setConnection('session-a'); pasteDraft('你好', 'session-a'); });
  assert.deepEqual(await page.evaluate(() => events.filter(e => e[0] === 'input').at(-1)), ['input', 'session-a', '你好']);
  assert.deepEqual(await page.evaluate(() => events.at(-1)), ['pasteFinished', 'session-a']);
  const beforeComposition = await page.evaluate(() => terminal.buffer.active.getLine(0).translateToString(true));
  await page.evaluate(() => showComposition('nihao <script>中文'));
  assert.equal(await page.evaluate(() => composing.textContent), 'nihao <script>中文');
  assert.equal(await page.evaluate(() => terminal.buffer.active.getLine(0).translateToString(true)), beforeComposition);
  assert.equal(await page.evaluate(() => composing.querySelector('script')), null);
  await page.evaluate(() => showComposition(''));
  assert.equal(await page.evaluate(() => composing.style.display), 'none');
  // A visible Send action is a single ordered native write, not a bare Enter.
  await page.evaluate(() => sendDraft('pwd', 'session-a', 'draft-1', true));
  assert.deepEqual(await page.evaluate(() => events.at(-1)), ['draftInput', 'session-a', 'draft-1', 'pwd\r']);
  await page.evaluate(() => sendDraft('ls', 'session-a', 'draft-2', false));
  assert.deepEqual(await page.evaluate(() => events.at(-1)), ['draftInput', 'session-a', 'draft-2', 'ls']);
  const count = await page.evaluate(() => events.filter(e => e[0] === 'input').length);
  await page.evaluate(() => { setConnection(''); pasteDraft('must-not-send', 'session-a'); });
  await page.evaluate(() => sendDraft('must-not-execute', 'session-a', 'offline', true));
  assert.equal(await page.evaluate(() => events.filter(e => e[0] === 'draftInput').length), 2);
  assert.equal(await page.evaluate(() => events.filter(e => e[0] === 'input').length), count);
  await page.evaluate(() => { setConnection('session-b'); pasteDraft('stale', 'session-a'); pasteDraft('one\ntwo', 'session-b'); });
  assert.equal(await page.evaluate(() => events.filter(e => e[0] === 'input').length), count);
  // Notices are stable codes for native localization, never page-built display text.
  assert.deepEqual(await page.evaluate(() => events.filter(e => e[0] === 'notice').slice(-2).map(e => e[1])),
    ['CONNECTION_CHANGED', 'PASTE_MULTILINE_UNSUPPORTED']);
  await feed('\x1b[?2004h', 'bracketed');
  await page.evaluate(() => pasteDraft('one\ntwo', 'session-b'));
  const pasted = await page.evaluate(() => events.filter(e => e[0] === 'input').at(-1));
  assert.equal(pasted[1], 'session-b');
  assert.equal(pasted[2], '\x1b[200~one\rtwo\x1b[201~');
  await page.evaluate(() => sendDraft('one\ntwo', 'session-b', 'multi', true));
  assert.deepEqual(await page.evaluate(() => events.at(-1)), ['draftInput', 'session-b', 'multi', '\x1b[200~one\rtwo\x1b[201~\r']);
  const before = await page.evaluate(() => terminal.rows);
  await page.setViewportSize({width: 412, height: 280});
  await page.waitForFunction(rows => terminal.rows < rows, before);
  // A parse still pending during disconnect must finish before clear, and stale
  // chunks must never repopulate the terminal after clear/reconnect.
  await page.evaluate(() => {
    receive(btoa('old-output'.repeat(5000)), 'old-pending', 'session-b');
    setConnection('');
    resetTerminal();
    receive(btoa('stale-output'), 'stale-output', 'session-b');
  });
  await page.waitForFunction(() => events.some(e => e[0] === 'ack' && e[1] === 'stale-output'));
  assert.equal(await page.evaluate(() => terminal.buffer.active.getLine(0).translateToString(true)), '');
  await page.evaluate(() => setConnection('session-c'));
  await feed('fresh-output', 'fresh');
  assert.equal(await page.evaluate(() => terminal.buffer.active.getLine(0).translateToString(true)), 'fresh-output');
  // Exercise actual xterm mouse encoding using touch events on the rendered screen.
  await feed('\x1b[?1000h\x1b[?1006h', 'mouse-sgr');
  assert.equal(await page.evaluate(() => document.elementFromPoint(100,80).className), 'terminal-touch-surface');
  await feed('\x1b[Hredrawn text under finger', 'redraw-overlay');
  assert.equal(await page.evaluate(() => document.elementFromPoint(100,80).className), 'terminal-touch-surface');
  async function touch(type, x, y) {
    await page.evaluate(([type, x, y]) => {
      const target = document.querySelector('.xterm-screen');
      const touch = new Touch({identifier: 1, target, clientX: x, clientY: y});
      target.dispatchEvent(new TouchEvent(type, {bubbles:true, cancelable:true,
        touches:type === 'touchend' || type === 'touchcancel' ? [] : [touch], changedTouches:[touch]}));
    }, [type,x,y]);
    if (type === 'touchmove') await page.waitForTimeout(80);
  }
  let mouseCount = await page.evaluate(() => events.filter(e => e[0] === 'input').length);
  await touch('touchstart', 100, 80); await touch('touchend', 100, 80);
  let sent = await page.evaluate(n => events.filter(e => e[0] === 'input').slice(n).map(e=>e[2]), mouseCount);
  assert.equal(sent.length, 2, 'one tap produces exactly one press and one release');
  assert.match(sent[0], /^\x1b\[<0;[0-9]+;[0-9]+M$/);
  assert.match(sent[1], /^\x1b\[<0;[0-9]+;[0-9]+m$/);
  mouseCount += 2;
  await touch('touchstart', 100, 80); await touch('touchmove', 100, 160); await touch('touchend', 100, 160);
  sent = await page.evaluate(n => events.filter(e => e[0] === 'input').slice(n).map(e=>e[2]), mouseCount);
  assert.ok(sent.length > 0);
  assert.ok(sent.every(e=>/^\x1b\[<64;[0-9]+;[0-9]+M$/.test(e)), 'drag down sends wheel up, never a click');
  mouseCount = await page.evaluate(() => events.filter(e => e[0] === 'input').length);
  await touch('touchstart', 100, 180); await touch('touchmove', 100, 80); await touch('touchend', 100, 80);
  sent = await page.evaluate(n => events.filter(e => e[0] === 'input').slice(n).map(e=>e[2]), mouseCount);
  assert.ok(sent.length > 0 && sent.every(e=>/^\x1b\[<65;[0-9]+;[0-9]+M$/.test(e)), 'drag up sends wheel down');
  mouseCount = await page.evaluate(() => events.filter(e => e[0] === 'input').length);
  await touch('touchstart', 100, 80); await page.waitForTimeout(600); await touch('touchend', 100, 80);
  sent = await page.evaluate(n => events.filter(e => e[0] === 'input').slice(n).map(e=>e[2]), mouseCount);
  assert.equal(sent.length, 2);
  assert.match(sent[0], /^\x1b\[<2;[0-9]+;[0-9]+M$/);
  assert.match(sent[1], /^\x1b\[<2;[0-9]+;[0-9]+m$/);
  // Smooth repeated small moves, through redraws, with a pause and a reversal.
  mouseCount = await page.evaluate(() => events.filter(e => e[0] === 'input').length);
  await touch('touchstart', 100, 70);
  const counts = [];
  for (let stage=0; stage<3; stage++) {
    for (let i=1; i<=12; i++) {
      await touch('touchmove',100,70+stage*55+i*55/12);
      await feed('\x1b[Hupdated ' + stage + ':' + i, 'move-'+stage+'-'+i);
    }
    counts.push(await page.evaluate(n=>events.filter(e=>e[0]==='input').length-n,mouseCount));
  }
  assert.ok(counts[0]>0 && counts[1]>counts[0] && counts[2]>counts[1], String(counts));
  assert.ok(counts[2] <= 5, 'default gain must not multiply a short drag into a wheel burst');
  const atRest=counts[2];
  await page.waitForTimeout(200);
  assert.equal(await page.evaluate(n=>events.filter(e=>e[0]==='input').length-n,mouseCount),atRest);
  await touch('touchmove',100,210);
  sent=await page.evaluate(n=>events.filter(e=>e[0]==='input').slice(n).map(e=>e[2]),mouseCount+atRest);
  assert.ok(sent.length>0 && sent.every(e=>/^\x1b\[<65;/.test(e)), 'reverse responds without draining old direction');
  await touch('touchend',100,210);
  const afterUp=await page.evaluate(()=>events.filter(e=>e[0]==='input').length);
  await page.waitForTimeout(200);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='input').length),afterUp);
  // Android can deliver a complete fast swipe before the next animation frame.
  await page.evaluate(() => {
    const target = document.querySelector('.terminal-touch-surface');
    for (const [type,y] of [['touchstart',80],['touchmove',180],['touchend',180]]) {
      const t = new Touch({identifier:1,target,clientX:100,clientY:y});
      target.dispatchEvent(new TouchEvent(type,{bubbles:true,cancelable:true,
        touches:type==='touchend'?[]:[t],changedTouches:[t]}));
    }
  });
  sent=await page.evaluate(n=>events.filter(e=>e[0]==='input').slice(n).map(e=>e[2]),afterUp);
  assert.equal(sent.length,1,'a same-frame stroke commits one notch on release');
  assert.match(sent[0],/^\x1b\[<64;/);
  await page.waitForTimeout(200);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='input').length),afterUp+1,
    'a fast stroke leaves no queued momentum after release');
  // Actual SGR wheel events must scale with speed, and release must clear all backlog.
  const speedCounts = [];
  for (const speed of [1,5,10]) {
    await page.evaluate(speed=>setScrollSensitivity(speed),speed);
    const start=await page.evaluate(()=>events.filter(e=>e[0]==='input').length);
    await touch('touchstart',100,70);
    for(let i=1;i<=12;i++) await touch('touchmove',100,70+i*10);
    await touch('touchend',100,190);
    const inputs=await page.evaluate(n=>events.filter(e=>e[0]==='input').slice(n).map(e=>e[2]),start);
    assert.ok(inputs.every(e=>/^\x1b\[<64;[0-9]+;[0-9]+M$/.test(e)));
    speedCounts.push(inputs.length);
    await page.waitForTimeout(100);
    assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='input').length),start+inputs.length);
  }
  assert.ok(speedCounts[1]>=speedCounts[0]*3,JSON.stringify(speedCounts));
  assert.ok(speedCounts[2]>=speedCounts[0]*7,JSON.stringify(speedCounts));
  console.log('SCROLL_SPEED events at 1x/5x/10x:',speedCounts);
  await page.evaluate(()=>setScrollSensitivity(10));
  const queuedStart=await page.evaluate(()=>events.filter(e=>e[0]==='input').length);
  await page.evaluate(()=>{
    const target=document.querySelector('.terminal-touch-surface');
    for (const [type,y] of [['touchstart',80],['touchmove',480]]) {
      const t=new Touch({identifier:1,target,clientX:100,clientY:y});
      target.dispatchEvent(new TouchEvent(type,{bubbles:true,cancelable:true,touches:[t],changedTouches:[t]}));
    }
    setConnection('speed-replacement');
  });
  await page.waitForTimeout(100);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='input').length),queuedStart);
  await page.evaluate(()=>setScrollSensitivity(1));
  await page.setViewportSize({width:1200,height:500});
  await page.waitForFunction(()=>terminal.cols > 110);
  await feed('\x1b[?1006l', 'mouse-legacy');
  await touch('touchstart', 1000, 80); await touch('touchend', 1000, 80);
  const binary = await page.evaluate(()=>events.filter(e=>e[0]==='binaryInput').map(e=>e[2]));
  assert.ok(binary.length >= 2, 'legacy mouse is forwarded through the byte-preserving binary bridge');
  assert.ok(Buffer.from(binary[0], 'base64').some(b=>b>127));
  const beforeGesture = await page.evaluate(()=>events.filter(e=>['input','binaryInput'].includes(e[0])).length);
  await touch('touchstart', 100, 80);
  await page.evaluate(()=>setConnection('replacement'));
  await touch('touchend', 100, 80);
  assert.equal(await page.evaluate(()=>events.filter(e=>['input','binaryInput'].includes(e[0])).length), beforeGesture);
  await feed('\x1b[?1000l\x1b[?1049h', 'alt-no-mouse');
  await touch('touchstart', 100, 80); await touch('touchmove', 100, 160); await touch('touchend', 100, 160);
  assert.equal(await page.evaluate(()=>events.filter(e=>['input','binaryInput'].includes(e[0])).length), beforeGesture,
    'unnegotiated mouse must not become arrow keys or accidental Agent actions');
  await feed('\x1b[>c', 'device-attributes');
  assert.deepEqual(await page.evaluate(()=>events.filter(e=>e[0]==='input').at(-1)),
    ['input','replacement','\x1b[>0;276;0c']);
  const beforeClip = await page.evaluate(()=>[terminal.cols,terminal.rows,terminal.buffer.active.viewportY]);
  await page.evaluate(()=>setVisibleHeight(240));
  assert.deepEqual(await page.evaluate(()=>[terminal.cols,terminal.rows,terminal.buffer.active.viewportY]),beforeClip);
  assert.equal(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top),0);
  await page.evaluate(()=>scrollLatest());
  assert.ok(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top<0));
  await page.evaluate(()=>setVisibleHeight(window.innerHeight));
  assert.equal(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top),0);
  // Opening the IME must reveal a bottom Agent prompt without waiting for a typed character.
  await feed(`\x1b[${await page.evaluate(()=>terminal.rows)};1Hagent> `, 'input-focus-prompt');
  const inputGrid = await page.evaluate(()=>[terminal.cols,terminal.rows]);
  const inputEvents = await page.evaluate(()=>events.filter(e=>['input','binaryInput','draftInput'].includes(e[0])).length);
  await page.evaluate(()=>setInputFocus(true)); // focus arrives before the keyboard height
  assert.equal(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top),0);
  for (const height of [400,320,240]) {
    await page.evaluate(height=>setVisibleHeight(height),height);
    assert.ok(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top<0));
    assert.deepEqual(await page.evaluate(()=>[terminal.cols,terminal.rows]),inputGrid);
    assert.ok(await page.evaluate(()=> {
      const screen=document.querySelector('.xterm-screen');
      return screen.getBoundingClientRect().top+(terminal.buffer.active.cursorY+1)*screen.clientHeight/terminal.rows<=visibleHeight+1;
    }), 'cursor must be above the keyboard throughout its animation');
  }
  await page.evaluate(()=>setVisibleHeight(window.innerHeight));
  assert.equal(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top),0);
  await page.evaluate(()=>setVisibleHeight(240)); // reopen while native focus is retained
  assert.ok(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top<0));
  await page.evaluate(()=>{setInputFocus(false);setVisibleHeight(window.innerHeight);setVisibleHeight(240);});
  assert.equal(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top),0);
  await page.evaluate(()=>setInputFocus(true)); // height arrives before focus
  assert.ok(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top<0));
  assert.equal(await page.evaluate(()=>events.filter(e=>['input','binaryInput','draftInput'].includes(e[0])).length),inputEvents,
    'focus and keyboard animation must not send text or Enter');
  await page.evaluate(()=>{setInputFocus(false);setVisibleHeight(window.innerHeight);});
  await feed('\x1b[?1049l'+('history line\r\n'.repeat(80)), 'input-focus-history');
  await page.evaluate(()=>terminal.scrollToLine(0));
  const historyViewport = await page.evaluate(()=>terminal.buffer.active.viewportY);
  await page.evaluate(()=>{setInputFocus(true);setVisibleHeight(240);});
  assert.equal(await page.evaluate(()=>terminal.buffer.active.viewportY),historyViewport);
  assert.equal(await page.evaluate(()=>document.querySelector('.xterm-screen').getBoundingClientRect().top),0);
  await page.evaluate(()=>{setInputFocus(false);setVisibleHeight(window.innerHeight);});
  await page.evaluate(() => { terminal.reset(); terminal.resize(12, 4); });
  await feed('中文👋 ABCDEFGHIJKLMN\r\nsecond line\r\nthird', 'copy-fixture');
  const copyEvents = await page.evaluate(() => events.filter(e=>['input','binaryInput'].includes(e[0])).length);
  const snapshot = await page.evaluate(() => terminalSnapshot());
  assert.equal(snapshot.text, '中文👋 ABCDEFGHIJKLMN\nsecond line\nthird');
  assert.equal(snapshot.clipped, false);
  await feed(' new output', 'copy-new-output');
  assert.ok(!snapshot.text.includes('new output'), 'snapshot stays immutable');
  await feed('\x1b[?1049h\x1b[Halternate only', 'copy-alternate');
  assert.equal((await page.evaluate(() => terminalSnapshot())).text, 'alternate only');
  assert.equal(await page.evaluate(() => events.filter(e=>['input','binaryInput'].includes(e[0])).length),copyEvents);
  await feed('\x1b[?1049l', 'copy-normal');
  await page.evaluate(() => terminal.resize(100,24));
  await feed(('X'.repeat(100)+'\r\n').repeat(2500), 'copy-bounded');
  const bounded = await page.evaluate(() => terminalSnapshot());
  assert.equal(bounded.clipped,true);
  assert.ok(bounded.text.length <= 200000);
  assert.ok(bounded.viewportOffset >= 0 && bounded.viewportOffset <= bounded.text.length);
  const beforeTheme=await page.evaluate(()=>({text:terminalSnapshot().text,cols:terminal.cols,rows:terminal.rows,viewport:terminal.buffer.active.viewportY,token:connectionToken,inputs:events.filter(e=>['input','binaryInput'].includes(e[0])).length}));
  await page.evaluate(()=>setTerminalAppearance(false));
  assert.equal(await page.evaluate(()=>terminal.options.theme.background),'#f7faf8');
  assert.equal(await page.evaluate(()=>terminal.options.theme.foreground),'#18251e');
  assert.equal(await page.evaluate(()=>getComputedStyle(document.body).backgroundColor),'rgb(247, 250, 248)');
  assert.equal(await page.evaluate(()=>terminal.options.minimumContrastRatio),4.5);
  await page.evaluate(()=>setTerminalAppearance(true));
  assert.equal(await page.evaluate(()=>terminal.options.theme.background),'#111916');
  assert.deepEqual(await page.evaluate(()=>({text:terminalSnapshot().text,cols:terminal.cols,rows:terminal.rows,viewport:terminal.buffer.active.viewportY,token:connectionToken,inputs:events.filter(e=>['input','binaryInput'].includes(e[0])).length})),beforeTheme);
  await page.evaluate(()=>setTerminalAppearance(true,{background:'#13141c',foreground:'#d5d9f8',cursor:'#7aa2f7',selectionBackground:'#334469'}));
  assert.equal(await page.evaluate(()=>terminal.options.theme.background),'#13141c');
  assert.deepEqual(await page.evaluate(()=>({text:terminalSnapshot().text,cols:terminal.cols,rows:terminal.rows,viewport:terminal.buffer.active.viewportY,token:connectionToken,inputs:events.filter(e=>['input','binaryInput'].includes(e[0])).length})),beforeTheme);
  // Mixed CJK punctuation must occupy the same grid as the width-cache samples.
  // A pure run of one ideograph does not expose contextual punctuation trimming.
  for (const width of [336, 393, 720]) {
    await page.setViewportSize({width,height:500});
    for (const size of [13,14,17,20]) {
      await page.evaluate(size=>{terminal.reset();setFont(size);},size);
      const cols=await page.evaluate(()=>terminal.cols);
      const chinese='中文终端，右侧文字。测试：完成！'.repeat(cols).slice(0,Math.floor((cols-2)/2))
        +'A'.repeat((cols-2)%2)+'末';
      await feed(chinese+'\r\n'+'W'.repeat(cols)+'\r\n\x1b[1m'+chinese+'\x1b[0m','edge-'+width+'-'+size);
      await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
      const geometry=await page.evaluate(()=>{
        const screen=document.querySelector('.xterm-screen').getBoundingClientRect();
        return {screen:screen.right, viewport:innerWidth,
          ends:[...document.querySelectorAll('.xterm-rows > div')].slice(0,3).map(row=>{
            const range=document.createRange();range.selectNodeContents(row);
            return range.getBoundingClientRect().right;
          })};
      });
      assert.ok(geometry.screen<=geometry.viewport && geometry.ends.every(end=>end<=geometry.screen+1),
        'clipped right edge '+JSON.stringify({width,size,...geometry}));
    }
  }
  // A touch on an OSC 8 label must not also click the Agent or summon the IME,
  // even with any-motion mouse tracking enabled behind the stable touch surface.
  await page.evaluate(()=>{setConnection('file-links');terminal.reset();setFont(14);});
  await feed('\x1b[?1003h\x1b[?1006h\x1b]8;;file:///home/u/docs/readme.md\x1b\\中文文档\x1b]8;;\x1b\\','link-labelled');
  await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));
  const point=await page.evaluate(()=>{const r=document.querySelector('.xterm-screen').getBoundingClientRect();return {x:r.x+4,y:r.y+8};});
  const inputBeforeLink=await page.evaluate(()=>events.filter(e=>['input','binaryInput','focusInput'].includes(e[0])).length);
  await touch('touchstart',point.x,point.y);await touch('touchend',point.x,point.y);
  assert.deepEqual(await page.evaluate(()=>events.filter(e=>e[0]==='openLink').at(-1)),['openLink','file-links','file:///home/u/docs/readme.md']);
  assert.equal(await page.evaluate(()=>events.filter(e=>['input','binaryInput','focusInput'].includes(e[0])).length),inputBeforeLink);
  await page.evaluate(()=>terminal.reset());
  await feed('docs/中文.md:12','link-visible');
  await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));
  await touch('touchstart',point.x,point.y);await touch('touchend',point.x,point.y);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='openLink').at(-1)[2]),'docs/中文.md:12');
  // An unrelated status repaint can begin between touchstart and touchend.
  const beforeRepaint=await page.evaluate(()=>events.filter(e=>e[0]==='openLink').length);
  await touch('touchstart',point.x,point.y);
  await page.evaluate(([x,y])=>{
    fileLinks.invalidate();
    const t=new Touch({identifier:1,target:screen,clientX:x,clientY:y});
    screen.dispatchEvent(new TouchEvent('touchend',{bubbles:true,cancelable:true,touches:[],changedTouches:[t]}));
  },[point.x,point.y]);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='openLink').length),beforeRepaint+1);
  await page.evaluate(()=>new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r))));
  const opened=await page.evaluate(()=>events.filter(e=>e[0]==='openLink').length);
  await touch('touchstart',point.x,point.y);
  await feed('\x1b[Hother.md','link-redrawn');
  await touch('touchend',point.x,point.y);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='openLink').length),opened,'redraw under finger must cancel link activation');
  await page.setViewportSize({width:280,height:500});
  await page.evaluate(()=>{terminal.reset();setFont(14);});
  async function assertLinkTap(output,expected,row,col=3) {
    await page.evaluate(()=>terminal.reset());
    await feed('\x1b[?1003h\x1b[?1006h'+output,'tap-'+expected+'-'+row);
    const tap=await page.evaluate(([row,col])=>{
      const r=screen.getBoundingClientRect();
      return {x:r.x+(col-.5)*r.width/terminal.cols,y:r.y+(row-.5)*r.height/terminal.rows};
    },[row,col]);
    const before=await page.evaluate(()=>events.length);
    await touch('touchstart',tap.x,tap.y);await touch('touchend',tap.x,tap.y);
    const emitted=await page.evaluate(n=>events.slice(n),before);
    assert.deepEqual(emitted.filter(e=>e[0]==='openLink').map(e=>e[2]),[expected],JSON.stringify({output,row,col,emitted}));
    assert.equal(emitted.filter(e=>['input','binaryInput','focusInput'].includes(e[0])).length,0,'link tap must not summon keyboard or click the Agent');
  }
  await assertLinkTap('  docs/design/code-review.md','docs/design/code-review.md',1,12);
  await assertLinkTap('  assets/image.png','assets/image.png',1,8);
  await assertLinkTap('  assets/diagram.svg','assets/diagram.svg',1,8);
  const cols=await page.evaluate(()=>terminal.cols);
  const longFile='docs/'+ '文'.repeat(cols)+'.md';
  await assertLinkTap('  '+longFile,longFile,2,8);
  const urlFirst='  https://a.b.'.padEnd(cols-2,'c');
  const urlRest='d.example/path?q=1';
  for(const row of [1,2]) await assertLinkTap(urlFirst+'\r\n  '+urlRest,urlFirst.trimStart()+urlRest,row,8);
  const pathFirst='  docs/'.padEnd(cols-2,'x');
  const pathRest='/design/code-review.md';
  for(const row of [1,2]) await assertLinkTap(pathFirst+'\r\n  '+pathRest,pathFirst.trimStart()+pathRest,row,8);
  await page.setViewportSize({width:460,height:500});
  await page.waitForFunction(() => terminal.cols===fit.proposeDimensions().cols);
  const report='2nd/tackle-1/batch/reports/index.html';
  await assertLinkTap('('+report+')',report,1,10);
  const reportOutput='batch)，可以查看处理报告 (2nd/tackle-1/\r\nbatch/reports/index.html)。';
  await assertLinkTap(reportOutput,report,1,30);
  await assertLinkTap(reportOutput,report,2,8);
  await page.setViewportSize({width:412,height:500});
  await page.evaluate(()=>{
    setConnection('fixed');
    setFixedGeometry(120,40);
    receiveSnapshot(btoa('A'.repeat(120)+'\x1b[6n'),'snap','fixed');
  });
  await page.waitForFunction(()=>events.some(e=>e[0]==='ack' && e[1]==='snap'));
  assert.equal(await page.evaluate(()=>events.some(e=>e[0]==='input' && e[1]==='fixed')),false);
  await page.waitForFunction(() => getComputedStyle(screen).visibility === 'visible');
  for (const [x, to] of [[375,110],[375,20],[20,375],[20,375]]) {
    await touch('touchstart',x,120); await touch('touchmove',to,120); await touch('touchend',to,120);
    assert.deepEqual(await page.evaluate(()=>[terminal.cols,terminal.rows,
      ...[10,210,400].map(pos=>!!document.elementFromPoint(pos,120)?.closest('#terminal'))]),[120,40,true,true,true]);
    if (to===110) assert.equal(await page.evaluate(()=>screen.getBoundingClientRect().left),-265);
    if (to===20) await assertLinkTap(' '.repeat(103)+'right.md','right.md',1,107);
  }
  assert.equal(await page.evaluate(()=>screen.getBoundingClientRect().left),0);
  await page.evaluate(()=>{setViewOnly(true);setFixedGeometry(120,40,true);});
  assert.equal(await page.evaluate(()=>screen.getBoundingClientRect().right<=window.innerWidth+1),true);
  await assertLinkTap(' '.repeat(99)+'docs/image.png','docs/image.png',1,105);
  await assertLinkTap(' '.repeat(100)+'\x1b]8;;file:///tmp/icon.svg\x1b\\icon\x1b]8;;\x1b\\','file:///tmp/icon.svg',1,102);
  await page.setViewportSize({width:320,height:480});
  await page.waitForFunction(()=>screen.getBoundingClientRect().right<=321);
  await assertLinkTap(' '.repeat(98)+'docs/说明.md','docs/说明.md',1,102);
  await page.evaluate(()=>setViewOnly(false));
  const scaledMouse=await page.evaluate(()=>{
    const rect=screen.getBoundingClientRect();
    return [rect.width*99.5/terminal.cols,rect.height*4.5/terminal.rows];
  });
  await touch('touchstart',...scaledMouse);await touch('touchend',...scaledMouse);
  assert.equal(await page.evaluate(()=>events.filter(e=>e[0]==='input').at(-1)[2]),'\x1b[<0;100;5m');
  await page.evaluate(()=>setFixedGeometry(0,0));
  await page.waitForFunction(()=>terminal.cols===fit.proposeDimensions().cols && gridScale===1);
  assert.deepEqual(errors, []);
  console.log('PASS: bundled xterm page, native bridge callbacks, UTF-8, paste preview protocol, stale/offline tokens, bracketed paste, resize, touch wheel/click and binary mouse protocols');
} finally {
  await browser?.close();
  await new Promise(resolve => server.close(resolve));
}
