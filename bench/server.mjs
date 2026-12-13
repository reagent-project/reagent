// Minimal static server for the benchmark page: bench/index.html and the
// shadow-cljs :bench build output in target/bench/js.
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const root = path.resolve(import.meta.dirname, '..');
const port = Number(process.env.PORT || 8092);
const mainJs = path.join(root, 'target/bench/js/main.js');
if (!fs.existsSync(mainJs)) {
  console.error(`${mainJs} not found. Build it first: npx shadow-cljs release bench (or npm run bench)`);
  process.exit(1);
}
const types = { '.html': 'text/html', '.js': 'text/javascript', '.map': 'application/json' };

http.createServer((req, res) => {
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
}).listen(port, '127.0.0.1', () => console.log(`Benchmark page on http://127.0.0.1:${port}`));
