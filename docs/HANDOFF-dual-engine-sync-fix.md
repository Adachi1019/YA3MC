# 双引擎播放状态串歌修复交接单（QQ Rust Core vs 网易云 ExoPlayer）

## 0. 背景与真机证据（REDMI K90 Ultra `f1bfa38e`）

- 复现版本：`org.yaqmc.android` `0.2.1-native-perf`（对应当前仓库未提交工作区）
- 复现现象（2026-12-24 12:46–12:49）：
  - **扬声器实际声音 & YAQMC 底部播放器**：网易云 **《那个女孩》**（`陶喆 / 卢广仲`）
  - **系统 `MediaSession`、`MediaStyle` 通知、超级岛**：全部显示 QQ 音乐 **《千里之外》**（`周杰伦, 费玉清`），且 `positionMs` 随播放持续推进
  - `dumpsys audio` 显示 `org.yaqmc.android` 同时存在两个 `AudioTrack` 实例（`piid:19839` 12:45:18 启动后暂停；`piid:19847` 12:45:21 启动并持续播放）
  - `library.sqlite3` 中 `queue_state` 在 `12:45:21` 切到 QQ 音乐队列（`QUEUE[0]=千里之外`）
- 已排除 HyperLyrics / `YaqmcHooks`：它是只读 Hook，不修改 `CorePlayer` / `MediaSession` / `Notification`。问题完全在 `YAQMC-Android` 内部。

---

## 1. 在当前工作区确认的根因

### 根因 A：`CorePlayer.kt` 线程竞态 + 缺失引擎身份隔离（高优）
对比 [NativeViewModel.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/nativeui/NativeViewModel.kt#L297-L321) 和 [CorePlayer.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/CorePlayer.kt#L255-L309)：
- `NativeViewModel.acceptPlayer()` 已经记录了 `lastPlayerEngine` 和 `switchedEngine`，所以 UI 底部播放器显示的是正确的《那个女孩》。
- 但 `CorePlayer.kt` 有三处漏洞：
  1. **线程切换前过滤、进 `handler.post` 后不复核**（第 256–294 行）：在快照来源线程检查 `CoreManager.externalPositionProvider?.invoke() != null`，然后在非同步状态下读写 `lastNeteaseQueueVersion` / `lastNeteaseQueueIndex` / `lastNeteaseQueueDuration`，最后才 `handler.post { ... }` 覆盖 `playlist`、`currentIndex`、`positionMs`。切换瞬间迟到或排队的旧引擎快照会在主线程直接覆写新引擎的 `playlist`。
  2. **没有记录 `playlist` 所属引擎与代际号**：`lastNeteaseQueueVersion` 等缓存字段没有绑定 `engine` + `engineGeneration`，也不在主线程维护。
  3. **`getState()` 无条件混用时钟**（第 71–72 行）：
     ```kotlin
     val currentPos = CoreManager.externalPositionProvider?.invoke()
         ?: CoreManager.audioBackend?.currentPositionMs ?: positionMs
     ```
     不检查当前 `playlist` 属于哪个引擎，直接把网易云的实时 `positionMs` 拼到了 QQ 音乐的《千里之外》元数据上。

### 根因 B：切引擎非原子操作，可能出现双声轨竞态（高优）
在 [NeteaseAudioPlayer.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/netease/NeteaseAudioPlayer.kt#L240-L263)：
- `playTracks()` 异步发 `CoreManager.invokeNativeDirect("player_pause")`，紧接着设置 `entries`、`markQueueDirty()`、`active = true` 并 `emitSnapshot()`。
- 没有原子代际号（`engineGeneration`），也没有在 [ExoAudioBackend.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/ExoAudioBackend.kt) 拦住切换后迟到的 `audioPlay()`。

### 顺带确认的 3 个小问题（建议一并修掉）
1. **多歌手分隔符不一致** — [LyriconOutput.kt:230-231](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/LyriconOutput.kt#L230-L231)
   - `CorePlayer` 写 `METADATA_KEY_ARTIST` 用 `", "`（如 `周杰伦, 潘儿`），而 `LyriconOutput.kt` 用 `" / "`，会导致 HyperLyrics / Lyricon 对合唱曲目校验失败丢歌词。改为 `joinToString(", ")`。
2. **内置 `LyriconOutput` 在网易云播放时读错进度** — [LyriconOutput.kt:339-340](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/LyriconOutput.kt#L339-L340)
   - 当前写死读 `CoreManager.audioBackend?.currentPositionForUiMs() ?: snapshot.optLong("positionMs")`。因为 `CoreManager.initialize()` 后 `audioBackend` 永远非空，网易云播放时会拿 QQ 音乐的旧位置。改为按 `snapshot.optString("engine")` 优先读 `CoreManager.externalPositionProvider?.invoke()`。
3. **内置 `LyriconOutput` 提前量与重连** — [LyriconOutput.kt:362](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/LyriconOutput.kt#L362)
   - `DISPLAY_LEAD_MS = 400L` 硬编码提前 400ms，建议改 `0L` 或可配置；并在 `onConnected` / `onReconnected` 时重推当前歌曲/歌词 + `PlaybackState`（避免只 `repushState()`）。
4. （可选检查）`NeteaseClient.kt` 若使用 `wordRegex = Regex("\\((\\d+),(\\d+),\\d+\\)([^(]*)")`，歌词里出现字面 `(` 会被截断，建议按下一个 `\(\d+,\d+,\d+\)` 边界切分。

---

## 2. 具体修改方案

### 1) `CoreManager.kt` 增加显式引擎归属与单调代际号
位置：[CoreManager.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/core/CoreManager.kt)

```kotlin
enum class PlaybackEngine(val wireName: String) {
    RUST("rust"),
    NETEASE("netease"),
}

data class EngineOwner(
    val engine: PlaybackEngine,
    val generation: Long,
)

private val engineGeneration = AtomicLong(1L)
@Volatile var activeEngineOwner: EngineOwner = EngineOwner(PlaybackEngine.RUST, 1L)
    private set

fun switchPlaybackEngine(target: PlaybackEngine): EngineOwner {
    val next = EngineOwner(target, engineGeneration.incrementAndGet())
    activeEngineOwner = next
    return next
}
```

- 在 `NativeCallbacks.audioPlay()` / `ExoAudioBackend.play()` 加守卫：若 `activeEngineOwner.engine != PlaybackEngine.RUST`，直接忽略，防止切到网易云后 Rust 异步回调又把 QQ 音轨播响。

### 2) `NeteaseAudioPlayer.kt` 使用 `switchPlaybackEngine` 并输出 `engineGeneration`
位置：[NeteaseAudioPlayer.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/netease/NeteaseAudioPlayer.kt)

- 新增 `@Volatile private var activeGeneration: Long = -1L`。
- `playTracks()` 切到网易云时（确认 `list.isNotEmpty()` 后）：
  1. 先调用 `val owner = CoreManager.switchPlaybackEngine(PlaybackEngine.NETEASE)`，记录 `activeGeneration = owner.generation`；
  2. 设 `active = true`、`entries = list`、`currentIndex = ...`、`markQueueDirty()`；
  3. 再发 `CoreManager.invokeNativeDirect("player_pause")`。
- 停用/释放网易云（`active = false` 处，例如第 331 行附近）时，调用 `CoreManager.switchPlaybackEngine(PlaybackEngine.RUST)`（若当前 owner 仍是 `NETEASE`），并重置 `activeGeneration = -1L`。
- `snapshot()` 输出 `put("engineGeneration", activeGeneration)`。
- 顺手确认 `queueVersion` 递增覆盖全部队列修改路径（当前已检查：`playTracks`、`addTrack`、`addTracks`、`playNext`、`remove`、`reorder` 均有 `markQueueDirty()`；确认不要在任何地方把 `queueVersion` 重置回 `0` 或 `-1`）。

### 3) `CorePlayer.kt` 主线程复核引擎/代际 + 缓存绑定 + 时钟隔离
位置：[CorePlayer.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/CorePlayer.kt)

1. 新增字段（仅在 `handler` 线程读写缓存字段）：
   ```kotlin
   @Volatile private var playlistEngine: String = "rust"
   @Volatile private var playlistGeneration: Long = -1L
   private var lastNeteaseQueueVersion = -1L
   private var lastNeteaseQueueIndex = -1
   private var lastNeteaseQueueDuration: Long? = null
   ```
2. 把 `applySnapshotObject(state: JSONObject)` 的校验、缓存判断、`mediaItems(...)`、`playlist` 更新全部收敛到 `handler.post { ... }` 内（或在 `post` 内重新校验 `owner`）：
   - 读取 `val owner = CoreManager.activeEngineOwner`；
   - `val engine = if (state.optString("engine") == "netease") "netease" else "rust"`；
   - 若 `engine != owner.engine.wireName`，丢弃（并可打 debug log）；
   - 若 `engine == "netease"` 且 `state.has("engineGeneration")` 且 `state.optLong("engineGeneration", -1L) != owner.generation`，丢弃；
   - 计算 `nextPlaylist` 时，**只有**当 `engine == "netease"` 且 `playlistEngine == "netease"` 且 `playlistGeneration == owner.generation` 且 `qVer >= 0L` 且 `qVer == lastNeteaseQueueVersion` 且 `nextIndex == lastNeteaseQueueIndex` 且 `nextDuration == lastNeteaseQueueDuration` 且 `playlist.isNotEmpty()` 时才复用旧 `playlist`；否则重建并同步更新 `playlistEngine`、`playlistGeneration`、以及 `lastNeteaseQueue*`（若切回 `rust`，清空 `lastNeteaseQueueVersion = -1L`、`lastNeteaseQueueIndex = -1`、`lastNeteaseQueueDuration = null`）。
3. `getState()` 按 `playlistEngine` 选时钟（替换第 71–72 行）：
   ```kotlin
   val currentPos = if (playlistEngine == "netease") {
       CoreManager.externalPositionProvider?.invoke() ?: positionMs
   } else {
       CoreManager.audioBackend?.currentPositionMs ?: positionMs
   }
   ```

### 4) `NativeViewModel.kt` 同步对齐 `activeEngineOwner`
位置：[NativeViewModel.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/nativeui/NativeViewModel.kt#L297-L321)

- 把 `acceptPlayer()` 的 `val neteaseActive = CoreManager.externalPositionProvider?.invoke() != null` 替换为校验 `CoreManager.activeEngineOwner`（及网易云的 `engineGeneration`），确保 UI 与 `CorePlayer` 使用同一套权威判定。

### 5) `LyriconOutput.kt` 顺手修掉 3 处问题
位置：[LyriconOutput.kt](file:///D:/antigravity%20outcome/YAQMC-Android/apps/android/nativeApp/src/main/java/org/yaqmc/android/media/LyriconOutput.kt)

- 第 231 行：`joinToString(" / ")` → `joinToString(", ")`。
- 第 339–340 行：按 `snapshot.optString("engine") == "netease"` 优先读取 `CoreManager.externalPositionProvider?.invoke()`，否则再读 `CoreManager.audioBackend?.currentPositionForUiMs()`。
- 第 362 行：`DISPLAY_LEAD_MS = 400L` 改 `0L` 或做成配置；`onConnected`/`onReconnected` 重推歌曲歌词和 `PlaybackState`。

---

## 3. 验证清单

1. **JVM 单测（`CorePlayer`）**：
   - 模拟 `rust`（《千里之外》）→ 切 `netease`（《那个女孩》）→ 再注入一条迟到的 `rust` 快照（甚至并发在 `handler` 队列里排在后面）；断言 `state.playlist`、`state.currentMediaItemIndex`、`state.contentPositionMs` 全部属于 `netease`，不发生串歌或时钟错配。
   - 模拟 `netease` → 切回 `rust`，断言 `lastNeteaseQueueVersion` 失效，新切回的 `rust` 队列正常更新。
2. **真机回归（`f1bfa38e`）**：
   - 先播放 QQ 音乐多首队列，再切网易云播放《那个女孩》，反复来回切 3 次。
   - 核对三处完全一致：YAQMC 底部播放器、`adb shell dumpsys media_session`、通知栏与超级岛；并确认 `dumpsys audio` 仅有一个活跃 `AudioTrack`。
   - 切一首合唱歌曲（如《夜的第七章》），确认多歌手歌词匹配正常。

---

## 4. 补充修复（后台进度冻结导致灵动岛/歌词卡住）

在 `0.2.1-native-perf` 中，`CoreManager.isForeground == false` 时两个引擎都暂停了定时轮询，导致后台期间 `MediaSession` 与歌词端读到旧缓存 `positionMs`：

- `NeteaseAudioPlayer.kt`：增加 `lastPositionSampleElapsedMs` / `recordPositionMs()`；`currentPositionOrNull()` 在主线程直读 `exoPlayer.currentPosition`、后台线程按 `elapsedRealtime()` 外推；`pause()` / `STATE_READY` 同步刷新 `positionMs`；`snapshot()` 输出实时位置；切后台调 `syncPositionNow()` 刷一次锚点。
- `CorePlayer.kt`：`getState()` 在主线程直读 `audioBackend.currentPositionForUiMs()` 而非缓存 `currentPositionMs`。
- `ExoAudioBackend.kt` / `CoreManager.kt` / `NeteaseRuntime.kt`：增加 `syncPositionNow()`，切后台时立即刷一次实时位置锚点。

