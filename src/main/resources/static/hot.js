(() => {
  const byId = id => document.getElementById('hot-' + id);
  const sources = new Map();
  const select = byId('select');
  const sidebar = byId('sources');
  const search = byId('search');
  const list = byId('items');
  const info = byId('info');
  const note = byId('note');
  const refresh = byId('refresh');
  const home = byId('home');
  const interval = 300000;
  const maxAge = 6 * 60 * 60 * 1000;
  let expiresAt = 0;
  let expiryTimer;
  const featured = ['baidu', 'toutiao', 'zhihu', 'weibo', 'douyin', 'hackernews', 'v2ex-share'];
  const dateFormat = new Intl.DateTimeFormat('zh-CN', {
    month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit'
  });
  let current;
  let request;
  let lastCheck = 0;
  let timer;
  const pending = new Set();

  function safeUrl(value) {
    try {
      const url = new URL(value);
      if (/^https?:$/i.test(url.protocol) && !url.username && !url.password) return url;
    } catch (_) {}
  }

  async function json(path, options) {
    const response = await fetch('/hot/' + path, { cache: 'no-store', ...options });
    if (response.redirected || [401, 403].includes(response.status)) throw Error('登录已过期，请重新加载页面。');
    if (response.status === 409) throw Error('榜单已变动，请刷新后重试。');
    if (!response.ok) throw Error();
    return response.json();
  }

  function buildMenu(data) {
    const categories = new Map();
    function order(source) {
      const index = featured.indexOf(source.id);
      return index < 0 ? featured.length : index;
    }
    for (const source of data.sort((a, b) => order(a) - order(b))) {
      if (!/^[a-z0-9-]+$/.test(source.id)) continue;
      const category = source.category || '其他';
      if (!categories.has(category)) categories.set(category, []);
      categories.get(category).push(source);
    }
    for (const [category, members] of categories) {
      const section = document.createElement('section');
      const heading = document.createElement('h3');
      heading.textContent = category;
      section.append(heading);
      const group = document.createElement('optgroup');
      group.label = category;
      for (const source of members) {
        const id = source.id;
        const anchor = document.createElement('a');
        anchor.href = '/hot?source=' + id;
        anchor.textContent = source.title + (source.externalOnly ? ' · 仅原站' : '');
        anchor.onclick = event => {
          if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button) return;
          event.preventDefault();
          navigate(id);
        };
        section.append(anchor);
        const option = new Option(anchor.textContent, id);
        group.append(option);
        sources.set(id, { ...source, anchor, option, category });
      }
      if (group.children.length) {
        sidebar.append(section);
        select.append(group);
      }
    }
    select.disabled = !sources.size;
  }

  function filter() {
    const term = search.value.trim().toLowerCase();
    for (const { anchor, title, category, id } of sources.values()) {
      anchor.hidden = !(title + category + id).toLowerCase().includes(term);
    }
    for (const section of sidebar.children) section.hidden = !section.querySelector('a:not([hidden])');
    byId('none').hidden = !sources.size || !!sidebar.querySelector('a:not([hidden])');
  }

  function navigate(id) {
    if (id === current?.id) return;
    history.pushState(null, '', sources.get(id).anchor.href);
    window.scrollTo(0, 0);
    load();
  }

  function choose() {
    const id = new URLSearchParams(location.search).get('source');
    const source = sources.get(id) || sources.get('hackernews') || sources.values().next().value;
    if (source === current) return;
    current?.anchor.removeAttribute('aria-current');
    current = source;
    current.anchor.setAttribute('aria-current', 'page');
    select.value = source.id;
    search.value = '';
    filter();
    if (current.anchor.offsetTop < sidebar.scrollTop ||
        current.anchor.offsetTop + current.anchor.offsetHeight > sidebar.scrollTop + sidebar.clientHeight) {
      sidebar.scrollTop = current.anchor.offsetTop - sidebar.clientHeight / 3;
    }
    clearTimeout(expiryTimer);
    expiresAt = 0;
    list.replaceChildren();
    byId('title').textContent = source.title;
    document.title = source.title + ' · 热点榜单';
    const url = safeUrl(source.home);
    home.hidden = !url;
    if (url) home.href = url.href;
    else home.removeAttribute('href');
  }

  function mark(button, value) {
    const action = value ? '从我的收藏夹移除' : '加入我的收藏夹';
    button.setAttribute('aria-pressed', String(value));
    button.title = action;
    button.setAttribute('aria-label', action + '：' + button.previousElementSibling.firstElementChild.textContent);
    button.disabled = pending.has(button.dataset.link);
  }

  async function bookmark(button) {
    const link = button.dataset.link;
    const bookmarked = button.getAttribute('aria-pressed') !== 'true';
    pending.add(link);
    button.disabled = true;
    try {
      const body = new URLSearchParams({ source: current.id, link, bookmarked });
      const result = await json('bookmark', { method: 'PUT', body, signal: AbortSignal.timeout(15000) });
      if (result.bookmarked !== bookmarked) throw Error();
      request?.changes.set(link, bookmarked);
      for (const row of list.querySelectorAll('button')) {
        if (row.dataset.link === link) mark(row, bookmarked);
      }
      FetchNewsUI.notify(bookmarked ? '已加入阅读器收藏夹' : '已从阅读器收藏夹移除');
    } catch (error) {
      FetchNewsUI.notify(error.message?.startsWith('榜单') || error.message?.startsWith('登录')
        ? error.message : '收藏状态未确认，请刷新后重试。', 'error');
    } finally {
      pending.delete(link);
      for (const row of list.querySelectorAll('button')) {
        if (row.dataset.link === link) row.disabled = false;
      }
    }
  }

  function localTime(value) {
    const date = new Date(value);
    return value && Number.isFinite(date.getTime()) ? dateFormat.format(date) : '';
  }

  function expireRows() {
    clearTimeout(expiryTimer);
    if (!list.children.length) return;
    const remaining = expiresAt - Date.now();
    if (remaining > 0) {
      expiryTimer = setTimeout(expireRows, Math.min(remaining, maxAge));
      return;
    }
    list.replaceChildren();
    info.textContent = '';
    note.textContent = '榜单已过期，请稍后刷新。';
  }

  function render(board) {
    const rows = document.createDocumentFragment();
    const focused = document.activeElement;
    let restore;
    for (const item of board.items) {
      const url = safeUrl(item.link);
      if (!url || !item.title?.trim() || !Number.isInteger(item.rank) || item.rank < 1) continue;
      const row = byId('row').content.firstElementChild.cloneNode(true);
      row.value = item.rank;
      row.querySelector('span').textContent = String(item.rank).padStart(2, '0');
      const anchor = row.querySelector('a');
      anchor.href = url.href;
      anchor.querySelector('bdi').textContent = item.title;
      const domain = url.hostname.replace(/^www\./, '') + ' ↗';
      anchor.querySelector('small').textContent = [domain, localTime(item.publishedAt)].filter(Boolean).join(' · ');
      const button = row.querySelector('button');
      button.dataset.link = item.link;
      mark(button, request.changes.get(item.link) ?? item.bookmarked);
      button.onclick = () => bookmark(button);
      if (focused.dataset.link === item.link) restore = button;
      if (focused.href === anchor.href && list.contains(focused)) restore = anchor;
      rows.append(row);
    }
    const count = rows.childElementCount;
    list.replaceChildren(rows);
    restore?.focus({ preventScroll: true });
    const time = localTime(board.updatedAt);
    const external = !count && board.error && !home.hidden;
    current.anchor.textContent = current.title + (current.externalOnly ? ' · 仅原站' : external ? ' · 暂无数据' : '');
    current.option.textContent = current.anchor.textContent;
    info.textContent = [current.category, count + ' 条', time && time + ' 更新'].filter(Boolean).join(' · ');
    const messages = [board.stale && '当前显示缓存榜单。', board.error];
    if (!count && !board.error) messages.push('暂无可用数据，请稍后刷新。');
    else if (count < board.items.length) messages.push('已略过无效条目。');
    note.textContent = messages.filter(Boolean).join(' ');
    expiresAt = Date.parse(board.updatedAt) + maxAge;
    expireRows();
  }

  async function load() {
    request?.controller.abort();
    const controller = new AbortController();
    request = { controller, changes: new Map() };
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(30000)]);
    refresh.disabled = true;
    note.textContent = '';
    if (!list.children.length) info.textContent = '正在加载…';
    try {
      if (!sources.size) {
        const data = await json('sources', { signal });
        if (controller.signal.aborted) return;
        buildMenu(data);
        if (!sources.size) throw Error();
      }
      choose();
      if (!list.children.length) info.textContent = '正在加载…';
      const board = await json('boards/' + current.id, { signal });
      if (controller.signal.aborted) return;
      if (board.id !== current.id) throw Error();
      render(board);
    } catch (error) {
      if (controller.signal.aborted) return;
      expireRows();
      if (!list.children.length) info.textContent = '';
      note.textContent = error.message?.startsWith('登录') ? error.message : list.children.length
        ? '刷新失败，当前显示上次加载的榜单。' : '暂时无法加载，请稍后刷新。';
    } finally {
      if (!controller.signal.aborted) {
        refresh.disabled = false;
        request = null;
        lastCheck = Date.now();
        schedule();
      }
    }
  }

  function schedule() {
    clearTimeout(timer);
    if (document.hidden || request) return;
    const delay = lastCheck + interval - Date.now();
    if (delay <= 0) load();
    else timer = setTimeout(schedule, delay);
  }

  refresh.onclick = load;
  search.oninput = filter;
  select.onchange = () => navigate(select.value);
  window.addEventListener('popstate', load);
  window.addEventListener('pageshow', event => { if (event.persisted) load(); });
  document.addEventListener('visibilitychange', () => {
    expireRows();
    schedule();
  });
  load();
})();
