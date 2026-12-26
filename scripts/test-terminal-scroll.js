/**
 * Self-check for the script that lets a finger scroll a terminal's scrollback.
 *
 *   node scripts/test-terminal-scroll.js
 *
 * The script is JavaScript inside the Kotlin raw string of
 * `MainActivity.injectTerminalScroll()`, so nothing compiles it and the Kotlin suite
 * can only match its text. What it has to get right is a decision made while the
 * finger moves: which touches it takes, how far a finger goes before the touch stops
 * being a tap, which way the buffer moves, and how much of the movement it sends. All
 * of that stays textually present while being wrong, which is what this file exists
 * to refuse.
 *
 * It extracts the real script, runs it under `vm` against a stub window and a stub
 * terminal, and drives the listeners it installs with fake touches.
 *
 * The page model is deliberately small: `.xterm` holding a `.xterm-viewport` and a
 * `.xterm-helper-textarea`, elements answering `closest()` for exactly those two
 * selectors and throwing on anything else, so a script that starts asking the page
 * for a third thing fails here rather than quietly matching nothing.
 *
 * What a stub cannot say is what the real xterm does with a wheel event. That is
 * xterm's own behaviour, and the reason this script sends `wheel` at all rather than
 * touching a scroll offset: the scrollback, the viewport's height and the anchoring
 * to the live output are xterm's, and this only has to speak to them.
 */
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const PAGE_SCRIPTS = path.join(
    __dirname, '..', 'android/app/src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt',
);

/** The text the WebView is given: the raw string in the injection, with trimIndent applied. */
function extractScript() {
    const lines = fs.readFileSync(PAGE_SCRIPTS, 'utf8').split('\n');
    const fn = lines.findIndex((l) => l.includes('internal fun MainActivity.injectTerminalScroll()'));
    assert.notEqual(
        fn, -1,
        'injectTerminalScroll() is gone from MainActivityPageScripts.kt, so this check has nothing ' +
        'to run. If the script moved, point this at its new home rather than deleting the check.',
    );
    const open = lines.findIndex((l, i) => i > fn && l.trim() === '"""');
    const close = lines.findIndex((l, i) => i > open && l.trim().startsWith('"""'));
    assert.ok(
        open !== -1 && close !== -1 && close > open + 1,
        'could not find the raw string in injectTerminalScroll(); its shape changed',
    );
    const body = lines.slice(open + 1, close);
    const indent = Math.min(...body.filter((l) => l.trim()).map((l) => l.length - l.trimStart().length));
    const script = body.map((l) => l.slice(indent)).join('\n').trim();
    assert.ok(
        script.includes("addEventListener('touchmove'"),
        'the extracted text installs no touchmove listener, so the wrong block was extracted',
    );
    return script;
}

const SCRIPT = extractScript();

/** One element of the stub page. `closest` answers the two selectors the script may use. */
function element(name, parent) {
    const node = {
        name,
        parent: parent || null,
        dispatched: [],
        closest(selector) {
            if (selector !== '.xterm' && selector !== '.xterm-helper-textarea') {
                throw new Error(`${name}.closest(${selector}) is not a selector the model knows`);
            }
            for (let node2 = node; node2; node2 = node2.parent) {
                if (selector === '.xterm' && node2.name === 'xterm') return node2;
                if (selector === '.xterm-helper-textarea' && node2.name === 'textarea') return node2;
            }
            return null;
        },
        querySelector(selector) {
            if (selector !== '.xterm-viewport') {
                throw new Error(`${name}.querySelector(${selector}) is not a selector the model knows`);
            }
            return node.viewport || null;
        },
        dispatchEvent(event) {
            node.dispatched.push(event);
            return true;
        },
    };
    return node;
}

/** A page: one terminal, one editor-like element outside it, and the listeners the script installs. */
function page() {
    const root = element('root');
    const xterm = element('xterm', root);
    const viewport = element('viewport', xterm);
    const textarea = element('textarea', xterm);
    xterm.viewport = viewport;
    const outside = element('outside', root);

    const listeners = new Map();
    const window = {
        addEventListener(type, handler, options) {
            if (!listeners.has(type)) listeners.set(type, []);
            listeners.get(type).push({ handler, options });
        },
    };
    // The page is the global object: the script says `window.addEventListener`, and a
    // sandbox whose globals are the page's own properties has to say so.
    window.window = window;

    class WheelEvent {
        constructor(type, init) {
            this.type = type;
            Object.assign(this, init);
        }
    }
    window.WheelEvent = WheelEvent;

    vm.createContext(window);
    vm.runInContext(SCRIPT, window, { filename: 'injectTerminalScroll' });

    function fire(type, event) {
        for (const { handler } of listeners.get(type) || []) handler(event);
    }

    /** A touch on `target`, as the workbench would dispatch it, with a default that can be refused. */
    function touch(target, id, clientY, clientX) {
        return { identifier: id, clientY, clientX, target };
    }

    return {
        xterm, viewport, textarea, outside, listeners, fire, touch,
        start(touches, target) {
            const cancelled = { value: false };
            fire('touchstart', {
                touches,
                changedTouches: touches,
                target,
                cancelable: true,
                preventDefault() { cancelled.value = true; },
            });
            return cancelled;
        },
        move(touches, target) {
            const cancelled = { value: false };
            fire('touchmove', {
                touches,
                changedTouches: touches,
                target,
                cancelable: true,
                preventDefault() { cancelled.value = true; },
            });
            return cancelled;
        },
        end(touches, target) {
            fire('touchend', { touches, changedTouches: [], target, cancelable: true, preventDefault() {} });
        },
    };
}

/** Every wheel event the script sent, in order. */
function wheels(nodes) {
    return nodes.flatMap((n) => n.dispatched.filter((e) => e.type === 'wheel'));
}

// A tap on the terminal is a tap: no wheel, nothing claimed, the default untouched.
{
    const p = page();
    const finger = p.touch(p.viewport, 1, 500, 100);
    p.start([finger], p.viewport);
    const moved = p.move([p.touch(p.viewport, 1, 495, 100)], p.viewport);
    assert.equal(wheels([p.viewport]).length, 0, 'a touch under the start travel sent a wheel event');
    assert.equal(moved.value, false, 'a touch under the start travel claimed the default');
}

// A downward drag moves toward older lines: negative deltaY, and only after the travel.
{
    const p = page();
    p.start([p.touch(p.viewport, 1, 500, 100)], p.viewport);
    p.move([p.touch(p.viewport, 1, 504, 100)], p.viewport);
    assert.equal(wheels([p.viewport]).length, 0, 'the first movement sent a wheel event before the travel');
    const claimed = p.move([p.touch(p.viewport, 1, 540, 100)], p.viewport);
    const sent = wheels([p.viewport]);
    assert.equal(sent.length, 1, 'the drag sent no wheel event once it was claimed');
    assert.equal(sent[0].deltaY, -40, 'the finger moved down but the buffer did not move toward older lines');
    assert.equal(sent[0].bubbles, true, 'the wheel event cannot reach a listener above the viewport');
    assert.equal(claimed.value, true, 'the claimed drag let the page have the touch');
}

// An upward drag moves toward newer lines, and each event carries only the movement since the last.
{
    const p = page();
    p.start([p.touch(p.viewport, 1, 500, 100)], p.viewport);
    p.move([p.touch(p.viewport, 1, 470, 100)], p.viewport);
    p.move([p.touch(p.viewport, 1, 450, 100)], p.viewport);
    const sent = wheels([p.viewport]);
    assert.equal(sent.length, 2, 'the drag did not send one wheel event per movement');
    assert.ok(sent[0].deltaY > 0, 'the finger moved up but the buffer did not move toward newer lines');
    assert.equal(sent[0].deltaY, 30, 'the first movement did not carry the travel since the start');
    assert.equal(sent[1].deltaY, 20, 'the second movement carried the whole drag instead of its own part');
}

// A drag from the helper textarea is a selection, not a scroll.
{
    const p = page();
    p.start([p.touch(p.textarea, 1, 500, 100)], p.textarea);
    p.move([p.touch(p.textarea, 1, 400, 100)], p.textarea);
    assert.equal(wheels([p.viewport]).length, 0, 'a drag from the terminal textarea scrolled the buffer');
}

// A drag that begins outside the terminal is the workbench's.
{
    const p = page();
    p.start([p.touch(p.outside, 1, 500, 100)], p.outside);
    p.move([p.touch(p.outside, 1, 400, 100)], p.outside);
    assert.equal(wheels([p.viewport, p.outside]).length, 0, 'a drag outside the terminal sent a wheel event');
}

// A second finger ends the scroll instead of adding to it.
{
    const p = page();
    p.start([p.touch(p.viewport, 1, 500, 100)], p.viewport);
    p.move([p.touch(p.viewport, 1, 470, 100)], p.viewport);
    const before = wheels([p.viewport]).length;
    p.move([p.touch(p.viewport, 1, 460, 100), p.touch(p.viewport, 2, 400, 60)], p.viewport);
    assert.equal(
        wheels([p.viewport]).length, before,
        'a drag with two fingers still moved the buffer, so the workbench\'s own gesture would fight it',
    );
}

// Lifting the finger ends the drag: a later movement from a stale identifier sends nothing.
{
    const p = page();
    p.start([p.touch(p.viewport, 1, 500, 100)], p.viewport);
    p.move([p.touch(p.viewport, 1, 470, 100)], p.viewport);
    const before = wheels([p.viewport]).length;
    p.end([], p.viewport);
    p.move([p.touch(p.viewport, 1, 300, 100)], p.viewport);
    assert.equal(wheels([p.viewport]).length, before, 'the drag survived the finger being lifted');
}

// One terminal in a split has its own viewport: the drag goes to the one it started on.
{
    const p = page();
    const other = element('xterm', p.xterm.parent);
    const otherViewport = element('viewport', other);
    other.viewport = otherViewport;
    p.start([p.touch(otherViewport, 1, 500, 100)], otherViewport);
    p.move([p.touch(otherViewport, 1, 470, 100)], otherViewport);
    assert.equal(wheels([otherViewport]).length, 1, 'the drag did not reach the viewport it started on');
    assert.equal(wheels([p.viewport]).length, 0, 'the drag reached another terminal\'s viewport');
}

// Installed twice, it listens once: setupWebView runs again for a view rebuilt after a
// renderer crash, and two listeners would send every movement twice.
{
    const p = page();
    p.start([p.touch(p.viewport, 1, 500, 100)], p.viewport);
    p.move([p.touch(p.viewport, 1, 470, 100)], p.viewport);
    const count = (p.listeners.get('touchmove') || []).length;
    assert.equal(count, 1, `the script installed ${count} touchmove listeners in one page`);
}

console.log('ok: terminal scroll');
