# 安卓离线排程与界面

独立仓的 tools/mobile/engine 存放离线引擎源码。复习、待办、先修和留存分别由 offline-review.ts、offline-todo.ts、offline-prerequisites.ts 和 offline-retention.ts 处理。offline-engine-entry.ts 连接原生快照与操作队列。复习和待办各用一对提交及撤销接口，须与 app/src/main/java/com/incremental/reading 下的 MainActivity.kt、Db.kt 一起更新。

kndroid 0.2.0 尚未与桌面端对齐。构建使用 Android SDK 37 和 Gradle Wrapper。

## 排程对照

将环境变量 `KASANERI_DESKTOP` 设为已执行 `npm ci` 的 [Kasaneri 0.10.0](https://github.com/rikanipah/kasaneri/tree/v0.10.0) 源码目录。在安卓仓根目录运行 `node --require ./tests/preload-rust-core.cjs --test tests/*.test.cjs tests/desktop/*.test.mjs`（原生核心位于桌面仓的 `native/` 目录，或通过 `KASANERI_CORE_PATH` 指定）。

## 重建离线引擎

在空目录中运行 `node <安卓仓>/tools/mobile/rebuild.cjs <桌面仓>`，结果为 `mobile/web/offline-engine.js`。
