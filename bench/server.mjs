// Minimal static server for the benchmark page: bench/index.html and the
// shadow-cljs :bench build output in target/bench/js. bench/run.mjs imports
// serve() to run the page headless.
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(import.meta.dirname, '..');
const mainJs = path.join(root, 'target/bench/js/main.js');
const types = { '.html': 'text/html', '.js': 'text/javascript', '.map': 'application/json' };

// Resolves to the listening server; port 0 picks a free port
// (server.address().port).
export function serve(port) {
  if (!fs.existsSync(mainJs)) {
    throw new Error(`${mainJs} not found. Build it first: npm run bench:build`);
  }
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://localhost').pathname;
    const file = url === '/'
      ? path.join(root, 'bench/index.html')
      : url.startsWith('/js/')
        ? path.join(root, 'target/bench', path.normalize(url))
        : null;
    if (!file || !file.startsWith(root)) {
      res.writeHead(404).end();
      return;
    }
    fs.readFile(file, (err, data) => {
      if (err) {
        res.writeHead(404).end();
      } else {
        res.writeHead(200, { 'Content-Type': types[path.extname(file)] || 'application/octet-stream' });
        res.end(data);
      }
    });
  });
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, '127.0.0.1', () => resolve(server));
  });
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  try {
    const server = await serve(Number(process.env.PORT || 8092));
    console.log(`Benchmark page on http://127.0.0.1:${server.address().port}`);
  } catch (e) {
    console.error(e.message);
    process.exit(1);
  }
}
