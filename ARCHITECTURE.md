# 机械快门速度测量 — 技术文档

面向改代码的人。使用说明看 [README.md](README.md)。当前 v2.0。

---

## 1. 工程概况

| 项 | 值 |
|---|---|
| 项目名 | ShutterEar（仓库目录 `shutter-ear`、`rootProject.name`） |
| 应用名 | 机械快门速度测量（界面显示、桌面图标） |
| 版本 | versionName `2.0` / versionCode `2` |
| 包名 / namespace | `com.fe2time.shutter`（v1.0 起未变，保证覆盖升级）。<br>**历史遗留，不要改** —— Android 用 applicationId 认应用身份，改了新版就变成并排安装的另一个 App，SharedPreferences `fe2_history` 里的测量记录随私有数据目录一起丢。 |
| minSdk / target / compile | 26 / 34 / 34 |
| 语言 | Kotlin 1.9.24（无 Compose，纯 View + XML） |
| 构建 | AGP 8.4.2 + Gradle 8.7 + JDK 17 |
| 依赖 | `androidx.core:core-ktx:1.13.1`、`androidx.appcompat:appcompat:1.7.0` |
| 权限 | `RECORD_AUDIO` |
| APK 体积 | ~3.2 MB（debug） |

依赖刻意压到最少：没有 Compose、没有 Material3、没有协程库。全部信号处理是手写的纯 Kotlin，不引入 DSP 库——这样构建快，也没有版本漂移的风险。

### 工具链位置（本机）

```
C:\Program Files\Eclipse Adoptium\jdk-17.0.20.8-hotspot\   JAVA_HOME（JDK 17.0.20+8）
C:\Users\chqs\AppData\Local\gradle-dist\gradle-8.11.1\     gradle 8.11.1，不在 PATH 上，得用绝对路径
C:\Users\chqs\AppData\Local\Android\Sdk\                   ANDROID_HOME（Platform 34/35、Build-Tools 34.0.0/35.0.0）
C:\Users\chqs\.gradle\                                     GRADLE_USER_HOME（默认位置，依赖缓存）
```

`local.properties` 里的 `sdk.dir` 已指向上面的 SDK，**用正斜杠** —— `.properties` 里反斜杠是转义符，`C:\Users\...` 的 `\U` 会被吃掉。

`JAVA_HOME` 已写进用户环境变量；gradle 和 adb 都不在 PATH 上，调用得写给全路径。

---

## 2. 源码结构

```
app/src/main/
  AndroidManifest.xml
  java/com/fe2time/shutter/
    MainActivity.kt      界面装配、参数绑定、结果判读、CSV 导出
    AudioEngine.kt       录音线程、环形预录缓冲、电平触发
    ShutterAnalyzer.kt   滤波 → 包络 → 起振检测（纯函数，无 Android 依赖）
    WaveformView.kt      自绘波形、缩放平移、A/B 游标
    Nominal.kt           快门标称值表、EV 换算、格式化、评级
    History.kt           测量记录持久化、分档统计、CSV 序列化
    SelfTest.kt          扬声器脉冲发生器（链路自检）
  res/
    layout/activity_main.xml
    values/{strings,themes,ic_launcher_background}.xml
    drawable/ic_launcher_fg.xml
    mipmap-anydpi-v26/ic_launcher{,_round}.xml
```

`ShutterAnalyzer` 和 `Nominal` 不 import 任何 `android.*`，可以直接搬到 JVM 上跑单元测试。

---

## 3. 数据流

```
          ┌──────────────────────────────────────────────┐
          │ AudioEngine 录音线程 (MAX_PRIORITY)          │
          │                                              │
  麦克风 →│ AudioRecord.read(5ms chunk)                  │
          │   ↓                                          │
          │ 环形缓冲 ring[preRoll + 4·chunk]  ←─ 常开     │
          │   ↓                                          │
          │ 逐样点比较 |x| ≥ 触发门限                    │
          │   ↓ 命中且已布防                             │
          │ 拼接: ring 里触发点前 80ms  +  后续 chunk     │
          │   ↓ 填满 captureSeconds                      │
          └───────────────┬──────────────────────────────┘
                          │ onCapture(FloatArray, fs, preRollSamples)
                          ↓ runOnUiThread
          ┌──────────────────────────────────────────────┐
          │ ShutterAnalyzer.analyze()                    │
          │   ① 2 阶巴特沃斯高通                          │
          │   ② 62.5 µs 短窗 RMS                         │
          │   ③ 峰值保持 + 指数衰减包络                   │
          │   ④ 门限计算（本底噪声 / 全局峰值）           │
          │   ⑤ 起振检测 → List<Onset>                   │
          └───────────────┬──────────────────────────────┘
                          │ Analysis
              ┌───────────┴───────────┐
              ↓                       ↓
    WaveformView.setAnalysis    applyPairMode() → 选出两个起振点
              ↓                       ↓
        画波形/包络/标记        updateResult() → Δt、EV 偏差、评级
                                      ↓
                              「记录」→ History → SharedPreferences / CSV
```

关键点：**录音永不停**。`布防` 只是打开触发闸门，不是开始录音。所以触发点之前 80 ms 的声音也能拿到——快门声的起振沿绝不会被切掉。

---

## 4. 音频采集（AudioEngine.kt）

### 4.1 为什么必须用 UNPROCESSED

这是整个项目最要命的一点。手机默认音源（`MIC`、`VOICE_COMMUNICATION`）后面挂着自动增益、降噪、回声消除。这套东西是为人声设计的，它会：

- 把突发的瞬态压平（AGC 抢攻击）
- 把"非语音"的宽带冲击当噪声抹掉（NS）
- 引入不确定的算法延时

任何一条都足以让两声之间的时间差失真。所以：

1. 默认音源 `MediaRecorder.AudioSource.UNPROCESSED`（API 24+，走硬件原始通路）
2. 再用 `AudioEffect` 主动关掉会话上的 AGC / NoiseSuppressor / AcousticEchoCanceler
3. 关掉哪些会显示在状态栏（`onStarted` 回调里的 `effectsOff`）

备选音源按"处理程度递增"排序：`UNPROCESSED` → `VOICE_RECOGNITION` → `CAMCORDER` → `MIC`。有些机型 UNPROCESSED 不可用，往下退。

### 4.2 采样率探测

`probeRates()` 依次尝试 192000 / 96000 / 48000 / 44100，实际构造一个 `AudioRecord` 并检查 `state == STATE_INITIALIZED`——因为 `getMinBufferSize()` 返回正数不代表真能开起来。

v2.0 起默认取**能开起来的最高值**（`availableRates.maxOrNull()`）。

时间分辨率 = 1/fs：48 kHz → 20.8 µs，96 kHz → 10.4 µs。测 1/1000（1 ms）时 48 kHz 的量化误差约 2%，够用。**真正的瓶颈是两声能不能在声学上分开，不是采样率。**

### 4.3 触发与窗口

| 参数 | 默认值 | 说明 |
|---|---|---|
| chunk | `max(512, fs/200)` ≈ 5 ms | 每次 `read()` 的样点数 |
| preRollSeconds | 0.08 s | 触发点之前保留的长度 |
| ring 大小 | `preRoll + 4·chunk` | 环形缓冲 |
| thresholdDb | −40 dBFS | 触发门限，可调 −75…−8 |
| captureSeconds | 见下 | 触发后继续录的长度 |

触发判定用**未滤波**的原始样点绝对值，图的是快——每样点只做一次比较。滤波留给后面的分析阶段。

窗口长度 `computeWindow()`：

- 手动选（0.3 / 1 / 3 / 10 s）→ 直接用
- 「自动(按档位)」且已选档位 → `clamp(标称值 × 3 + 0.25s, 0.3s, 12s)`
- 「自动」且档位也是自动 → 2.0 s

抓够长度后自动撤防（`armed = false`）。勾了「连测」则 400 ms 后自动重新布防。

---

## 5. 检测算法（ShutterAnalyzer.kt）

### 5.1 高通滤波

2 阶巴特沃斯高通（Q = 0.7071），双二阶节，**单向**滤波。默认 1500 Hz。

滤掉：空调声、说话声、桌面震动、以及反光镜抬落的低频闷响。留下：金属帘幕撞击的宽带高频。

> 单向滤波有相位延时，为什么不做零相位（前向+反向）？因为我们只关心**两个瞬态的时间差**，而相位延时对两者是同向的共模量，相减后抵消。做零相位反而会让起振沿变得平滑对称，损失时间定位精度。

### 5.2 包络

先做 62.5 µs 短窗 RMS（`shortRms`），压掉单样点噪声但几乎不损失时间分辨率。

再做**峰值保持 + 指数衰减**跟随器：

```
decay = exp(-1 / (fs · releaseSec))
env[i] = max(a[i], env[i-1] · decay)
```

攻击是样点级的（瞬间跟上），释放由 `releaseMs` 控制（默认 1.5 ms，即每毫秒衰减到约 51%）。

### 5.3 门限

```
noiseFloor = 包络的 20% 分位数        （抽样排序，最多取 20000 点，避免对百万级数组全排序）
globalPeak = 短窗 RMS 的全局最大值
threshold  = max(noiseFloor × 8, globalPeak × 0.10)
```

两条腿：安静环境下由 `globalPeak × relThreshold` 决定，嘈杂环境下由 `noiseFloor × noiseMult` 兜底。

### 5.4 起振检测 —— 本项目的核心

**朴素做法（不可用）**：包络越过固定门限 = 一次事件。

问题：第一声的衰减尾巴。以默认参数算，峰值到 10% 门限需要约 2.7 ms。也就是说第一声之后 2.7 ms 内的任何新事件都被尾巴淹没，**直接判不出来**。而 FE2 在 1/500 以上时两帘间隔只有 0.25~2 ms —— 高速档全废。

**本项目做法**：判据不是"绝对幅度过门限"，而是"**幅度显著超过按衰减外推的预测值**"。

```
pred = follower · decay              ← 如果没有新能量注入，此刻应该是这个值
onset 条件:
    a[i] > threshold                 ← 绝对幅度够大（排除噪声）
  ∧ a[i] > pred × riseRatio          ← 显著高于预测衰减（说明有新的能量注入）
  ∧ i − lastOnset ≥ minSep           ← 距上一个起振点够远（防止一声被拆成多个）
follower = max(a[i], pred)
```

因为纯衰减是单调下降的，任何叠加在尾巴上的新瞬态都会造成正向偏离 —— 这样即使第一声还没落下去，第二声照样能被检出。

每个起振点记录其后 0.5 ms 窗内的峰值幅度，供"最响的两声"配对策略使用。

### 5.5 参数表

| 参数 | 默认 | 范围 | 调它干嘛 |
|---|---|---|---|
| `highPassHz` | 1500 Hz | 100–8000 | 环境低频噪声大就调高 |
| `releaseMs` | 1.5 ms | 0.1–20 | **测高速档调到 0.3~0.5**，越小越能分开挨得近的两声 |
| `riseRatio` | ×1.8 | 1.1–8 | 越小越灵敏；误检多就调高 |
| `minSepMs` | 0.5 ms | 0.05–50 | **测高速档调到 0.15 以下**；一声被拆成多个就调大 |
| `relThreshold` | 10% | 1%–60% | 小声的瞬态检不出来就调低 |
| `noiseMult` | ×8 | 固定 | 相对本底噪声的门限倍数，未开放到 UI |

#### 5.6 配对策略（PairMode）

**实测得到的声学模型**：金属机械快门单反按一次快门会产生 4 个峰。

| 峰 | 事件 |
|---|---|
| ① | 快门按下（释放机构动作、反光镜抬起） |
| ② | **前帘打开** |
| ③ | **后帘关闭** |
| ④ | 帘幕复位（反光镜落下） |

所以 **曝光时间 = t(②) − t(③)**，各档位都一样。这决定了默认策略是 `SECOND_THIRD` 而不是最朴素的"前两声"。

| 模式 | 行为 | 适用 |
|---|---|---|
| `SECOND_THIRD` | 第 2、第 3 个起振点 | **默认**。金属机械快门单反 |
| `FIRST_TWO` | 前两个 | 叶片快门、无反光镜机型 |
| `FIRST_LAST` | 第一个和最后一个 | 排查用，看整个动作总时长 |
| `TWO_LOUDEST` | 幅度最大的两个（按时间排序） | 反光镜声比帘幕声还响时 |
| `MANUAL` | 不自动取点，完全由 A/B 游标决定 | 波形乱、只能人眼判断时 |

`SECOND_THIRD` 在峰不足 3 个时退回 `onsets[0], onsets[1]`——给个结果总比什么都不给强，但这通常意味着检测参数需要调。

**v2.0 的语义修正**：v1.0 里拖动游标会把配对方式强制切成 `MANUAL`，这是错的——取点方式是一个**设置**，不是一个状态。现在拖游标只改游标，配对方式保持不变，随时可以点「放置」按当前方式重新自动取点。

---

## 6. 波形显示（WaveformView.kt）

自绘 View，没用任何图表库。

- **抽取金字塔**：`setAnalysis` 时预计算 factor=64 的 min/max 数组。缩放比例 `spp ≥ 64` 时用金字塔画，否则直接遍历原始样点。避免全览 200 万样点时每帧卡顿。
- **每像素列 min/max**：一列画一条竖线，从该列样点最小值到最大值。这是示波器式画法，不会漏掉窄脉冲。
- **手势**：`ScaleGestureDetector` 双指缩放（以焦点为锚），单指拖动平移，双击全览。`ACTION_DOWN` 时若落点距 A 或 B 游标 < 40dp 则进入拖游标模式。
- **逐级缩放**：`zoomBy(factor)`，以视野中心为锚点。UI 上「＋放大」= ×2，「－缩小」= ×0.5。和双指缩放共存。

### 6.1 吸附（v2.0 重做）

v1.0 的 `snapCursors()` 有两个毛病：一是刚自动取完点时游标本来就在瞬态上，点了没有任何反应，看起来像是坏了；二是两个游标可能吸到同一个峰上，Δt 直接变成 0。

现在分成两条路径：

| 触发 | 行为 |
|---|---|
| 拖动游标**松手** | 落点距最近峰 < 36dp 才吸。手指精度到不了样点级，这一步让常规操作免于再点按钮 |
| 点「吸附」按钮 | **不设距离上限**，一定吸到最近的峰。若两个游标吸到同一个峰，把偏差较大的那个推到相邻峰 |

`snapCursors()` 返回值也带了语义：`-1` = 压根没检测到峰（提示调低门限），`0` = 游标本来就在峰上（提示已到位），`≥1` = 实际移动了几个。UI 据此给不同的提示，不再让用户对着没反应的按钮猜。
- **缩放范围**：`spp ∈ [1/64, n/width]`，即最多放大到 64 像素/样点。
- **时间轴零点**是触发点（`zeroSample = preRollSamples`），所以刻度上的负值表示触发之前。
- 抓取时会 `requestDisallowInterceptTouchEvent(true)`，防止外层 ScrollView 抢走手势。

---

## 7. 判读（Nominal.kt）

标称值三张表，索引对齐（0 = 自动识别）：

- `labels` — 显示文本
- `marked` — 表盘刻度值（1/125 = 0.008 s）
- `theoretical` — 理论值 2⁻ⁿ（1/125 档实为 1/128 = 0.0078125 s）

两者相差约 0.03 EV，勾选「用理论值 2ⁿ」切换。实务上可以忽略，提供出来是为了跟别家测速仪的读数对得上。

偏差换算：

```
EV = log₂(实测 / 标称)
```

正数 = 快门偏慢 = 曝光过度。

评级：

| \|EV\| | 评级 | 颜色 |
|---|---|---|
| ≤ 1/3 | 良好 | 绿 |
| ≤ 1/2 | 可接受 | 黄 |
| > 1/2 | 超差 | 红 |

「自动识别」档位时，用对数距离找最接近的标称档：`argmin |log₂(实测/标称ᵢ)|`。

---

## 8. 记录与导出（History.kt）

- 持久化：`SharedPreferences("fe2_history")`，存 JSON 数组。
- 统计：按档位分组，算均值、**样本标准差（n−1）**、以及均值对应的 EV 偏差。
- CSV：`datetime, nominal_label, nominal_s, measured_s, measured_ms, deviation_ev, sample_rate_hz`
- 导出路径：API 29+ 用 MediaStore 写入 `Download/`，更低版本落到 `getExternalFilesDir()`。

单次测量不可信 —— 机械快门本身就有散布。同一档测 5~10 次看标准差才有意义。

---

## 9. 链路自检（SelfTest.kt）

用 `AudioTrack`（MODE_STATIC）播放两个间隔精确已知的脉冲，让 App 自己测一遍。

脉冲波形：0.4 ms 的衰减啁啾，3 kHz → 12 kHz 线性扫频，包络时间常数 80 µs。选啁啾而不是纯脉冲是因为它频谱够宽、起振够陡，同时不会因为扬声器的低频截止而失真。

可选间隔：100 / 10 / 4 / 2 / 1 / 0.5 ms。

**这个功能的意义**：把"相机不准"和"手机/参数不准"分开。自检读数对不上，问题在音源设置或检测参数；自检准而测相机乱，那才是相机的事。一路降到 0.5 ms 还能测准，说明这台手机的时间分辨率极限够到 1/2000。

---

## 10. 物理边界（必读）

**实测结论（v2.0 修正）**：

| 档位 | 可信度 |
|---|---|
| 1 秒 ~ 1/125 | 可信 |
| 1/125 ~ 1/250 | 勉强，读数开始飘 |
| 快于 1/250 | 基本无效 |

v1.0 文档里写的"1/250 以内可信"过于乐观。理论上 X 同步速度以内全开，两声应该分得开；实际上 1/250 那一档帘幕行程本身（3~4 ms）已经和曝光时间（4 ms）同量级，②③两峰挤在一起，加上机身混响，1/125 就是可靠读数的实际下界。

FE2 是纵走金属帘幕快门（Copal CCS），帘幕行程约 3~4 ms。

**慢于 X 同步速度（1/250）时**：前帘走完，全开一段时间，后帘才走。麦克风听到 4 个峰，②③之间就是曝光时间。**这段可信。**

**快于 1/250 时**：走缝曝光。两帘同速追赶，缝宽决定曝光。此时

```
曝光时间 = 缝宽 / 帘速 = 两帘先后到达同一点的时间差
```

理论上麦克风能听到两次"帘幕撞底"，间隔即曝光时间。实际上：

1. 1/1000 时这两声相隔 1 ms，1/4000 时只有 0.25 ms
2. 反光镜抬起和落下的声音混在同一时间窗里
3. 机身腔体的混响把冲击拖长

所以高速档只能靠手动读波形，且**结果仅供参考**。这是声学方法的物理限制，不是实现不够好。

**要准确标定 1/500 以上，必须用光电传感器**：机背开门，后面放光源，前面用光电二极管接示波器或声卡线路输入，直接测光通量的时间曲线。那才是测的"胶片实际接受光照的时长"，而不是"帘幕撞击的声音间隔"。

---

## 11. 构建

```bash
gradle assembleDebug
```

需要环境变量 `JAVA_HOME`（JDK 17）、`local.properties` 里的 `sdk.dir`。

本机一次性构建命令：

```bash
cd C:\Users\chqs\Documents\shutter-ear && C:\Users\chqs\AppData\Local\gradle-dist\gradle-8.11.1\bin\gradle.bat assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

安装：

```bash
C:\Users\chqs\AppData\Local\Android\Sdk\platform-tools\adb.exe install -r app\build\outputs\apk\debug\app-debug.apk
```

---

## 12. 已知限制 / 可改进方向

- 触发判定用未滤波信号，低频轰鸣可能误触发。可以改成对触发路径也做一次轻量高通。
- `probeRates()` 在 UI 线程构造 4 个 `AudioRecord`，理论上有几十毫秒卡顿。
- 没做多次测量的自动统计聚合视图（只有文本汇总）。
- 高速档可以考虑用互相关（cross-correlation）自动对齐两帘撞击的波形模板，比起振检测更抗混响 —— 但需要先采集模板。
- 若要根本性解决高速档，应增加 USB-C 音频接口 + 光电二极管的输入通路。

---

## 13. 版本管理

本工程用 Git 管理，仓库就在项目根目录的 `.git/`。

### 已有的回滚点

| tag | 内容 |
|---|---|
| `v1.0` | 首个可用版本 |
| `v2.0` | 见 [README.md](README.md) 版本历史 |

每个版本的 APK 同时物理保存在 `releases/`，不用重新编译就能装回去。

### 三种粒度的回滚

```bash
# ① 只想看看旧版本长什么样（不影响当前工作）
git checkout v1.0
git checkout master          # 看完回来

# ② 撤销还没提交的改动，回到上次提交的状态
git checkout -- .

# ③ 把整个项目彻底退回 v1.0（丢弃之后的所有提交，慎用）
git reset --hard v1.0
```

### 发新版本的固定流程

1. 改代码
2. `app/build.gradle.kts` 里 `versionCode` 加 1、`versionName` 改成新版本号
3. 编译，把 APK 复制到 `releases/shutter-tester-vX.Y.apk`
4. 更新 README 的版本历史表
5. `git add -A && git commit -m "..."`
6. `git tag -a vX.Y -m "..."`

### 不进版本库的东西

`.gitignore` 里排除了三类：

- `build/`、`.gradle/` —— 构建产物和缓存，随时能重新生成，而且有 20 MB
- `local.properties` —— 本机的 SDK 路径，换台电脑就不对了

`releases/` **是**跟踪的，因为那是成品，重新编译不一定能得到字节一致的结果。
