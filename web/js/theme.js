(function () {
  var key = 'cinevault-theme';
  var theme = 'dark';
  try {
    var saved = localStorage.getItem(key);
    if (saved === 'light' || saved === 'dark') theme = saved;
  } catch (ignored) {}
  document.documentElement.dataset.theme = theme;
  var meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.content = theme === 'light' ? '#f3f6fb' : '#0c111b';
})();
