(() => {
  const storageKey = 'fetch-news-theme';
  const themes = ['system', 'light', 'eye-care', 'dark'];
  const systemDark = window.matchMedia?.('(prefers-color-scheme: dark)');
  const selector = '[data-theme-select]';
  let preference = 'system';

  function normalize(value) {
    return themes.includes(value) ? value : 'system';
  }

  function readPreference() {
    try { preference = normalize(window.localStorage.getItem(storageKey)); } catch (_) {}
  }

  function applyTheme() {
    const systemTheme = systemDark?.matches ? 'dark' : 'light';
    document.documentElement.dataset.theme = preference === 'system' ? systemTheme : preference;
    document.querySelectorAll(selector).forEach(select => { select.value = preference; });
  }

  readPreference();
  applyTheme();
  document.addEventListener('DOMContentLoaded', applyTheme, { once: true });
  document.addEventListener('change', event => {
    if (!event.target.matches?.(selector)) return;
    preference = normalize(event.target.value);
    applyTheme();
    try { window.localStorage.setItem(storageKey, preference); } catch (_) {}
  });
  systemDark?.addEventListener('change', applyTheme);
  window.addEventListener('storage', event => {
    if (event.key !== storageKey && event.key !== null) return;
    readPreference();
    applyTheme();
  });
  window.addEventListener('pageshow', event => {
    if (!event.persisted) return;
    readPreference();
    applyTheme();
  });
})();
