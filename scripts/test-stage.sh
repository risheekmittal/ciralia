#!/bin/zsh
# Runs the stage tests (stage.test.mjs) outside the Worker runtime.
# stage.js is an ES module that imports
# @cloudflare/playwright, so the tests run in a scratch dir marked as ESM with a stub browser.
set -e
HERE=${0:A:h}/..
D=$(mktemp -d)
mkdir -p $D/node_modules/@cloudflare/playwright
cp $HERE/worker/stage.js $HERE/worker/stage.test.mjs $D/
echo '{"type":"module"}' > $D/package.json
echo 'export async function launch(){throw new Error("no browser in tests")}' > $D/node_modules/@cloudflare/playwright/index.js
echo '{"name":"@cloudflare/playwright","type":"module","main":"index.js"}' > $D/node_modules/@cloudflare/playwright/package.json
cd $D && node --test stage.test.mjs
