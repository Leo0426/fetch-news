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

async function openBoard(age, {catalog, query = '', load} = {}) {
  let now = Date.parse('2026-12-20T06:00:00Z');
  const updatedAt = new Date(now - age).toISOString();
  const nodes = {};
  const timers = new Map();
  const get = id => nodes[id] ??= element();
  get('row').content = {firstElementChild: {cloneNode: element}};
  const source = {id: 'baidu', title: '百度热搜', home: 'https://top.baidu.com/'};
  const response = data => ({ok: true, status: 200, json: async () => data});
  let fetched = false;
  const location = {search: query};
  const history = {
    pushState(_, title, path) { location.search = new URL(path, 'https://example.org').search; }
  };
  runInNewContext(script, {
    URL, URLSearchParams, AbortController, AbortSignal, history, ResizeObserver: class { observe() {} },
    Date: class extends Date { static now() { return now; } },
    location, window: {addEventListener() {}, scrollTo() {}},
    document: {
      getElementById: id => get(id.slice(4)), createElement: element, createDocumentFragment: element,
      activeElement: element(), addEventListener() {}
    },
    setTimeout(fn, delay) { timers.set(fn, now + delay); return fn; },
    clearTimeout(fn) { timers.delete(fn); },
    async fetch(url) {
      if (url === '/hot/sources') return response(catalog || [source]);
      if (load) return response(await load(url.split('/').at(-1), updatedAt));
      if (fetched) throw Error('Offline');
      fetched = true;
      return response({id: source.id, updatedAt, items: [{rank: 1, title: 'Story', link: 'https://example.org/a'}]});
    }
  });
  await new Promise(resolve => setImmediate(resolve));
  return {
    nodes, location,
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

const catalog = [
  ['baidu', '百度热搜'], ['douyin', '抖音热榜'], ['hackernews', 'Hacker News 热榜'],
  ['bilibili-ranking', '哔哩哔哩排行榜'], ['bilibili-hot-search', '哔哩哔哩热搜'],
  ['bilibili-hot-video', '哔哩哔哩热门视频'], ['cls-depth', '财联社深度'],
  ['cls-hot', '财联社热门'], ['cls-telegraph', '财联社电报']
].map(([id, title]) => ({id, title}));

const settle = () => new Promise(resolve => setImmediate(resolve));
const board = (id, updatedAt) => ({id, updatedAt, items: [{rank: 1, title: id, link: 'https://example.org/' + id}]});

test('deep links use the full group, and search spans groups and aliases', async () => {
  const {nodes} = await openBoard(0, {catalog, query: '?source=bilibili-ranking', load: board});
  assert.equal(nodes.title.textContent, '哔哩哔哩排行榜');
  assert.deepEqual(nodes.tabs.children.map(a => a.textContent),
    ['抖音热榜', 'B站热搜', 'B站热门视频', 'B站排行榜']);
  const links = nodes.sources.children.flatMap(section => section.children.slice(1));
  assert.equal(new Set(links.map(a => a.href)).size, catalog.length);
  for (const [query, count] of [['B站', 3], ['B 站', 3], ['哔哩哔哩', 3], ['财联社', 3], ['HN', 1]]) {
    nodes.search.value = query;
    nodes.search.oninput();
    assert.equal(links.filter(a => !a.hidden).length, count, query);
  }
});

test('group shortcuts load only the requested board and remember successful selections', async () => {
  const calls = [];
  let release;
  const {nodes, location} = await openBoard(0, {catalog, async load(id, time) {
    calls.push(id);
    if (id === 'douyin') await new Promise(resolve => { release = resolve; });
    return board(id, time);
  }});
  const group = title => nodes.groups.children.find(button => button.textContent === title).onclick();
  const tab = title => nodes.tabs.children.find(a => a.textContent === title).onclick({preventDefault() {}});
  tab('抖音热榜');
  group('财经热文');
  await settle();
  release();
  await settle();
  assert.equal(nodes.title.textContent, '财联社热门');
  assert.equal(nodes.items.children.length, 1);
  assert.equal(nodes.note.textContent, '');
  tab('财联社深度');
  await settle();
  group('常看');
  await settle();
  group('财经热文');
  await settle();
  assert.deepEqual(calls, ['baidu', 'douyin', 'cls-hot', 'cls-depth', 'baidu', 'cls-depth']);
  assert.equal(location.search, '?source=cls-depth');
});
