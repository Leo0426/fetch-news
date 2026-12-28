(() => {
  const byId = id => document.getElementById('hot-' + id);
  const sources = new Map();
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
    if (response.redirected || [401, 403].includes(response.status)) {
      throw Error('登录已过期，请重新加载页面。');
    }
    if (response.status === 409) throw Error('榜单已变动，请刷新后重试。');
    if (!response.ok) throw Error();
    return response.json();
  }

  const catalog = [
    ['热搜热议', 'baidu', 'weibo', 'toutiao', 'zhihu', 'tieba'],
    ['新闻时事', 'thepaper', 'ifeng', 'zaobao', 'cankaoxiaoxi', 'sputniknewscn', 'tencent-hot'],
    ['视频热榜', 'douyin', 'kuaishou', 'bilibili-hot-search', 'bilibili-hot-video', 'bilibili-ranking'],
    ['影视剧集', 'douban', 'qqvideo-tv-hotsearch', 'iqiyi-hot-ranklist'],
    ['体育赛事', 'dongqiudi', 'hupu'],
    ['科技产品', 'sspai', 'chongbuluo-hot', 'chongbuluo-latest', 'coolapk', '36kr-renqi', 'producthunt'],
    ['开发技术', 'hackernews', 'github-trending-today', 'v2ex-share', 'juejin', 'nowcoder', 'freebuf'],
    ['财经快讯', 'cls-telegraph', 'jin10', 'mktnews-flash', 'fastbull-express'],
    ['财经热文', 'cls-hot', 'cls-depth', 'gelonghui', 'fastbull-news', 'xueqiu-hotstock']
  ];
  const compact = {
    热搜热议: '热搜', 新闻时事: '新闻', 视频热榜: '视频', 影视剧集: '影视',
    体育赛事: '体育', 科技产品: '科技', 开发技术: '开发'
  };
  const quick = '常看';
  const replace = byId('replace');
  const groups = new Map();
  const remembered = new Map();
  const tabs = byId('tabs');
  const menu = byId('groups');
  const dialog = byId('dialog');
  const pin = byId('pin');
  const storageKey = 'hot-pins-' + byId('board').dataset.viewer;
  let active;

  function pins() {
    const defaults = ['baidu', 'douyin', 'hackernews'];
    try {
      const saved = JSON.parse(localStorage.getItem(storageKey));
      if (Array.isArray(saved)) return [...new Set(saved)].filter(id => sources.has(id)).slice(0, 6);
    } catch (_) {}
    return defaults.filter(id => sources.has(id));
  }

  function boardPath(id, group) {
    return '/hot?source=' + id + (group === quick ? '&quick=1' : '');
  }

  function preferred(ids) {
    return ids.find(id => !sources.get(id).externalOnly) || ids[0];
  }

  function link(id, group) {
    const source = sources.get(id);
    const anchor = document.createElement('a');
    anchor.href = boardPath(id, group);
    anchor.textContent = source.title.replace('哔哩哔哩', 'B站') + (source.externalOnly ? ' · 仅原站' : '');
    if (id === 'hackernews' && group === quick) {
      anchor.textContent = '';
      const label = document.createElement('span');
      label.textContent = 'Hacker News';
      anchor.append(label);
      anchor.className = 'hot-hn';
      anchor.setAttribute('aria-label', source.title);
    }
    anchor.onclick = event => {
      if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button) return;
      event.preventDefault();
      navigate(id, group);
    };
    return anchor;
  }

  function buildMenu(data) {
    for (const source of data) {
      if (/^[a-z0-9-]+$/.test(source.id)) sources.set(source.id, source);
    }
    if (!sources.size) return;
    groups.set(quick, pins());
    const remaining = new Set(sources.keys());
    for (const [name, ...ids] of catalog) {
      const members = ids.filter(id => remaining.delete(id));
      if (members.length) groups.set(name, members);
    }
    if (remaining.size) groups.set('其他', [...remaining]);
    for (const [name, ids] of groups) {
      const button = document.createElement('button');
      button.type = 'button';
      button.dataset.group = name;
      button.setAttribute('aria-label', name);
      const label = document.createElement('span');
      label.textContent = name;
      button.append(label);
      button.dataset.short = compact[name] || name;
      button.onclick = () => {
        const last = remembered.get(name);
        navigate(ids.includes(last) ? last : preferred(ids), name);
      };
      menu.append(button);
      if (name === quick) continue;
      const section = document.createElement('section');
      const heading = document.createElement('h3');
      heading.textContent = name;
      section.append(heading);
      for (const id of ids) {
        const source = sources.get(id);
        source.group = name;
        source.anchor = link(id, name);
        section.append(source.anchor);
      }
      sidebar.append(section);
    }
  }

  function filter() {
    const normalize = value => value.toLowerCase().replace(/\s/g, '');
    const term = normalize(search.value);
    const aliases = { hackernews: 'hn', 'github-trending-today': 'gh' };
    for (const { anchor, title, group, id } of sources.values()) {
      anchor.hidden = term !== id && term !== aliases[id] && ![title, group, anchor.textContent]
        .some(value => normalize(value).includes(term));
    }
    for (const section of sidebar.children) section.hidden = !section.querySelector('a:not([hidden])');
    byId('none').hidden = !sources.size || !!sidebar.querySelector('a:not([hidden])');
    sidebar.scrollTop = 0;
  }

  function navigate(id, group) {
    const fromSearch = dialog.open;
    if (fromSearch) dialog.close();
    if (id !== current?.id || group !== active) {
      history.pushState(null, '', boardPath(id, group));
      load();
    } else {
      reveal(menu);
      reveal(tabs);
    }
    window.scrollTo(0, 0);
    if (fromSearch) byId('board').focus({ preventScroll: true });
  }

  function reveal(strip) {
    const item = strip.querySelector('[aria-current]');
    if (!item) return;
    if (strip === menu) {
      const rail = strip.closest('.hot-sidebar');
      if (!rail.clientHeight) return;
      const delta = item.getBoundingClientRect().top - rail.getBoundingClientRect().top;
      if (delta < 0 || delta + item.offsetHeight > rail.clientHeight) {
        rail.scrollTop += delta - rail.clientHeight / 2;
      }
    }
    strip.scrollLeft = item.offsetLeft - (strip.clientWidth - item.offsetWidth) / 2;
  }

  function track(strip) {
    const arrow = strip.nextElementSibling;
    function update() {
      // Compare with the full row so the arrow never creates its own overflow.
      arrow.hidden = strip.scrollWidth <= strip.parentElement.clientWidth;
      arrow.classList.toggle('back', strip.scrollLeft + strip.clientWidth >= strip.scrollWidth - 1);
    }
    arrow.onclick = () => {
      strip.scrollLeft = arrow.classList.contains('back') ? 0 : strip.scrollLeft + strip.clientWidth * .75;
    };
    strip.onscroll = update;
    new ResizeObserver(() => {
      update();
      reveal(strip);
    }).observe(strip);
    return update;
  }

  new ResizeObserver(() => reveal(menu)).observe(menu);
  const updateTabs = track(tabs);

  function showNavigation(group) {
    active = group;
    const pinned = groups.get(quick);
    pin.hidden = false;
    const included = pinned.includes(current.id);
    pin.textContent = included ? '✓ 常看' : '＋ 常看';
    pin.setAttribute('aria-pressed', String(included));
    if (!included && pinned.length === 6) pin.setAttribute('aria-haspopup', 'dialog');
    else pin.removeAttribute('aria-haspopup');
    pin.title = included ? '移出常看' : '加入常看（本机最多 6 个）';
    for (const button of menu.children) {
      const ids = groups.get(button.dataset.group);
      button.hidden = !ids.length;
      button.dataset.count = ids.length;
      if (button.dataset.group === group) button.setAttribute('aria-current', 'true');
      else button.removeAttribute('aria-current');
    }
    const focused = tabs.contains(document.activeElement);
    tabs.replaceChildren();
    for (const id of groups.get(group)) {
      const anchor = link(id, group);
      tabs.append(anchor);
      if (id === current.id) {
        anchor.setAttribute('aria-current', 'page');
        if (focused) anchor.focus({ preventScroll: true });
      }
    }
    updateTabs();
    reveal(menu);
    reveal(tabs);
  }

  function savePins(ids) {
    try {
      localStorage.setItem(storageKey, JSON.stringify(ids));
    } catch (_) {
      FetchNewsUI.notify('浏览器无法保存常看设置，仅在本页生效。');
    }
    if (active === quick) history.replaceState(null, '', current.anchor.href);
    showNavigation(active === quick ? current.group : active);
  }

  function chooseReplacement(ids) {
    const choices = byId('choices');
    choices.replaceChildren();
    byId('prompt').textContent = '常看已满。点选要换成「' + current.title + '」的榜单。';
    ids.forEach((id, index) => {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = sources.get(id).title;
      button.onclick = () => {
        ids[index] = current.id;
        replace.close();
        savePins(ids);
      };
      choices.append(button);
    });
    replace.showModal();
  }

  byId('cancel').onclick = () => replace.close();
  pin.onclick = () => {
    const ids = groups.get(quick);
    if (ids.includes(current.id)) ids.splice(ids.indexOf(current.id), 1);
    else if (ids.length < 6) ids.push(current.id);
    else return chooseReplacement(ids);
    savePins(ids);
  };

  function choose() {
    const params = new URLSearchParams(location.search);
    const selected = sources.get(params.get('source'));
    const pinned = groups.get(quick);
    const first = pinned.find(id => !sources.get(id).externalOnly);
    const source = selected || sources.get(first) || sources.get('baidu') || sources.values().next().value;
    const group = (!selected || params.has('quick')) && pinned.includes(source.id) ? quick : source.group;
    if (source === current && active === group) return;
    current?.anchor.removeAttribute('aria-current');
    current = source;
    current.anchor.setAttribute('aria-current', 'page');
    showNavigation(group);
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
    if (count && !board.stale) remembered.set(active, current.id);
    else if (!count && remembered.get(active) === current.id) remembered.delete(active);
    info.textContent = [current.group, count + ' 条', time && time + ' 更新'].filter(Boolean).join(' · ');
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
        byId('all').disabled = false;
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
  byId('all').onclick = () => {
    search.value = '';
    filter();
    dialog.showModal();
  };
  byId('close').onclick = () => dialog.close();
  history.scrollRestoration = 'manual';
  window.addEventListener('popstate', () => {
    if (dialog.open) dialog.close();
    if (replace.open) replace.close();
    window.scrollTo(0, 0);
    load();
  });
  window.addEventListener('pageshow', event => { if (event.persisted) load(); });
  document.addEventListener('visibilitychange', () => {
    expireRows();
    schedule();
  });
  load();
})();
