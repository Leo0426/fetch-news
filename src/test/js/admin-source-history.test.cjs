const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {test} = require('node:test');
const {runInNewContext} = require('node:vm');

const script = readFileSync(join(__dirname, '../../main/resources/static/admin.js'), 'utf8');

function navigate(filters, history) {
  let shell;
  let requested;
  const window = {location: new URL('http://localhost/index'), matchMedia: () => ({}), addEventListener() {}};
  const document = {
    addEventListener(name, listener) { if (name === 'alpine:init') listener(); },
    getElementById(id) { return id === 'subscriptions-view' && filters ? {dataset: filters} : null; }
  };
  const htmx = {async ajax(method, url) { requested = new URL(url, window.location); }};
  runInNewContext(script, {window, document, htmx, history, URLSearchParams,
    Alpine: {data(name, factory) { shell = factory(); }}});
  return (hash, activePage) => {
    window.location.hash = hash;
    shell.activePage = activePage;
    shell.loadHash();
    return requested;
  };
}

test('source history preserves the concrete route and restores applied catalogue filters after reload', () => {
  const history = {state: null, replaceState(state) { this.state = state; }};
  const filters = {q: '科学 & AI', category: '科学', filter: 'subscribed', page: '2'};
  const path = '/科学/C++';
  const hash = 'subscription-items=' + encodeURIComponent(path);
  const items = navigate(filters, history)(hash, 'subscriptions');
  assert.equal(items.pathname, '/index/items');
  assert.equal(items.searchParams.get('path'), path);

  const reload = navigate(null, history);
  assert.equal(reload(hash, 'stats').href, items.href);
  const returned = reload('subscriptions', 'subscription-items');
  assert.equal(returned.pathname, '/index/subscriptions');
  assert.deepEqual(Object.fromEntries(returned.searchParams), filters);
});

test('old routes open their original details, advanced configuration and diagnostics', () => {
  const history = {state: null, replaceState(state) { this.state = state; }};
  const open = navigate(null, history);
  const category = open('cat=' + encodeURIComponent('科技资讯'), 'stats');
  assert.equal(category.pathname, '/index/category');
  assert.equal(category.searchParams.get('name'), '科技资讯');
  const path = '/science/C++';
  assert.equal(open('items=' + encodeURIComponent(path), 'stats').searchParams.get('path'), path);
  assert.equal(open('health', 'stats').pathname, '/index/health');
  const logs = open('logs=' + encodeURIComponent(path), 'health');
  assert.equal(logs.pathname, '/index/logs');
  assert.equal(logs.searchParams.get('q'), path);
  history.state = {logFilters: 'q=demo&page=2'};
  assert.equal(open('logs', 'health').search, '?q=demo&page=2');
});
