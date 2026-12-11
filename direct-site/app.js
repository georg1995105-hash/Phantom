(() => {
  'use strict';
  const labels = document.querySelectorAll('[data-release]');
  if (!labels.length || !window.fetch || !window.AbortController) return;
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 8000);
  fetch('/download/phantom-version.json', {
    signal: controller.signal,
    cache: 'no-store',
    credentials: 'omit'
  })
    .then(response => response.ok ? response.json() : Promise.reject(new Error('Release unavailable')))
    .then(release => {
      if (!release || release.channel !== 'stable' ||
          typeof release.tag_name !== 'string' || !/^v\d+\.\d+\.\d+$/.test(release.tag_name) ||
          release.version !== release.tag_name.slice(1) ||
          !Number.isSafeInteger(release.size) || release.size <= 0 || release.size >= 250 * 1024 * 1024 ||
          typeof release.sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(release.sha256)) return;
      const size = (release.size / 1000000).toLocaleString('ru-RU', {maximumFractionDigits: 1});
      for (const label of labels) label.textContent = `Версия ${release.version} · ${size} МБ`;
    })
    .catch(() => { /* Neutral labels and static official APK links remain usable. */ })
    .finally(() => window.clearTimeout(timeout));
})();
