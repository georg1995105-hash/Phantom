(() => {
  'use strict';
  const label = document.querySelector('[data-release]');
  if (!label || !window.fetch || !window.AbortController) return;
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 3500);
  fetch('https://phantom.veor.pro/download/phantom-version.json', {
    signal: controller.signal,
    cache: 'no-store',
    credentials: 'omit'
  })
    .then(response => response.ok ? response.json() : Promise.reject(new Error('Release unavailable')))
    .then(release => {
      const version = typeof release.tag_name === 'string' ? release.tag_name : '';
      if (release.channel === 'stable' && /^v\d+\.\d+\.\d+$/.test(version)) {
        label.textContent = `Официальная версия ${version.replace(/^v/, '')}`;
      }
    })
    .catch(() => { /* The static download links remain fully functional. */ })
    .finally(() => window.clearTimeout(timeout));
})();
