(function () {
  try {
    var root = document.documentElement;
    var raw = localStorage.getItem('yolk.theme.v1');
    var prefs = raw ? JSON.parse(raw) : {};
    var theme = prefs.theme === 'light' || prefs.theme === 'dark' || prefs.theme === 'system' ? prefs.theme : 'system';
    var oled = Boolean(prefs.oledDark);
    var accent = ['emerald', 'blue', 'violet', 'amber'].indexOf(prefs.accent) >= 0 ? prefs.accent : 'emerald';
    var font = prefs.uiFont === 'atkinson' ? 'atkinson' : 'default';
    var locale = prefs.locale === 'en' ? 'en' : 'fr';

    var prefersDark = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
    var resolved = theme === 'system' ? (prefersDark ? 'dark' : 'light') : theme;
    var surface = resolved === 'dark' ? (oled ? 'oled' : 'dark') : 'light';

    root.setAttribute('data-theme', surface);
    root.setAttribute('data-accent', accent);
    root.setAttribute('data-font', font);
    root.setAttribute('lang', locale);
    root.classList.toggle('dark', resolved === 'dark');
  } catch (_) {
    document.documentElement.setAttribute('data-theme', 'light');
    document.documentElement.setAttribute('data-accent', 'emerald');
  }
})();
