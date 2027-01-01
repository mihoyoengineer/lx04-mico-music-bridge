# 测试方法与匿名化结果

本文只说明测试方法、覆盖类型和结果，**不列出具体曲目、歌手、听歌记录、设备日志或可还原的个人样例**。这些内容属于个人隐私，不随公开仓库分发。

## 环境

- 设备：一台自用小米小爱触屏音箱 LX04（Android 8.1），系统小米音乐 App `2.31.12`。
- 测试快照：v8.9.15（2027-01-01）。
- 音源脚本与账号不随仓库分发；测试使用本人有权访问的内容。

## 解析回归（resolveTest）

- 通过 `scripts/qa/resolve_probe.py` 写入测试命令并读取 `lx_resolve_test_result.json`，同时在 `logcat` 中核对 `LxHook` 的 `KW meta unified`、`KW keep best over weak canonical`、`KW original override`、`Resolved via` 等日志。
- 每次测试前清空 URL 缓存并清 logcat；测试后清理命令文件。
- **结果：v8.9.15 回归矩阵 16/16 通过**（`ok=true`），每项检查解析出的标题、歌手、专辑、专辑 ID、音源通道及直链可用性。
- 覆盖类型（不公开具体条目）：
  - 同名不同歌：上游歌手/版本与纯歌名榜首不一致；
  - 翻唱、翻奏、现场版、对唱拆分与专辑信息回写；
  - 双语标题括号内外换序；
  - 阿拉伯数字/中文数字/年份数字不同写法；
  - 用户指定歌手、独唱/对唱版本与风格版本（如女生版、Remix、同歌手 Live）的保留；
  - 多条旧回归场景同时复测，确认新规则没有误伤。

## 实际点播链路

- 通过设备内已有的调试注入接口构造与真实请求相同的上游元数据（不包含真实账号或历史日志），验证：
  - 拦截后确实播放解析得到的直链，`isPlaying=true` 且播放进度前进；
  - `lx_status.json` 中的 `resolvedTitle/resolvedArtist/resolvedAlbum/resolvedAlbumId/resolvedCover/playerDurationMs` 与解析日志一致；
  - 主播放界面的标题、歌手行、专辑封面与歌词一致；
  - 歌词预取日志（`Lyrics ready ...`）或未找到歌词时的降级行为；
  - 切歌/取消解析时旧请求不会覆盖新状态。
- 结果：各场景通过；部分平台源只提供较低码率时会在测试记录中注明，但不把具体条目写入公开仓库。

## 缓存测试

- 目的：确认缓存命中只复用相同的上游指纹，不会把同一标题/歌手的不同版本串用；确认缓存代际/TTL/命中日志符合预期。
- 方法：在不清理缓存的情况下重复执行包含相同条目与“同标题同歌手但时长不同 / 来源不同”条目的 `resolveTest` 矩阵，比较耗时并检查 `Cache hit`、`KW meta unified`、`Resolved via` 日志与 `lx_url_cache.json` 的键结构。
- 结果（v8.9.15）：
  - 相同指纹的重复请求命中缓存，约 1–2ms；日志出现 `Cache hit: <请求> -> <解析结果> age=Ns`；
  - 时长不同或来源不同的条目未命中，重新解析并生成独立的缓存键（键含 `title/artist/duration/origin` 字段）；
  - 磁盘只接受当前 `CACHE_GENERATION` 前缀，旧代际条目不会加载；TTL 缩短为 10 分钟，信任期 2 分钟，之后先探测直链再播放。

## TTS 路径

- 使用设备内置测试钩子走 `SpeechSynthesizerSpeakOperation.onProcess`，并结合真实语音交互日志确认早期钩子生效。
- 验证点：广告/会员/试听类长句被改写为短正面回答；带错误歌手段的确认句只保留歌名；正常回复不触发改写；改写后的文本经 `SpeechManager.ttsRequest` 发起云端合成并出现 `TTSPlayer.play` / `onTtsPlayEnd`。
- 结果：通过；不公开测试原文、日志或音频。

## 收尾检查

- 测试后暂停播放、清理 `/data/local/tmp/lx_play_cmd.json` 等临时文件、重启回桌面；
- 核对 `/system/app/MicoLauncher/MicoLauncher.apk` 的 MD5、Launcher/system_server 进程存活以及 `logcat -b crash` 无 FATAL/ANR。

## 局限

- 以上是单台 LX04、单一 App 版本上的自测结果，不代表其他型号、固件或账号可用。
- 自动化无法采集扬声器物理声音做声学验收，也不能证明每次同名歌曲/版本偏好判断都正确；选版规则详见 [ARCHITECTURE.md](ARCHITECTURE.md)。
- 仓库不附带 APK、音源脚本、测试曲目清单与原始日志；请使用自己的合法内容复测。
