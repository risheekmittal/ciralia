const $ = id => document.getElementById(id);

chrome.storage.sync.get(['endpoint', 'token', 'allowlist', 'screenshots']).then(c => {
  $('endpoint').value = c.endpoint || 'https://ciralia.com/api/context';
  $('token').value = c.token || '';
  $('allowlist').value = c.allowlist || '';
  // Default on. It costs one image on a push you fired deliberately, and it is
  // the difference between "fix this" working and Ciralia asking you which one.
  $('screenshots').checked = c.screenshots !== false;
});

// Today's KV spend, so hitting the cap is visible rather than mysterious.
chrome.storage.local.get('wb').then(({ wb }) => {
  const today = new Date().toISOString().slice(0, 10);
  const used = (wb && wb.day === today) ? wb.used : 0;
  $('budget').textContent =
    `${used} of 800 writes used today` + (used >= 800 ? ' — automatic pushes paused until midnight, ⌘⇧U still works' : '');
});

$('save').addEventListener('click', async () => {
  await chrome.storage.sync.set({
    endpoint: $('endpoint').value.trim(),
    token: $('token').value.trim(),
    allowlist: $('allowlist').value.trim(),
    screenshots: $('screenshots').checked,
  });
  $('status').textContent = 'saved';
  setTimeout(() => ($('status').textContent = ''), 1500);
});
