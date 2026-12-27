'use strict';
/* Copy the shared web UI (app/) into desktop/renderer/ before run/build,
   so desktop always ships the same UI as the PWA/Android assets. */
const fs = require('fs');
const path = require('path');

const srcDir = path.join(__dirname, '..', 'app');
const dstDir = path.join(__dirname, 'renderer');
fs.mkdirSync(dstDir, { recursive: true });
for (const name of ['index.html', 'icon.png']) {
  const src = path.join(srcDir, name);
  if (fs.existsSync(src)) {
    fs.copyFileSync(src, path.join(dstDir, name));
    console.log('synced renderer/' + name);
  } else {
    console.warn('missing ' + src + ' — keeping existing renderer/' + name);
  }
}
