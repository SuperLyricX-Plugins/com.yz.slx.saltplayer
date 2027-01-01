# 椒盐音乐 SuperLyricX 插件 (`com.yz.slx.saltplayer`)

基于 [SuperLyricX Plugin API](https://github.com/HChenX/SuperLyricX) 与 [SuperLyricX-Plugin-Template](https://github.com/HChenX/SuperLyricX-Plugin-Template) 构建的椒盐音乐（`com.salt.music`）歌词插件，歌词获取方式移植自 SuperLyric 的 Salt 提供者。

## 歌词获取方式

| 步骤 | 实现位置 | 说明 |
|---|---|---|
| 定位歌词文档类 | `SaltAnchors.kt` | DexKit 按 `toString` 锚点 `LyricsDocument(sourceText=` 查找可能被混淆的 `LyricsDocument`，结果按应用版本缓存 |
| 读取原始歌词 | `SaltAnchors.kt` | Hook `com.salt.music.service.MusicController` 的 `(LyricsDocument, String) void` 歌词设置入口，反射读取 `sourceText` 字段（单字段直接取；多字段先按字段名 `sourceText`，否则按 `toString` 锚点惰性匹配） |
| 获取真实曲目信息 | `SaltAnchors.kt` | 以宿主自身的当前曲目 `StateFlow<Song?>` 为准（按结构在 `MusicController` 静态字段中定位，Hook 其 setter/compare-and-set，每次真实切歌都会回调）；`MusicController` 中 `static void (..., Song, long, long, Long, ...)` 回调作为提前通知保留。字段从 `com.salt.music.data.entry.Song` 读取 `getId/getTitle/getArtist/getAlbum/getDuration`，标题/歌手/专辑会去掉 BOM（U+FEFF/U+FFFE）等不可见字符与首尾空白，空白或仅由 `?`/`？` 组成的标题视为缺失 |
| 提交歌词 | `SaltPlayerAppHookPlugin.kt` | 切歌时 `holdTrack` 短暂挂起核心；收到 `sourceText` 后在后台用宿主解析器解析（`LyricFormatHint.AUTO`），以清洗后的真实 `Song` 元数据 `submitLyric`；歌词到达时若缓存未命中，会读当前曲目 StateFlow 兜底（歌曲 id 必须一致）；标题仍缺失或为 `?`/`？` 占位时，从当前歌词文档的非占位 `[ti:]` 或与已知歌手匹配的首行“曲名 - 歌手/歌手 - 曲名”兜底（无法判定顺序时不猜），仍不可用则留空，避免把 `[ti:？]` 当作曲名展示 |
| 回退核心 | `SaltPlayerAppHookPlugin.kt` | 解析失败或提交重试耗尽时 `releaseToCore`，附带清洗后的 `TrackOverride`，避免被蓝牙歌词污染的 `MediaMetadata` 影响核心在线搜索 |

椒盐音乐开启蓝牙歌词后会把 `MediaMetadata` 的标题/歌手写成当前歌词行或 `歌手 - 曲名`，因此插件不使用宿主媒体元数据，而是始终以 `Song` 字段为准。

## 设置项

| key | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `fallback_to_core` | BOOLEAN | `true` | 未获取到歌词时回退 SuperLyricX 核心在线搜索与音频识别 |
| `merge_core_translation` | BOOLEAN | `false` | Hook 歌词缺少译文时调用核心在线接口并合并译文 |
| `enable_core_calibration` | BOOLEAN | `false` | 启用核心音频/蓝牙时间偏移校准 |
| `hook_hold_timeout_ms` | INT | `3500` | 切歌时挂起核心等待宿主歌词回调的最长时间（500~10000 ms） |

## 构建

```bash
./gradlew packageSlxp
```

每次发布前必须在 `CHANGELOG.md` 中添加与 `slxp-plugin-manifest.json` 中 `version` 一致的 `## [<version>]` 小节；`./gradlew packageSlxp` 会校验该小节非空，并自动将其写入 `.slxp` 内的 `changelog.md` 以及 GitHub Release 说明（`build/outputs/slxp/release-notes.md`）。

产物位于 `build/outputs/slxp/`：

- `com.yz.slx.saltplayer-v1.0.2.slxp`
- `com.yz.slx.saltplayer-v1.0.2.slxp.sha256`
- `release-notes.md`

在 SuperLyricX 中点击 **插件 -> 右上角 `+`（导入本地 `.slxp`）** 即可安装测试。

## License

[MIT License](./LICENSE)
