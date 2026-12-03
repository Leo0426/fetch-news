const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {test} = require('node:test');
const {runInNewContext} = require('node:vm');

const script = readFileSync(join(__dirname, '../../main/resources/static/theme.js'), 'utf8');
const key = 'fetch-news-theme';
const selector = '[data-theme-select]';

function eventTarget() {
  const handlers = new Map();
  return {
    addEventListener(type, fn) {
      if (!handlers.has(type)) handlers.set(type, []);
      handlers.get(type).push(fn);
    },
    fire(type, event = {}) {
      for (const fn of handlers.get(type) || []) fn({type, ...event});
    }
  };
}

function page({saved, dark = false, blocked = false} = {}) {
  const media = {...eventTarget(), matches: dark};
  const root = {dataset: {}};
  const select = {value: 'system', matches: query => query === selector};
  const document = {
    ...eventTarget(),
    readyState: 'loading',
    documentElement: root,
    querySelectorAll(query) {
      return this.readyState !== 'loading' && query === selector ? [select] : [];
    }
  };
  const localStorage = {
    getItem(name) {
      if (blocked) throw new Error('Storage unavailable');
      return name === key ? saved ?? null : null;
    },
    setItem(name, value) {
      if (blocked) throw new Error('Storage unavailable');
      if (name === key) saved = value;
    }
  };
  const window = {...eventTarget(), document, localStorage, matchMedia: () => media};
  runInNewContext(script, {window, document, localStorage});
  return {
    select, localStorage,
    theme: () => root.dataset.theme,
    ready() {
      document.readyState = 'interactive';
      document.fire('DOMContentLoaded');
    },
    choose(value) {
      select.value = value;
      document.fire('change', {target: select});
    },
    changeSystem(dark) {
      media.matches = dark;
      media.fire('change', {matches: dark});
    },
    changeFromOtherTab(value) {
      saved = value;
      window.fire('storage', {key, newValue: value, storageArea: localStorage});
    }
  };
}

test('system mode applies before the page is parsed and tracks changes to the OS appearance', () => {
  const first = page({dark: true});
  assert.equal(first.theme(), 'dark');
  first.ready();
  assert.equal(first.select.value, 'system');
  first.changeSystem(false);
  assert.equal(first.theme(), 'light');
});

test('explicit choices take effect immediately and are restored before the next page renders', () => {
  const current = page({dark: true});
  current.ready();
  for (const choice of ['eye-care', 'dark', 'light']) {
    current.choose(choice);
    assert.equal(current.theme(), choice);
    const next = page({saved: current.localStorage.getItem(key)});
    assert.equal(next.theme(), choice);
    next.ready();
    assert.equal(next.select.value, choice);
    next.changeSystem(true);
    assert.equal(next.theme(), choice);
  }
  current.choose('system');
  assert.equal(current.theme(), 'dark');
  current.changeSystem(false);
  assert.equal(current.theme(), 'light');
});

test('a change or removal in another tab updates the current appearance and selection', () => {
  const current = page();
  current.ready();
  current.changeFromOtherTab('eye-care');
  assert.equal(current.theme(), 'eye-care');
  assert.equal(current.select.value, 'eye-care');
  current.changeFromOtherTab(null);
  assert.equal(current.theme(), 'light');
  assert.equal(current.select.value, 'system');
});

test('invalid preferences and unavailable storage fall back to the system appearance', () => {
  for (const options of [{saved: 'obsolete'}, {blocked: true}]) {
    const current = page({...options, dark: true});
    current.ready();
    assert.equal(current.theme(), 'dark');
    assert.equal(current.select.value, 'system');
    current.choose('eye-care');
    assert.equal(current.theme(), 'eye-care');
  }
});
