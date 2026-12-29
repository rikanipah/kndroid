// 在构建第一帧之前应用已保存的主题，不等待离线库和排程引擎初始化。
(() => {
  const body = document.body;
  if (!window.KasaneriNative && location.protocol !== 'file:') {
    delete body.dataset.env;
    body.dataset.frame = 'phone';
  }
  const root = document.documentElement;
  body.dataset.theme = 'dark';
  if (root) {
    root.dataset.theme = 'dark';
    if (body.dataset.env) root.dataset.env = body.dataset.env;
  }
  try {
    const prefs = JSON.parse(localStorage.getItem('kn.localPrefs.v1') || 'null');
    if (prefs?.theme === 'light' || (prefs?.theme === 'system' &&
        (window.KasaneriAppearance?.isLight() ?? window.matchMedia?.('(prefers-color-scheme: light)').matches))) {
      body.dataset.theme = 'light';
      if (root) root.dataset.theme = 'light';
    }
  } catch { /* 无偏好或存储受限时沿用深色。 */ }
})();
