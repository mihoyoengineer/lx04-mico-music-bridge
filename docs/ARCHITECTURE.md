# 架构与关键算法

本文描述 v8.9.15 快照的设计。它是逆向改造记录，不是小米官方接口文档；所有类名/方法名以 LX04 App `2.31.12` 的 DEX 为准。具体测试曲目、歌手与个人收听记录不在公开文档范围内。

## 1. 运行位置与钩子

`LxHook` 位于 `classes7.dex`，与 QuickJS 的 Java wrapper/JNI 一起加载进 `com.xiaomi.micolauncher` 进程。`classes3.dex`、`classes4.dex` 只做少量入口补丁，把控制流交给 `LxHook`：

| 位置 | 作用 |
|---|---|
| 播放控制链路（播放器/列表控制器） | 拦截原始播放 URL；把音频源改为重新解析后的直链；在 `sendMetadata` 前回写显示元数据 |
| `LrcCache.getLrcRow`（classes4） | 先查 `LxHook.getLrcText(audioId)` 预取缓存；命中则解析成 `LrcRow` 列表，否则走原逻辑 |
| `InstructionCapabilityImpl.e(Instruction)`（classes3） | 云端 `SpeechSynthesizer.Speak` 文本最早到达点，调用 `LxHook.handleEarlyTts(instruction)` |
| `SpeechSynthesizerSpeakOperation.onProcess`（classes3） | 旧 `isAdTts` 扩展为 `needsTtsRewrite`，并兜底调用 `handleEarlyTtsText(text)`；坏文本仍返回 `STATE_SUCCESS` 并 `onTtsPlayEnd`，保证指令队列不卡住 |
| `AsrTtsCard.onTtsRequest/onTtsContent`（classes4） | 显示的语音气泡文本也经 `LxHook.sanitizeTtsText` |

补丁脚本依赖从原始 APK 拆出的 smali 树并包含对系统代码的定位逻辑，因此仓库只保留说明、Java 源码和通用工具，不包含 smali 树、patcher 脚本或原始系统文件。

## 2. 音源沙箱桥接

- 启动时把用户自行导入的 LX 音源脚本（设备路径 `/system/app/MicoLauncher/lx/source_star.js`）交给 QuickJS 求值，等待脚本的 `inited` 事件后 `apiReady=true`。
- `callLx(source, action, type, musicInfo, ...)` 通过 handler 向 JS 线程发送请求，用 `FutureHolder` + `CountDownLatch` 等待结果；超时受总解析预算和切歌取消约束。
- 沙箱不下载音频到本地转发：它调用音源脚本的 `musicUrl` 等动作拿到候选直链，再通过 `probePlayableUrl`（Range 0-63，检查 HTTP 200/206、音频魔数/MIME、最小体积）确认是可用音频，然后交给系统播放器。
- 由于直链带时效签名，不缓存音频本身，只缓存解析结果与元数据；缓存键带代际前缀，过期后重新解析。

## 3. 解析流程（`resolveWithCache` / `findBestKuwo`）

### 3.1 输入

上游元数据 `Meta{title, artist, duration, audioId, cpOrigin, ...}`。常见脏输入类型：

- 上游把同名但不同歌手的另一首歌当作结果；
- 上游返回翻唱、翻奏、现场版或试听片段；
- 上游缺少歌手、歌手名为非规范写法，或对唱顺序/简称不同；
- 标题含本地译名、括号别名或不同数字写法。

### 3.2 候选查询

`findBestKuwo` 用酷我搜索接口（`search.kuwo.cn`，`ft=music`，JSON `abslist`）构建候选池：

1. `bareTitleOf(tT)`（去括号）；
2. 若标题含阿拉伯数字，再查 `toChineseDigits(bareT)`（阿拉伯数字逐位转中文数字）；
3. `tT + " " + tA`（原始标题 + 原始歌手）。

前 1~2 个纯歌名查询的排名存入 `plainRank`；每条候选记录 `rid/name/art/dur/album/albumId/cover`（封面从 `web_albumpic_short` 换成 500px 清晰图）。

### 3.3 标题与版本

- `normalizeTitle`：去空格、转小写、统一全/半角括号。
- `sameTitleAliasSet`：把标题拆成“去括号主标题 + 每个括号内别名”的集合（小写、去空白/点/横线）。集合相等且至少 2 部分才算双语别名，可识别英文名与本地译名在括号内外换序的写法；带 Live/巡演/伴奏/翻唱等后缀的集合不同，不算。
- `looseTitleKey`：去括号后把中文数字转阿拉伯数字、末尾两位数字归一成 `19xx`；用于裸标题比较、`rootTitleOf` 与 canonical 同分，解决同一数字标题的不同写法。
- `titleMatchOk`：精确相等、双语别名集合、或裸标题相等且未引入原标题没有的翻唱/伴奏/片段/Remix/Live 标记。
- `versionSignature` / `hasUnwantedVersion`：`live/dj/remix/cover/伴奏/片段/女生版/走心版…` 等版本词，用于扣分和 canonical 过滤。
- `isDerivativeVersionTitle`：上游条目带 `(live`、`live版`、`现场`、`演唱会`、`钢琴`、`纯音乐`、`伴奏`、`演奏`、`翻唱`、`cover`、`片段`、`试听`、`串烧`、`吉他`、`电音`、`烟嗓`、`dj版` 时视为衍生版：
  - `explicitVersion = hasExplicitVersion(tT) && !metaDerivative`，衍生版不会阻止 canonical 回退；
  - 同时纳入 `coverTarget`，优先回到正主原唱。
  - 女生版/女声版/Remix/走心版不在衍生列表，仍尊重原条目；同歌手的 Live 因歌手相同也不会被覆盖。

### 3.4 最佳候选评分（`best`）

对满足标题/版本/时长（偏差在 0.65~1.5 倍）的候选：

```text
40 基础分
+15 同根标题或双语别名
+30 normalizeTitle 完全相等或双语别名
-25 缺少上游标题中的版本标记
-5  多出上游没有的版本标记
+40/+35/+20/-15 歌手匹配（完全/分隔符拆分多歌手/包含/-不匹配）
+25/+15/-20/-30/-45/-60 时长差（≤2/≤5/≤10/≤15/≤30/更大）
+20/+12/+8/+5/+3/+2 纯歌名搜索排名 0~5
```

时长只作辅助：当上游元数据本身来自另一个同名条目时，过大的时长偏差会抵消“歌手名相同”的虚高分。

### 3.5 正主 canonical 与覆盖规则

`pickCanonicalOriginal` 只从**纯歌名搜索结果**里挑“大众正主”：标题匹配、无额外版本、时长 60~600s、有歌手；分数包含精确/别名、排名（第 0 名 +100）、时长 ≥100s +15、同歌手在纯歌名 top12 的条目数 ×6（最多 36，对唱顺序无关）。

`canonicalArtistHits` 统计 canonical 所在榜首前 9 名内、同主标题且同歌手的干净条目数；`strongCanonical = hits >= 4`（v8.9.14 起；此前为 ≥3）。

最终覆盖条件：

```text
best=null 或 canonical 与 best 歌手不同
且 非显式版本（衍生版本除外）
且 ( strongCanonical || coverTarget || !artistCleanTop )
→ 返回 canonical
否则保留 best
```

- `coverTarget`：best 是 DJ/翻唱/伴奏/纯音乐/Remix 等，**或**上游原始标题本身是衍生版本（`metaDerivative`）。
- `artistCleanTop = artistInPlainCleanTop(best.artist, maxRank=4)`：best 的歌手是否在纯歌名结果前 4 名里以干净标题出现。

设计意图（按场景归纳，不列具体曲目）：

| 场景 | 关键信号 | 行为 |
|---|---|---|
| 上游返回明显翻唱/翻奏/现场版 | 衍生版本标记或 coverTarget | 回退正主原唱 |
| 翻唱歌手在纯歌名 top 结果里刷了多条同名条目 | canonical 歌手同歌手同名条目 ≥4 | 用正主替换 |
| 原唱歌手或明确点名的版本本身在纯歌名干净前列（top4） | best=artistCleanTop 且 canonical 仅为弱榜首（<4 条） | 保留 best，避免被更热门的翻唱覆盖 |
| 上游给的是圈外/小众版本，不在纯歌名干净前列 | `!artistCleanTop` | 回到纯歌名榜首 canonical |
| 指定风格版本（女生版/Remix/走心版）或同歌手 Live | 非衍生标记 / 同歌手 | 保留原条目版本 |

这套规则是多次真实案例调出的经验模型，不是语义理解；不同场景之间存在取舍。

### 3.6 取链顺序与失败

1. 酷我元数据纠偏（以上）。
2. QQ 精确搜索 → `tx musicUrl` 320k/128k；QQ socket 超时后 10 分钟内跳过。
3. 用纠偏后的酷我 `rid` 走 `kw musicUrl` 320k/128k（主通道）。
4. 酷狗（`kg`）干净匹配；5. 咪咕（`mg`）。
6. 不再用其他平台做末位兜底；全部失败抛出“未找到该曲完整音源”异常，拒绝回退到试听/翻唱链接。

每次取链均做可播放探测。正常解析预算 15s，`resolveTest` 20s；`playSeq` 递增与 `deadline` 让旧解析快速 `ResolveAbort`。

## 4. 元数据与歌词回写

- `applyResolvedDisplay(controller, requested)`：在 `sendMetadata()` 前找到 `trackDataList` 中 `audioID == requested.audioId` 的条目（否则按标题，再否则当前索引），写入 `title/artist/album/albumId/cpAlbumId/cover`。`PlayingData.from(TrackData)` 使用 `cpAlbumId` 作为 `albumGlobalID`，从而让主播放页的标题、歌手、专辑、封面与解析结果一致。
- `prefetchLyrics` 在后台解析线程执行（酷我 LRC 优先，酷狗 KRC 兜底），存入 `LrcCache`。
- 主线程 `LrcCache.getLrcRow` 只读缓存，命中则 `LrcCache.a(String)` 解析为行列表并 `Observable.just(rows)`；未命中走原始取词逻辑。**不能**在 `subscribeOn` 里做网络或返回 `Observable.just(null)`（早期版本崩溃的根因）。

## 5. 云端语音回复（TTS）时序

1. 云端响应先到 `InstructionCapabilityImpl.e`：`SpeechSynthesizer.Speak.text` 通过 `handleEarlyTts` 反射取 `payload.getText()` 交给 `onSpeakTextArrived`；此时比 `StartAnswer` 音频播放早约 50ms。
2. `SpeechSynthesizerSpeakOperation.onProcess` 作为兜底，经 `handleEarlyTtsText` 去重（同一原文 5s 内只处理一次）。
3. `needsTtsRewrite(text)` 判断：命中广告/试听/会员话术，或 `sanitizeTtsText` 会改变文本。
4. 生成 `ttsGeneration` 令牌；新的正常 Speak 到达时递增令牌，取消未执行的替换。
5. 在主 Handler 上：立即静音 + 50/120/220/360ms 再静音（`SpeechManager.muteTts()` → `TtsPcmPlayer.mute()`，覆盖 AudioTrack 创建时机）；300ms 后反射调用 `SpeechManager.ttsRequest(cleaned)` 用同一云端声音重播短句。`nlpTtsRequest` 是追问请求（会发 `namespace=Nlp`），**不是** TTS。
6. 原 Speak 指令仍以 `STATE_SUCCESS` 结束，避免指令队列卡住。

### 文本清洗规则（`sanitizeTtsText`）

- 广告/会员/试听长句 → `cleanTts` 提取短正面回答（如“没问题”“好呀”“好，一起听…”），长度上限 36；若仍含广告词回退“没问题”。
- 去掉“好听”前的错误歌手段（`<错误歌手>好听的<歌名>` → `好听的<歌名>`）。
- 去掉句首 `好/没问题 + DJ… + 的` 中的错误歌手段。
- 去掉“一起聆听/一起听/来听/聆听/倾听/请听/收听/欣赏/播放/为你播放 + 歌手 + 的 + 歌名”中的歌手段，保护代词开头的歌名（我的/你的/我们的…）、单字+的、以及“好听”词组。

限制：云端可能先出原文再出替换结果；系统无本地 TTS 引擎，只能依赖云端 `ttsRequest`；无法进行扬声器物理声音的声学验证。

## 6. 缓存与调试钩子

- 缓存代际集中在 `CACHE_GENERATION = "v8915"`；URL 缓存键为 `CACHE_GENERATION|normalizeTitle(title)|normalizeTitle(artist)|parseDurSec(duration)|cpOrigin.trim().toLowerCase()`，同一标题/歌手的不同时长或来源不共用解析结果；磁盘文件 `/data/data/com.xiaomi.micolauncher/files/lx_url_cache.json`。
- `CACHE_TTL = 10 分钟`，`CACHE_TRUST_AGE = 2 分钟`：2 分钟内直接复用；超过 2 分钟先做 Range 探测，失效则删除并重新解析；超过 10 分钟一律重新解析。未命中/过期时重新解析，命中时打印 `Cache hit` 或 `Cache hit(disk)`（含请求 → 解析结果与年龄），与 `KW meta unified`/`KW original override` 日志可区分。
- 只接受当前代际前缀的盘缓存；重启后保留原始时间戳（不伪造新时间）。重新部署会删除磁盘缓存文件；`resolveTest` 带 `scriptPath` 会清空内存缓存；修改选版规则时必须同步升级 `CACHE_GENERATION`。
- 缓存条目包含解析后的 `title/artist/via/songId/album/albumId/cover/url/time`，回放时 `rememberCachedPick` 恢复状态并同样回写界面。`midCache` 目前只加载/保存、未参与 QQ mid 解析。
- 调试触发器：shell/root 写 `/data/local/tmp/lx_play_cmd.json`（`resolveTest`、`ttsTest`、`tracks`、`voicePlayTest` 等），结果写到 `/data/data/com.xiaomi.micolauncher/files/lx_*result.json` 与 `lx_status.json`。`scripts/qa/resolve_probe.py` 使用其中的 `resolveTest`。

## 7. 已知边界（重要）

- 启发式无法理解用户原始问句；同名/翻唱/版本偏好可能猜错。
- 缓存是错误结果的放大器：同一上游指纹若被规则判错，缓存会在 TTL 内（最多 10 分钟，重新部署前）让重复请求直接返回同一错误结果（命中耗时约 0–2ms），看起来像“每次都卡在同一个错误”。缓存命中日志可用于区分是复用旧结果还是重新解析错了；修复规则后需同步升级缓存代际。
- `strongCanonical` 门槛 4 是经验值：若另一首歌的榜首歌手确实有 ≥4 条同歌手同标题干净条目，而用户点名的是另一位版本作者，仍可能被榜首覆盖。
- 某个同名场景被固定偏向纯歌名榜首的特定版本；想听另一位歌手的版本时，当前规则可能仍给榜首版。
- 衍生版本规则会覆盖“不同歌手的 Live/钢琴/翻唱”；专门想听某个现场翻唱时，可能被回退到原唱。
- 同一原唱在不同专辑条目的可用码率可能不同，目前没有音质优先选择。
- 数字标题归一仅覆盖中文数字↔阿拉伯数字和末尾两位年份；其他语言标题/译名不在括号内时可能仍不匹配。
- 设备仅官方配置 `zh-CN` ASR，无独立英语/其它外语识别模式。
- 所有第三方服务/接口可能变更；本仓库是历史快照，不保证未来的可用性。
