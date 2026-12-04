(() => {
  'use strict';
  const label = document.querySelector('[data-release]');
  if (!label || !window.fetch || !window.AbortController) return;
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 3500);
  fetch('https://api.github.com/repos/georg1995105-hash/Phantom/releases/latest', {
    signal: controller.signal,
    headers: { Accept: 'application/vnd.github+json' },
    credentials: 'omit'
  })
    .then(response => response.ok ? response.json() : Promise.reject(new Error('Release unavailable')))
    .then(release => {
      const version = typeof release.tag_name === 'string' ? release.tag_name : '';
      if (!release.draft && !release.prerelease && /^v?\d+(?:\.\d+){1,3}(?:[-+][\w.-]+)?$/.test(version)) {
        label.textContent = `Официальная версия ${version.replace(/^v/, '')}`;
      }
    })
    .catch(() => { /* The static download links remain fully functional. */ })
    .finally(() => window.clearTimeout(timeout));
})();
