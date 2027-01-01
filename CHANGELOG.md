# 更新日志

每次发布前必须在 `CHANGELOG.md` 中添加与 `slxp-plugin-manifest.json` 中 `version` 一致的非空 `## [<version>]` 小节。
`./gradlew packageSlxp` 会将该小节自动写入 `.slxp` 内的 `changelog.md` 以及 GitHub Release 说明（`build/outputs/slxp/release-notes.md`）。

## [1.0.2] - 2027-01-01

- 修复曲名显示为“?”的问题：读取 `Song` 元数据时清除 BOM（U+FEFF/U+FFFE）与零宽等不可见字符，并过滤纯空白或 `?`/`？` 占位符标题（例如 ID3v2.3 标签带双重 BOM 的 `TIT2` 与歌词占位 `[ti:？]`）。
- 标题缺失或仍为占位符时，仅从当前曲目歌词文档的非占位 `[ti:]` 或与已知歌手匹配的首行“曲名 - 歌手/歌手 - 曲名”兜底（支持多歌手分隔，顺序无法判定时不猜），仍不可用则留空，不回退到上一首曲目或宿主 `MediaMetadata`。
- 歌手、专辑、时长读取与 Hook 歌词提交、`releaseToCore`/`TrackOverride` 回退核心流程保持兼容。

## [1.0.1] - 2026-12-30

- 改为 Hook 椒盐音乐当前曲目 `StateFlow<Song?>` 的写入方法作为权威的切歌信号，不再依赖可能被丢弃的 `MusicController` 歌曲回调。
- 歌词到达但曲目 id 未命中缓存时，改用当前曲目 StateFlow 兜底，避免复用上一首的元数据。

## [1.0.0] - 2026-12-30

- 首次发布：Hook 椒盐音乐的原始歌词文本，并以干净的 `Song` 元数据提交歌词，支持回退核心、自动挂起策略及官方应用图标。
