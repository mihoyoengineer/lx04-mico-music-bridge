# LX04 Mico Music Bridge

个人项目：小米小爱触屏音箱 **LX04（Android 8.1）** 上系统小米音乐（`com.xiaomi.micolauncher`）的播放解析、原唱元数据、歌词与云端语音回复修复。核心是一个运行在桌面进程内的 Java Hook（`com.lxbridge.LxHook`）和 QuickJS 音源沙箱桥接层。

> 非小米官方项目，与小米及相关音乐服务商无关。仅用于本人拥有的设备、合法可访问的音源与学习研究，不分发任何音乐文件、官方 APK 或第三方音源脚本。

最新快照：**v8.9.15（2027-01-01）**，在本人 LX04（Android 8.1，小爱触控音箱 App `2.31.12`）上实测；不代表其它型号或其它固件可用。

## 功能概览

- **音源解析与取链**：在播放器取链时拦截上游 URL，通过 QuickJS 沙箱内的音源脚本重新解析并播放；支持 QQ、酷我、酷狗、咪咕通道，带可播放性探测、超时预算与切歌取消。
- **原唱/版本纠偏**：综合标题、歌手、时长、版本标记和榜单结果，降低翻唱、Live、钢琴翻奏等衍生版本的误选；保留用户指定歌手以及同歌手的 Live、女生版、Remix 等版本。
- **同名歌区分**：结合纯歌名搜索排名、歌手匹配度、时长与“强榜首”证据，区分同名不同歌与多版本偏好，避免简单按榜首或时长误换。
- **标题别名匹配**：支持括号内外换序的双语标题、中文/阿拉伯数字写法及常见年份写法归一，也支持对唱/组合歌手的顺序差异。
- **元数据回写**：在 `sendMetadata()` 前把解析结果写回 `TrackData` 的标题、歌手、专辑、专辑 ID 与封面，使主播放界面与解析结果一致。
- **歌词**：后台预取 LRC（酷我优先、酷狗兜底），`LrcCache.getLrcRow` 命中缓存则直接返回，避免在主线程做网络请求或因空 Observable 崩溃。
- **云端 TTS 纠错**：在云端回复文本最早到达时拦截广告/试听/会员话术，清洗错误歌手名，并通过小米云端 `SpeechManager.ttsRequest(String)` 重播短句（设备无本地 TTS 引擎）；同步清洗语音气泡文本。
- **稳定性**：解析总预算（正常 15s / 测试 20s）、切歌取消、直链探测、失败不回退试听链接、缓存代际升级与防脏缓存。
- **缓存加固**：缓存键由“代际 + 规范化标题 + 歌手 + 时长秒 + 来源”组成，不同版本不共用解析；代际统一为 `v8915`，TTL 10 分钟，缓存超过 2 分钟先探测直链；命中时记录 `Cache hit` 日志，便于区分缓存复读与重新解析。

## 目录

```text
lx04-mico-music-bridge/
├─ src/com/lxbridge/LxHook.java     # 核心 Hook（约 4,100 行，v8.9.15）
├─ docs/
│  ├─ ARCHITECTURE.md               # 架构、通用算法与已知边界（不含具体听歌记录）
│  └─ TESTING.md                    # 通用测试方法与匿名化结果
├─ scripts/
│  ├─ build_lxhook.py               # LxHook.java → classes7.dex
│  ├─ deploy_apk.py                 # 根权限 ADB 安全部署（unlink→重写→重启）
│  └─ qa/resolve_probe.py           # 通过 resolveTest 调试钩子跑解析矩阵
└─ tools/README.md                  # 本地依赖放置说明（二进制不入库）
```

## 构建、部署与测试

> **安装前提**：安装本项目前需要先破解 LX04（建议使用适配的官改/开发版系统，开启 USB 调试，并具备 root 或可写 `/system` 的权限）；原厂未破解系统无法安装。破解教程可参考这篇第三方博客：[《记一次小爱触屏音箱破解经历》](https://blog.xuxiny.top/index.php/2025/06/22/1176/)（仅供参考，本项目不提供刷机包）。

仓库**只包含源码和工具脚本，不是一键安装包**；Android 系统 APK 的完整生成还依赖你本机合法持有的原始 MicoLauncher APK、反编译 smali 和签名材料，这些不随仓库分发。

1. 准备依赖（放入 `tools/`，可通过环境变量覆盖，见 `scripts/build_lxhook.py` 和 `tools/README.md`）：JDK 17、Android API 27 `android.jar`、Android build-tools 的 `d8.jar`、`wrapper-java-2.4.0.jar`、`quickjs-classes.jar`。
2. 编译桥接 DEX：

   ```bash
   python scripts/build_lxhook.py --out build/classes7.dex
   ```

3. 按 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) 中的钩子位置与逻辑，在原始 launcher 的三个 DEX（classes3/classes4/classes7）上应用补丁、重打包并用你自己的密钥签名。**不要用别人的签名包覆盖系统应用**。
4. 仅在你自己的、已破解并取得 root 的 LX04 上部署（会修改 `/system/app/MicoLauncher/MicoLauncher.apk` 并重启）：

   ```bash
   LX04_SERIAL=<设备序列号> python scripts/deploy_apk.py --apk path/to/your-signed.apk --expect-md5 <md5>
   ```

5. 解析回归（需设备上运行包含 `resolveTest` 调试钩子的 LxHook，且已放入可用的音源脚本）：

   ```bash
   LX04_SERIAL=<设备序列号> python scripts/qa/resolve_probe.py your_items.json --fresh --tag check
   ```

   `your_items.json` 是你自己的测试条目数组，每个元素形如 `{"title":"...","artist":"...","dur":"...","cpOrigin":"..."}`；请使用你有权测试的内容。

## 验证摘要

- 在本人 LX04（Android 8.1，App `2.31.12`）上做过 16 项解析回归，全部通过；覆盖同名不同歌、翻唱/现场衍生版、双语标题、数字标题、对唱/指定歌手等场景。
- 通过测试注入走通实际播放链路，核对状态字段、专辑封面、歌词加载与主播放界面显示。
- 缓存路径：同一上游指纹重复请求命中缓存（约 1–2ms）；同标题/歌手但不同时长或来源会重新解析；磁盘缓存键包含时长与来源字段。
- TTS 的改写/不触发改写路径及云端替换播报通过日志验证。
- 为保护隐私，公开仓库不包含具体测试曲目、听歌记录、设备日志、缓存文件或可还原的个人样例；详细方法见 [docs/TESTING.md](docs/TESTING.md)。

## 已知限制

- 选版是**启发式**：没有用户查询原文，只靠上游元数据、时长、榜单和规则；同名歌曲/多版本场景无法保证每次猜中用户偏好。
- 衍生版本规则（上游带 Live/钢琴/伴奏/翻唱等且歌手与正主不同 → 回退原唱）是按本人偏好取舍；若你想听某个翻唱/现场版，可能仍会被切回原唱。
- 音质取决于上游结果：同一原唱的不同条目可用码率可能不同。
- 同一上游指纹的解析若被规则判错，仍会在缓存 TTL（10 分钟）或重新部署前被重复命中；缓存不能判断对错，修复规则时需同步升级缓存代际。
- TTS 只支持小米云端合成的中文短句；当前清洗策略只说歌名、不说歌手，且无法采集扬声器物理声音做声学验收；极短原音残留未经声学验证。
- 仓库不包含任何音频、封面缓存或完整 APK。小米云端接口、音源脚本及第三方服务随时可能变化，项目不保证长期可用。

## 许可与声明

- 本仓库**未附带开源许可证**（默认保留所有权利）；如需要公开授权，请由仓库所有者另行添加。
- 不包含或再分发：小米官方 `MicoLauncher.apk` 及反编译 smali、签名密钥、第三方音源脚本、任何音乐/封面媒体、第三方 SDK 二进制（JDK、Android build-tools、QuickJS wrapper 等）。
- 文中提及的商标、产品名归各自权利人所有。请仅在你有权操作的设备与合法可访问的内容上使用；因修改系统应用、刷机、账号或版权问题产生的后果由使用者自行承担。

## 致谢

- 小爱/LX04 系统应用与云服务提供的基础能力；
- QuickJS 及 Android 上相关 JNI wrapper 的维护者；
- 第三方音源脚本作者（脚本本身不随仓库分发）。
