# 无歌词时跳转 Lyrico 搜词并回显 —— 设计方案

> 设计：gemini-4-neon（Gemini Web，effort high）；实现：gpt-6.2-sol（effort high）。
> 边界：只改 `neutron-lyric-hook`，不动 `Lyrico-master`。

## 1. 目标与用户路径

当前歌曲没有歌词时：

1. 我们的歌词浮层显示「此歌暂无歌词」占位；
2. 点击占位 → 打开 Lyrico（`com.lonx.lyrico`）当前歌曲的「编辑标签」页，页内即「元数据搜索」；
3. 用户在 Lyrico 里选择歌词并应用，点保存（Lyrico 会把 `LYRICS` 标签写进音频文件）；
4. 返回 Neutron → 浮层自动重新解析并显示刚写入的歌词。

## 2. 关键事实

- Neutron 侧已有 `LyricoLauncher`：`openSongTags` 通过 `TrackCatalog.findAudioFilePathByGuid` 拿到文件路径，再用 `resolveAudioUri` 映射为 MediaStore `content://media/external/audio/media/<id>`（未索引时用 `MediaScannerConnection` 兜底），最后 `ACTION_VIEW` + `FLAG_GRANT_READ_URI_PERMISSION` 拉起 Lyrico 编辑页。
- 歌词解析顺序（`LyricResolver`）：同目录侧车文件 → 内嵌标签（`EmbeddedLyricsReader`，basePriority 40，支持 m4a/flac/mp3 的 ©lyr / LYRICS / USLT）→ Neutron DB（30）→ Lyricon 本地提供者。内嵌优先于数据库，写入文件后重新解析即可读到。
- 解析入口 `PlaybackStateStore.loadLyricsAsync` 只在切歌时触发，因此需要「返回后刷新」。
- 无歌词占位 `emptyStateView`（`LyricOverlayController`）原本 `isClickable=true` 但未绑事件。

## 3. 实现结构

### 3.1 LyricoLauncher

- `openSongTags` 与新增 `openLyricsSearchEditor(context, snapshot)` 共用内部 `openSongEditor(context, snapshot, forLyricsSearch)`。
- `forLyricsSearch=true` 时：
  - 启动前 Toast「在 Lyrico 中搜索歌词并保存，返回即可显示」；
  - 启动成功后调用 `PlaybackStateStore.markLyricsForRefreshAfterExternalEdit(guid, title)` 记录待刷新请求。
- 解析失败（找不到文件）或 Lyrico 未安装时保持原有 Toast 提示，不崩溃。

### 3.2 PlaybackStateStore

- `ExternalLyricsEdit(guid, title, launchedAtMs)`，10 分钟 TTL（`EXTERNAL_LYRICS_EDIT_TTL_MS`）。
- `markLyricsForRefreshAfterExternalEdit(guid, title)`：在 `snapshotLock` 内记录请求。
- `refreshLyricsAfterExternalEditIfNeeded()`（由 `LyricOverlayController.onResume` 调用）：
  - 无请求或已过期 → 清请求并返回；
  - guid/title 与当前快照不符 → 返回；
  - 当前歌词不是空/占位（`LyricResolver.isPlaceholderLyrics`）→ 只消费请求、不覆盖；
  - 否则递增 `lyricResolveGen`，后台 `resolveLyricsAsync(..., onlyIfMissing = true)` 重新解析并发布。
- 代次号 `lyricResolveGen` 保证与 `loadLyricsAsync`、切歌等并发解析互不覆盖；`onlyIfMissing` 在发布前再校验一次歌词仍为空。

### 3.3 LyricOverlayController

- `emptyStateView.setOnClickListener { LyricoLauncher.openLyricsSearchEditor(activity, currentSnapshot) }`。
- `onResume()` 在 `PlaybackStateStore.syncFromService()` 之后调用 `refreshLyricsAfterExternalEditIfNeeded()`。

## 4. 风险与边界

| 风险 | 处理 |
| --- | --- |
| MediaStore 未索引新文件 | `resolveAudioUri` 已带 `MediaScannerConnection.scanFile` 兜底；仍失败则 Toast |
| 写文件权限（MIUI） | Lyrico 自己处理 `RecoverableSecurityException` 授权弹窗 |
| 正在播放时外部改标签 | 只改标签不影响播放；返回后重新解析 |
| 覆盖已有优质歌词 | 仅在歌词为空/占位时自动覆盖 |
| Neutron 进程重启 | 待刷新请求保存在进程内，重启后丢失（可接受；用户重新进入即可） |
| Neutron 无法按 GUID 定位文件 | 现有解析器读不到新标签，属既有能力边界 |
| Lyrico 侧两步操作 | 选歌词后还需点保存；启动前 Toast 已提示 |

## 5. 实机验证结果（8PKNFEYPXGUCNJW4，release 包）

- 占位显示与点击跳转：通过。点击「此歌暂无歌词」后 Lyrico 打开当前曲目的编辑页，我们的 Toast 正常出现。
- 写入：通过。测试用曲目为自造无歌词 m4a，元数据搜索无结果，按退化方案在 Lyrico 歌词框手动填写并保存；`AudioTagWriter` 日志显示 `LYRIC / LYRICS / LYRICSENG / UNSYNCED LYRICS` 写入，ffprobe 复核文件标签含 lyrics。
- 返回回显:通过。保存后 Lyrico 自行退出，前台切回 Neutron，浮层无需操作即显示新歌词；关闭再重进浮层仍显示（来自文件重新解析）。
- 已知摩擦：Lyrico 收到外部 `ACTION_VIEW audio/*` 且未带 target 时，会先弹自家的「选择打开方式」底部弹层，按返回关闭后才露出编辑页。这是 Lyrico 侧行为（`LyricoApp.kt` 中 target == null 时的 chooser），不改 Lyrico 无法规避。
- 歌词浮层打开方式：点 Neutron 工具栏的歌词图标（约 965,136），不是点封面。

## 6. 验收标准

1. 无歌词曲目显示「此歌暂无歌词」，点击后 Lyrico 打开的是**当前歌曲**的编辑页。
2. Lyrico 中应用歌词并保存后，返回 Neutron，浮层在数秒内显示新歌词（无需切歌）。
3. 已有歌词的曲目点击占位不存在；刷新逻辑不会覆盖非空歌词。
4. 找不到文件、Lyrico 未安装时有 Toast 提示，不崩溃。
