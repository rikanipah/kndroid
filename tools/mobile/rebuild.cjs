// 在空目录中使用对应桌面源码重建离线引擎。
const fs = require('node:fs');
const { createHash } = require('node:crypto');

const { createRequire } = require('node:module');
const { join, resolve } = require('node:path');

if (fs.existsSync('mobile') || fs.existsSync('src') || fs.existsSync('tsconfig.json')) throw Error('请使用空目录');
fs.mkdirSync('mobile');
if (!process.argv[2]) throw Error('请提供桌面源码目录。');
const desktop = resolve(process.argv[2]);
const requireLocal = createRequire(join(desktop, 'package.json'));
const esbuild = requireLocal('esbuild');
const inputs = require('./shared-inputs.json');
for (const [file, expected] of Object.entries(inputs)) {
  const content = fs.readFileSync(join(desktop, file), 'utf8').replace(/\r\n/g, '\n');
  if (createHash('sha256').update(content).digest('hex') !== expected) {
    throw Error('桌面排程依赖已变化，请复核后更新清单和对照测试。' + file);
  }
  fs.mkdirSync(resolve(file, '..'), { recursive: true });
  fs.writeFileSync(file, content);
}
for (const name of fs.readdirSync(join(__dirname, 'engine'))) {
  if (name.endsWith('.ts')) fs.copyFileSync(join(__dirname, 'engine', name), join('mobile', name));
}
fs.writeFileSync('tsconfig.json', JSON.stringify({ compilerOptions: { strict: true, target: 'ES2022' } }));
esbuild.buildSync({
  entryPoints: ['mobile/offline-engine-entry.ts'],
  outfile: 'mobile/web/offline-engine.js',
  nodePaths: [join(desktop, 'node_modules')],
  bundle: true,
  format: 'iife',
  target: ['chrome100'],
  minify: true,
});
