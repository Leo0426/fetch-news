const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {test} = require('node:test');
const {runInNewContext} = require('node:vm');

const script = readFileSync(join(__dirname, '../../main/resources/static/hot.js'), 'utf8');
const ttl = 6 * 3600 * 1000;

function element() {
  return {
    nextElementSibling: {classList: {toggle() {}}}, children: [], dataset: {}, value: '', textContent: '',
    get childElementCount() { return this.children.length; },
    append(child) { this.children.push(child); },
    replaceChildren(fragment) { this.children = fragment?.children ?? []; },
    setAttribute() {}, removeAttribute() {}, contains() { return false; },
    querySelector() { return {...element(), previousElementSibling: {firstElementChild: {textContent: 'Story'}}}; }
  };
}

async function openBoard(age) {
  let now = Date.parse('2026-12-20T06:00:00Z');
  const updatedAt = new Date(now - age).toISOString();
  const nodes = {};
  const timers = new Map();
  const get = id => nodes[id] ??= element();
  get('row').content = {firstElementChild: {cloneNode: element}};
  const source = {id: 'baidu', title: '百度热搜', home: 'https://top.baidu.com/'};
  const response = data => ({ok: true, status: 200, json: async () => data});
  let fetched = false;
  runInNewContext(script, {
    URL, URLSearchParams, AbortController, AbortSignal, history: {}, ResizeObserver: class { observe() {} },
    Date: class extends Date { static now() { return now; } },
    location: {search: ''}, window: {addEventListener() {}},
    document: {
      getElementById: id => get(id.slice(4)), createElement: element, createDocumentFragment: element,
      activeElement: element(), addEventListener() {}
    },
    setTimeout(fn, delay) { timers.set(fn, now + delay); return fn; },
    clearTimeout(fn) { timers.delete(fn); },
    async fetch(url) {
      if (url === '/hot/sources') return response([source]);
      if (fetched) throw Error('Offline');
      fetched = true;
      return response({id: source.id, updatedAt, items: [{rank: 1, title: 'Story', link: 'https://example.org/a'}]});
    }
  });
  await new Promise(resolve => setImmediate(resolve));
  return {
    nodes,
    advance(ms) { now += ms; },
    fireTimers() {
      for (const [fn, deadline] of [...timers]) if (deadline <= now) fn();
    }
  };
}

test('network errors never extend the board age beyond six hours from updatedAt', async () => {
  const page = await openBoard(ttl - 1000);
  const {items, refresh, note} = page.nodes;
  assert.equal(items.children.length, 1);
  page.advance(999);
  await refresh.onclick();
  assert.match(note.textContent, /上次加载/);
  assert.equal(items.children.length, 1);
  page.advance(1);
  page.fireTimers();
  assert.equal(items.children.length, 0);
  assert.match(note.textContent, /过期/);
  await refresh.onclick();
  assert.equal(items.children.length, 0);
});

test('failed requests also remove expired rows when browser timers were suspended', async () => {
  const page = await openBoard(0);
  assert.equal(page.nodes.items.children.length, 1);
  page.advance(ttl);
  await page.nodes.refresh.onclick();
  assert.equal(page.nodes.items.children.length, 0);
  assert.equal(page.nodes.info.textContent, '');
});
