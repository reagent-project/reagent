// Real, trusted input against Reagent's controlled input workaround
// (src/reagent/impl/input.cljs). The page is test/reagenttest/e2e/inputs.cljs:
// each scenario is an <input data-testid=ID> plus <pre data-testid=ID-state>
// showing the value in the ratom.
//
// The sync-state cases (#609, #595, sync IME and fast typing) all failed
// before #630 (5baa4cf), which runs Reagent's render queue inside
// react-dom/flushSync. Before that, with a createRoot root, forceUpdate from
// the requestAnimationFrame render queue was only scheduled by React, so the
// after-render callback queued by input-handle-change ran before the
// re-render, saw a stale rendered value and wrote it into node.value; the
// later commit then wrote the new value again. For email/number (no Selection
// API) each write moves the caret to the end, and keys typed in between were
// overwritten.
// https://github.com/reagent-project/reagent/pull/630
//
// Async on-change (state updated on a later tick, like re-frame dispatch)
// leaves the rendered value behind the DOM. Reagent ignores renders of values
// that on-change already reported, and doesn't restore the rendered value
// when on-change keeps the state unchanged (#676).
const { test, expect } = require('@playwright/test');

test.beforeEach(async ({ page }) => {
  await page.goto('/');
  await expect(page.getByTestId('text-sync')).toBeVisible();
});

// Exact comparison: toHaveText would normalize whitespace.
const stateText = (page, id) =>
  page.getByTestId(`${id}-state`).evaluate((el) => el.textContent);

async function expectValue(page, id, value, options) {
  await expect(page.getByTestId(id)).toHaveValue(value, options);
  await expect.poll(() => stateText(page, id), options).toBe(value);
}

// #609: typing in the middle of the text must not move the caret to the end.
// email and number inputs have no Selection API, so Reagent can't restore the
// caret there; it must avoid touching node.value instead.
// Fixed by #630 for sync state (see top of file).
// https://github.com/reagent-project/reagent/issues/609
test.describe('caret position when typing mid-text (#609)', () => {
  const cases = [
    { id: 'text-sync', initial: 'abcdef', left: 3, insert: 'XY', expected: 'abcXYdef', caret: 5 },
    { id: 'textarea-sync', initial: 'abcdef', left: 3, insert: 'XY', expected: 'abcXYdef', caret: 5 },
    { id: 'textarea-upper-sync', initial: 'abcdef', left: 3, insert: 'xy', expected: 'ABCXYDEF', caret: 5 },
    { id: 'email-sync', initial: 'user@example.com', left: 4, insert: '-x', expected: 'user@example-x.com' },
    { id: 'number-sync', initial: '12345', left: 2, insert: '9', expected: '123945' },
    // on-change upper-cases, so Reagent writes node.value and must restore the caret.
    { id: 'upper-sync', initial: 'abcdef', left: 3, insert: 'xy', expected: 'ABCXYDEF', caret: 5 },
  ];
  for (const c of cases) {
    test(c.id, async ({ page }) => {
      const input = page.getByTestId(c.id);
      await input.click();
      await page.keyboard.type(c.initial);
      for (let i = 0; i < c.left; i++) await page.keyboard.press('ArrowLeft');
      await page.keyboard.type(c.insert);
      await expectValue(page, c.id, c.expected);
      if (c.caret !== undefined) {
        expect(await input.evaluate((el) => [el.selectionStart, el.selectionEnd]))
          .toEqual([c.caret, c.caret]);
      }
    });
  }
});

// #587: IME composition (Korean) must not double jamo or lose the
// composed text. Uses CDP Input.imeSetComposition + Input.insertText, with a
// short pause after each step (without pauses the async case is racy and
// sometimes passes).
// https://github.com/reagent-project/reagent/issues/587
test.describe('IME composition (#587)', () => {
  // "리에이전트", the example from the issue, as a 2-set Korean IME sends it:
  // the next consonant first joins the current syllable as a final (리 -> 링)
  // and moves to the next syllable when a vowel follows (링 -> 리 + 에), at
  // which point the previous syllable is committed.
  const syllables = [
    { compose: ['ㄹ', '리', '링'], commit: '리' },
    { compose: ['에', '엥'], commit: '에' },
    { compose: ['이', '잊'], commit: '이' },
    { compose: ['저', '전'], commit: '전' },
    { compose: ['ㅌ', '트'], commit: '트' },
  ];
  const word = syllables.map((s) => s.commit).join('');

  // Chinese pinyin IME: the composition shows the latin letters, then the
  // chosen characters are committed.
  const pinyin = [
    { compose: ['n', 'ni', 'ni h', 'ni ha', 'ni hao'], commit: '你好' },
    { compose: ['s', 'sh', 'shi', 'shi j', 'shi ji', 'shi jie'], commit: '世界' },
  ];
  const chineseWord = pinyin.map((s) => s.commit).join('');

  async function compose(page, id, steps) {
    const cdp = await page.context().newCDPSession(page);
    await page.getByTestId(id).focus();
    for (const { compose, commit } of steps) {
      for (const text of compose) {
        await cdp.send('Input.imeSetComposition', {
          text, selectionStart: text.length, selectionEnd: text.length,
        });
        await page.waitForTimeout(20);
      }
      await cdp.send('Input.insertText', { text: commit });
      await page.waitForTimeout(20);
    }
  }

  // Before #676 was fixed, renders with lagging state wrote node.value during
  // composition, e.g. "ㄹ리리에에이이ㅈ전전ㅌ트" and
  // "ni hao你好shshishi jishi jie世界".
  for (const id of ['ime-sync', 'textarea-sync', 'ime-async']) {
    test(`Korean, ${id}`, async ({ page }) => {
      await compose(page, id, syllables);
      await expectValue(page, id, word);
    });
    test(`Chinese pinyin, ${id}`, async ({ page }) => {
      await compose(page, id, pinyin);
      await expectValue(page, id, chineseWord);
    });
  }

  // on-change that transforms the value skips the transform while composing
  // (e.isComposing): the next key after the composition is transformed.
  for (const id of ['upper-ime-sync', 'upper-ime-transform-change-async']) {
    test(`Chinese pinyin, transform skipped while composing, ${id}`, async ({ page }) => {
      await compose(page, id, pinyin);
      await page.keyboard.type('a');
      await expectValue(page, id, chineseWord + 'A');
    });
  }

  // KNOWN ISSUE: transforming the composition text (upper-casing pinyin
  // letters) breaks the composition, e.g. "NNINI HNI HANI HAO你好...".
  test.fail('Chinese pinyin, transform while composing, upper-sync', async ({ page }) => {
    await compose(page, 'upper-sync', pinyin);
    await expectValue(page, 'upper-sync', chineseWord);
  });
});

// #595: when the text overflows a narrow input, the caret (end of text) must
// stay scrolled into view. Fails before #630 (see top of file).
// Checked after every key: native typing keeps scrollLeft within 1px of the
// maximum. Letters only, since keys that on-change doesn't change (e.g.
// digits when upper-casing) let the browser scroll back into place.
// https://github.com/reagent-project/reagent/issues/595
test.describe('caret visible at the end of a full input (#595)', () => {
  async function scrollGaps(page, id, transform, rtl = false) {
    const input = page.getByTestId(id);
    await input.click();
    const text = 'abcdefghijklmnopqrstuvwxyz';
    const gaps = [];
    for (let i = 0; i < text.length; i++) {
      await page.keyboard.press(text[i]);
      await expect(input).toHaveValue(transform(text.slice(0, i + 1)));
      const m = await input.evaluate((el, rtl) => new Promise((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(() => resolve({
          // In right-to-left text the end is on the left: scrollLeft goes
          // from 0 down to -(scrollWidth - clientWidth).
          gap: el.scrollWidth - el.clientWidth - (rtl ? -el.scrollLeft : el.scrollLeft),
          overflow: el.scrollWidth > el.clientWidth,
          caret: el.selectionStart,
        }))),
      ), rtl);
      expect(m.caret).toBe(i + 1);
      if (m.overflow) gaps.push(m.gap);
    }
    expect(gaps.length).toBeGreaterThan(5);
    return gaps;
  }

  test('narrow-sync', async ({ page }) => {
    const gaps = await scrollGaps(page, 'narrow-sync', (s) => s);
    expect(gaps.filter((g) => g > 1)).toEqual([]);
  });

  // Reagent writes the upper-cased (wider) value and sets the selection.
  // Chrome then scrolls only until the caret position itself is inside the
  // input, cutting off the caret and the last character by 2-10px, so Reagent
  // scrolls to the end itself when the cursor is at the end.
  test('narrow-upper-sync', async ({ page }) => {
    const gaps = await scrollGaps(page, 'narrow-upper-sync', (s) => s.toUpperCase());
    expect(gaps.filter((g) => g > 1)).toEqual([]);
  });

  test('narrow-upper-rtl-sync', async ({ page }) => {
    const gaps = await scrollGaps(page, 'narrow-upper-rtl-sync', (s) => s.toUpperCase(), true);
    expect(gaps.filter((g) => g > 1)).toEqual([]);
  });
});

// #676: on-change that updates state on a later tick (like re-frame dispatch).
// A render with lagging state overwrites newer typed text, so keys get lost.
// https://github.com/reagent-project/reagent/issues/676
test.describe('fast typing (#676)', () => {
  const text = 'The quick brown fox jumps over the lazy d';

  test('sync state', async ({ page }) => {
    await page.getByTestId('text-sync').click();
    await page.keyboard.type(text, { delay: 10 });
    await page.waitForTimeout(400);
    await expectValue(page, 'text-sync', text);
  });

  // Before the fix, about every other key was lost
  // (e.g. "T uc bow xmsovrh lzd").
  test('async state', async ({ page }) => {
    await page.getByTestId('text-async').click();
    await page.keyboard.type(text, { delay: 10 });
    await expectValue(page, 'text-async', text);
  });
});

// #676 (comment): the input re-renders while the state lags behind the typed
// text, e.g. its parent re-renders when a background request finishes. The
// render carries the previously rendered value, which on-change reported
// before, so Reagent must not write it back.
// https://github.com/reagent-project/reagent/issues/676#issuecomment-6928985191
test.describe('re-render with lagging state (#676)', () => {
  const text = 'PPARG, HFE, GSTP1, CYP2D6';
  for (const id of ['text-async-rerender', 'textarea-async-rerender']) {
    test(id, async ({ page }) => {
      await page.getByTestId(id).click();
      await page.keyboard.type(text, { delay: 10 });
      await expectValue(page, id, text);
    });
  }
});

// #676 (comment): the state lags by more than a setTimeout and a frame (e.g.
// a busy re-frame queue). A check for a rejected change, which restored the
// rendered value after a render (2.0.x; later also after a setTimeout), wrote
// the lagging value back.
// https://github.com/reagent-project/reagent/issues/676#issuecomment-6951981693
test.describe('slow async state (#676)', () => {
  const text = 'PPARG, HFE, GSTP1, CYP2D6';
  for (const id of ['text-async-slow', 'textarea-async-slow']) {
    test(id, async ({ page }) => {
      await page.getByTestId(id).click();
      await page.keyboard.type(text, { delay: 10 });
      await expectValue(page, id, text);
    });
  }
});

// on-change rejects digits with r/reject-change!, or by putting the current
// value back into the input. (Keeping the state unchanged leaves the typed
// text, see below.)
test.describe('rejected change', () => {
  for (const id of ['reject-change-sync', 'reject-change-async']) {
    test(`r/reject-change!, ${id}`, async ({ page }) => {
      await page.getByTestId(id).click();
      await page.keyboard.type('ab1c2d', { delay: 10 });
      await expectValue(page, id, 'abcd');
    });

    test(`caret mid-text after a rejected key, ${id}`, async ({ page }) => {
      const input = page.getByTestId(id);
      await input.click();
      await page.keyboard.type('abcdef');
      for (let i = 0; i < 3; i++) await page.keyboard.press('ArrowLeft');
      await page.keyboard.type('x1y', { delay: 50 });
      await expectValue(page, id, 'abcxydef');
      expect(await input.evaluate((el) => [el.selectionStart, el.selectionEnd])).toEqual([5, 5]);
    });
  }

  test('on-change restores the value, reject-restore-sync', async ({ page }) => {
    await page.getByTestId('reject-restore-sync').click();
    await page.keyboard.type('ab1c2d', { delay: 10 });
    await expectValue(page, 'reject-restore-sync', 'abcd');
  });

  test('caret mid-text after a restored value, reject-restore-sync', async ({ page }) => {
    const input = page.getByTestId('reject-restore-sync');
    await input.click();
    await page.keyboard.type('abcdef');
    for (let i = 0; i < 3; i++) await page.keyboard.press('ArrowLeft');
    await page.keyboard.type('x1y', { delay: 50 });
    await expectValue(page, 'reject-restore-sync', 'abcxydef');
    expect(await input.evaluate((el) => [el.selectionStart, el.selectionEnd])).toEqual([5, 5]);
  });
});

// on-change keeps the state unchanged: the typed text stays in the input
// (listed as known issues in doc/ControlledInputs.md), as Reagent can't tell
// it apart from state that is updated later (#676). Checks the input and the
// state separately, after a pause, so a delayed write of the state into the
// input would fail the test.
test.describe('state unchanged by on-change (#676)', () => {
  async function expectStays(page, id, value, state) {
    await expect.poll(() => stateText(page, id)).toBe(state);
    await page.waitForTimeout(100);
    await expect(page.getByTestId(id)).toHaveValue(value);
    expect(await stateText(page, id)).toBe(state);
  }

  // on-change rejects values with digits. Every value after the first digit
  // has a digit too, so the state stays "ab".
  for (const id of ['reject-sync', 'reject-async']) {
    test(`rejected key stays in the input, ${id}`, async ({ page }) => {
      await page.getByTestId(id).click();
      await page.keyboard.type('ab1c2d', { delay: 10 });
      await expectStays(page, id, 'ab1c2d', 'ab');
    });
  }

  // on-change drops zeros: the value without the typed 0 is the current
  // state, so nothing is rendered and the 0 stays.
  test('typed 0 stays, number-nozero-sync', async ({ page }) => {
    await page.getByTestId('number-nozero-sync').click();
    await page.keyboard.type('12345', { delay: 10 });
    for (let i = 0; i < 2; i++) await page.keyboard.press('ArrowLeft');
    await page.keyboard.type('0');
    await expectStays(page, 'number-nozero-sync', '123045', '12345');
  });
});

// Async on-change that transforms the value: the caret is still restored.
test('async upper-case, caret mid-text', async ({ page }) => {
  const input = page.getByTestId('upper-async');
  await input.click();
  await page.keyboard.type('abcdef', { delay: 50 });
  for (let i = 0; i < 3; i++) await page.keyboard.press('ArrowLeft');
  await page.keyboard.type('xy', { delay: 50 });
  await expectValue(page, 'upper-async', 'ABCXYDEF');
  expect(await input.evaluate((el) => [el.selectionStart, el.selectionEnd])).toEqual([5, 5]);
});

// Async upper-case with r/transform-change!: the transformed value is written
// during on-change and counts as reported, so its lagging renders aren't
// written over keys typed since (compare the upper-async known issue below).
test.describe('r/transform-change!, upper-transform-change-async', () => {
  const id = 'upper-transform-change-async';

  test('fast typing', async ({ page }) => {
    const text = 'The quick brown fox jumps over the lazy d';
    await page.getByTestId(id).click();
    await page.keyboard.type(text, { delay: 10 });
    await expectValue(page, id, text.toUpperCase());
  });

  test('caret mid-text', async ({ page }) => {
    const input = page.getByTestId(id);
    await input.click();
    await page.keyboard.type('abcdef', { delay: 50 });
    for (let i = 0; i < 3; i++) await page.keyboard.press('ArrowLeft');
    await page.keyboard.type('xy', { delay: 50 });
    await expectValue(page, id, 'ABCXYDEF');
    expect(await input.evaluate((el) => [el.selectionStart, el.selectionEnd])).toEqual([5, 5]);
  });
});

// Known issues, listed in doc/ControlledInputs.md. The fast typing ones are
// races, so a run can happen to produce the right value, which test.fail()
// reports as a failure; retries cover that.
test.describe('known issues', () => {
  test.describe.configure({ retries: 2 });

  // email and number inputs have no Selection API: when on-change changes the
  // value, Reagent writes it and the caret moves to the end, so the next key
  // goes to the end.
  const transformCases = [
    // on-change lower-cases: the typed "Q" is written back as "q".
    { id: 'email-lower-sync', initial: 'user@example.com', left: 4, insert: 'QR', expected: 'user@exampleqr.com' },
  ];
  for (const c of transformCases) {
    test(`caret mid-text when on-change changes the value, ${c.id}`, async ({ page }) => {
      test.fail(true, 'email/number inputs have no Selection API (#609)');
      await page.getByTestId(c.id).click();
      await page.keyboard.type(c.initial, { delay: 50 });
      for (let i = 0; i < c.left; i++) await page.keyboard.press('ArrowLeft');
      await page.keyboard.type(c.insert, { delay: 50 });
      await expectValue(page, c.id, c.expected, { timeout: 1000 });
    });
  }

  // Async on-change that transforms the value: a lagging transformed value
  // can't be told apart from a new value set by the app, so it is written.
  test('fast typing with async upper-case', async ({ page }) => {
    test.fail(true, 'transformed values from async on-change are written');
    const text = 'The quick brown fox jumps over the lazy d';
    await page.getByTestId('upper-async').click();
    await page.keyboard.type(text, { delay: 10 });
    await expectValue(page, 'upper-async', text.toUpperCase(), { timeout: 1000 });
  });
});

// Inputs rendered by a JS component (e.g. a component library): Reagent only
// sees the component, so its controlled input workaround isn't applied, and
// React's own controlled input moves the caret to the end after each key even
// with synchronous state. The same input also loses keys when typing fast and
// doubles IME letters ("ㄹ리링리에엥에이잊이저전전ㅌ트트" for 리에이전트,
// exactly the #587 report). Passing Reagent's :input to the component (like
// Material UI's inputComponent option) applies the workaround again.
test.describe('input rendered by a JS component', () => {
  async function typeMidText(page, id) {
    await page.getByTestId(id).click();
    await page.keyboard.type('abcdef', { delay: 100 });
    for (let i = 0; i < 3; i++) await page.keyboard.press('ArrowLeft');
    await page.keyboard.type('xy', { delay: 100 });
  }

  test('js-reagent-text-sync', async ({ page }) => {
    await typeMidText(page, 'js-reagent-text-sync');
    await expectValue(page, 'js-reagent-text-sync', 'abcxydef');
  });

  // Known issue: "abcxdefy".
  test('js-text-sync', async ({ page }) => {
    test.fail(true, 'no controlled input workaround for inputs inside JS components');
    await typeMidText(page, 'js-text-sync');
    await expectValue(page, 'js-text-sync', 'abcxydef', { timeout: 1000 });
  });
});

// Settled hook: the page with ?settled calls reagent.re-frame/install!,
// which installs a settled function with r/set-input-settled-fn!. Changes rejected by keeping the
// state unchanged are reverted once Reagent's queues and re-frame's event
// queue are idle; keys the app accepts are never written over.
test.describe('settled hook', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/?settled');
    await expect(page.getByTestId('rf-reject')).toBeVisible();
  });

  // Milliseconds from the input event of a typed digit until the input shows
  // no digit again, for n digits typed at the end with pauses in between.
  async function revertDelays(page, id, n) {
    const input = page.getByTestId(id);
    await input.click();
    await page.keyboard.type('ab', { delay: 50 });
    const delays = [];
    for (let i = 0; i < n; i++) {
      await page.waitForTimeout(100);
      await input.evaluate((el) => {
        window.revertDelay = new Promise((resolve) => {
          let t0 = null;
          el.addEventListener('input', () => { t0 = performance.now(); }, { once: true, capture: true });
          // Poll on every task, finer than setTimeout's clamping.
          const ch = new MessageChannel();
          ch.port1.onmessage = () => {
            if (t0 !== null && !/\d/.test(el.value)) resolve(performance.now() - t0);
            else ch.port2.postMessage(null);
          };
          ch.port2.postMessage(null);
        });
      });
      await page.keyboard.press(String(i % 10));
      delays.push(await page.evaluate(() => window.revertDelay));
    }
    return delays;
  }

  function report(id, delays) {
    const sorted = [...delays].sort((a, b) => a - b);
    const f = (x) => x.toFixed(1);
    const summary = `${id}: revert delay ms min ${f(sorted[0])}, median ${f(sorted[Math.floor(sorted.length / 2)])}, max ${f(sorted[sorted.length - 1])} (n=${sorted.length})`;
    console.log(summary);
    test.info().annotations.push({ type: 'revert delay', description: summary });
  }

  for (const id of ['reject-sync', 'rf-reject', 'rf-reject-busy']) {
    test(`rejected key is reverted, ${id}`, async ({ page }) => {
      await page.getByTestId(id).click();
      await page.keyboard.type('ab1c2d', { delay: 100 });
      await expectValue(page, id, 'abcd');
    });

    test(`caret mid-text after a reverted key, ${id}`, async ({ page }) => {
      const input = page.getByTestId(id);
      await input.click();
      await page.keyboard.type('abcdef', { delay: 50 });
      for (let i = 0; i < 3; i++) await page.keyboard.press('ArrowLeft');
      await page.keyboard.type('x1y', { delay: 100 });
      await expectValue(page, id, 'abcxydef');
      expect(await input.evaluate((el) => [el.selectionStart, el.selectionEnd])).toEqual([5, 5]);
    });

    test(`revert delay, ${id}`, async ({ page }) => {
      const delays = await revertDelays(page, id, 20);
      report(id, delays);
      await expectValue(page, id, 'ab');
    });
  }

  // Typing fast: keys typed after a rejected one, before the revert, are
  // part of a text the handler rejects as a whole. The input ends up at the
  // state, without digits; nothing the state accepted is lost.
  for (const id of ['rf-reject', 'rf-reject-busy']) {
    test(`fast typing with rejected keys ends at the state, ${id}`, async ({ page }) => {
      const input = page.getByTestId(id);
      await input.click();
      await page.keyboard.type('abc1defg2hijk', { delay: 10 });
      await page.waitForTimeout(500);
      const value = await input.inputValue();
      expect(value).toBe(await stateText(page, id));
      expect(value).not.toMatch(/\d/);
      expect(value.startsWith('abc')).toBe(true);
    });
  }

  // Busy re-frame queue: the hook holds the revert until the queue is idle,
  // so lagging renders are never written over keys typed since.
  test('fast typing with a busy queue, rf-busy', async ({ page }) => {
    const text = 'The quick brown fox jumps over the lazy d';
    await page.getByTestId('rf-busy').click();
    await page.keyboard.type(text, { delay: 10 });
    await expectValue(page, 'rf-busy', text);
  });

  // Known limit: a state update the hook doesn't know about (here a
  // setTimeout in on-change, 0 ms or 50 ms, the *-async scenarios) looks like
  // a rejection: it is reverted at the next frame, before the update lands,
  // and keys are lost, like the old timed revert. The hook is global, so this
  // hits every such input in the app, also ones that work without the hook.
  test.describe('known limit: updates the hook does not report', () => {
    test.describe.configure({ retries: 2 });
    const text = 'The quick brown fox jumps over the lazy d';
    for (const id of ['text-async', 'text-async-rerender', 'text-async-slow',
      'reject-change-async', 'upper-transform-change-async']) {
      test(`fast typing, ${id}`, async ({ page }) => {
        test.fail(true, 'updates the hook does not report are reverted too early');
        const expected = id === 'upper-transform-change-async' ? text.toUpperCase() : text;
        await page.getByTestId(id).click();
        await page.keyboard.type(text, { delay: 10 });
        await expectValue(page, id, expected, { timeout: 1000 });
      });
    }
  });
});

// Rejecting and transforming in re-frame
// event handlers, and re-com's input-text (re-com 2.29.6: internal ratom,
// :validation-regex, :on-alter). Rejecting in the handler or by not updating
// the rendered state shows what old apps do; it is NOT the recommended way.
// Reject or transform in on-change with r/reject-change! /
// r/transform-change! (reject-change-async, upper-transform-change-async),
// which works with async state, without the hook and without lost keys.
// Checked without the hook (/) and with it (/?settled).
test.describe('re-frame handler and re-com rejection/transform', () => {
  const text = 'The quick brown fox jumps over the lazy d';

  async function typeSlowly(page, id, typed) {
    await page.getByTestId(id).click();
    await page.keyboard.type(typed, { delay: 100 });
    await page.waitForTimeout(300);
  }

  async function expectInputAndState(page, id, value, state) {
    await expect(page.getByTestId(id)).toHaveValue(value);
    expect(await stateText(page, id)).toBe(state);
  }

  // Rejected in the handler (db unchanged) or by re-com (its internal ratom
  // unchanged, or reset from the unchanged model): without the hook the
  // digits stay (#690), with it they are reverted. re-com-regex-blur updates
  // the model only on blur, so its state stays empty.
  const rejectCases = [
    { id: 'rf-upper-reject', kept: 'AB1c2d', state: 'AB', reverted: 'ABCD' },
    { id: 'rf-upper-reject-busy', kept: 'AB1c2d', state: 'AB', reverted: 'ABCD' },
    { id: 're-com-regex', kept: 'ab1c2d', state: 'ab', reverted: 'abcd' },
    { id: 're-com-regex-busy', kept: 'ab1c2d', state: 'ab', reverted: 'abcd' },
    { id: 're-com-regex-blur', kept: 'ab1c2d', state: '', reverted: 'abcd', revertedState: '' },
    { id: 're-com-reject-handler', kept: 'ab1c2d', state: 'ab', reverted: 'abcd' },
  ];
  for (const c of rejectCases) {
    test(`without the hook the digits stay, ${c.id}`, async ({ page }) => {
      await typeSlowly(page, c.id, 'ab1c2d');
      await expectInputAndState(page, c.id, c.kept, c.state);
    });

    test(`with the hook the digits are reverted, ${c.id}`, async ({ page }) => {
      await page.goto('/?settled');
      await typeSlowly(page, c.id, 'ab1c2d');
      await expectInputAndState(page, c.id, c.reverted, c.revertedState ?? c.reverted);
    });
  }

  for (const url of ['/', '/?settled']) {
    // Transform in the handler, typed slowly: the upper-cased value is a new
    // rendered value and is written, with or without the hook.
    for (const id of ['rf-upper', 're-com-upper']) {
      test(`slow typing, ${id}, ${url}`, async ({ page }) => {
        await page.goto(url);
        await typeSlowly(page, id, 'ab1c2d');
        await expectInputAndState(page, id, 'AB1C2D', 'AB1C2D');
      });
    }

    // re-com's :on-alter writes the input during on-change (like
    // r/transform-change!), and accepted typing through re-com with a busy
    // queue: no lost keys.
    test(`fast typing, re-com-on-alter, ${url}`, async ({ page }) => {
      await page.goto(url);
      await page.getByTestId('re-com-on-alter').click();
      await page.keyboard.type(text, { delay: 10 });
      await expectValue(page, 're-com-on-alter', text.toUpperCase());
    });

    test(`fast typing with a busy queue, re-com-regex-busy, ${url}`, async ({ page }) => {
      await page.goto(url);
      await page.getByTestId('re-com-regex-busy').click();
      await page.keyboard.type(text, { delay: 10 });
      await expectValue(page, 're-com-regex-busy', text);
    });
  }

  // Known issues: races, so retries cover a lucky run.
  test.describe('known issues', () => {
    test.describe.configure({ retries: 2 });

    // A transformed value from the handler isn't one on-change reported, so
    // it is written over keys typed since (matrix row 11). The hook doesn't
    // change that. Use r/transform-change! (or re-com's :on-alter) instead.
    for (const id of ['rf-upper', 're-com-upper']) {
      for (const url of ['/', '/?settled']) {
        test(`fast typing with a transform in the handler, ${id}, ${url}`, async ({ page }) => {
          test.fail(true, 'transforms in the event handler lose keys');
          await page.goto(url);
          await page.getByTestId(id).click();
          await page.keyboard.type(text, { delay: 10 });
          await expectValue(page, id, text.toUpperCase(), { timeout: 1000 });
        });
      }
    }
  });
});
