# Neutron 实机回归

## 通过 Debug 接口回归队列

`queue_regression.py` 在主机端通过 ADB 请求已启用的 Debug 模块，按 GUID 调用现有的入队、曲库播放、队列点播、拖动排序及播放控制代码。它从宿主内存读取队列及当前索引，通过真实播放状态判断暂停、随机和自然切歌。自然切歌用例会把进度移到末尾前 1.5 秒，然后等待下一首开始。接口只在 Debug 源集编译，并由 Android 的 `android.permission.DUMP` 限制调用。

```powershell
python scripts/queue_regression.py --serial 8PKNFEYPXGUCNJW4 --fixtures scripts/queue_regression.rubens.json
```

先在专用测试机上安装本次 Debug 模块并启动已注入的 Neutron。运行器会改变测试机的曲目、进度、随机和循环状态，重启用例还会重启 Neutron。曲库 GUID 来自该测试机的测试曲库快照。替换音乐文件后需要更新配置。GUID 必须写为字符串，以保留有符号 64 位精度。

默认遍历全部 23 项并生成 `.tmp/queue-regression.json`。曲库导航、歌手卡、专辑详情菜单和长按入口由下方的 UI 脚本验证，直接接口报告会把这四项标为 `BLOCKED`。UI 脚本支持 `tap_queue_action`，按控件 ID 选择 `later`、`album_later` 或 `append_album`，并兼容宿主无法解析模块资源名时的同名文字。音频可听性和封面画面仍由实机检查确认。

补齐多碟、同名不同 GUID、115 和不可加载曲目的测试数据时，可在配置中增加 `multidisc`（含 `album`、`first`、`second_disc`）、`same_title`（两个 GUID）、`cloud_track`、`cloud_album`（含 `album`）和 `invalid_guid`。空队列用例需要本轮开始时已有可用曲库且没有活跃队列。

运行器覆盖 23 个用例，包括单曲循环、稍后播放自然切歌、整张专辑加入稍后播放、三个整专追加入口、重复 GUID、同名不同 GUID、空队列、暂停、随机开启和关闭、多碟、拖动、手动点播外部歌曲、切换及返回播放来源、重启、115 单曲及专辑、入口覆盖和部分加载失败。

## 准备测试机

- 使用专用 Android 测试机，授权 ADB，并在 LSPosed 中给模块启用 Neutron 作用域。
- 准备两个本地多曲目专辑、一张可播放的多碟专辑、两首不同 GUID 的同名曲目、可播放的 115 曲目及专辑、含一首无法加载曲目的测试专辑。空队列用例需要可恢复的空队列状态。
- APK 应是包含待验证 native 库的同一次构建。运行器会在指定设备执行覆盖安装、验证已安装 APK 的 SHA-256，再重启 Neutron。

```powershell
python scripts/device_regression.py --list --profile scripts/device_regression.example.json

$apk = 'app/build/outputs/apk/debug/app-debug.apk'
$apkHash = (Get-FileHash $apk -Algorithm SHA256).Hash
python scripts/device_regression.py --serial 8PKNFEYPXGUCNJW4 --apk $apk --sha256 $apkHash --profile scripts/device_regression.example.json
```

## 播放来源回归

在 Neutron 2.30.1 arm64 上分别用顺序播放、随机播放加全部循环验证 `source_return`。每轮从冷启动开始。

1. 从曲库播放本地 Fearless，确认专辑详情和播放队列各有 13 首。
2. 依次将 WINDY SUMMER 和 Kamihitoe 加入稍后播放，确认队列有 15 首。直接点队列里的 WINDY SUMMER，确认它开始播放且 Kamihitoe 仍在队列中。
3. 从宿主曲库播放 Eu Vou Torcer，确认新队列只有 1 首。
4. 在同一宿主进程从曲库重开 Fearless，确认专辑详情和播放队列各有 13 首。让歌曲自然结束，确认后续播放仍来自 Fearless。
5. 用整专附加入口重复切换及返回来源，核对 Fearless 恢复为 13 首。另测原来源本来就含有某个追加 GUID 的情况，切回后应保留原有副本及其分组。

## 录入可重复操作

配置文件以 `--list` 列出的用例 ID 为键，每个用例对应按顺序执行的步骤。例子中的暂停验证利用系统 MediaSession 自动断言曲目、播放状态和进度。把测试机上录得的坐标填入自己的配置，就能再次执行同一串操作。没有配置的用例也会运行，脚本会提示操作者在手机上完成步骤并记录结果。

| 步骤 | 值 |
| --- | --- |
| `tap` | `[x, y]` |
| `swipe` | `[x1, y1, x2, y2, durationMs]` |
| `long_press` | `[x, y, durationMs]` |
| `text` | Android `input text` 支持的文本。中文可由操作者输入。 |
| `key` | Android 按键码，例如 87 为下一首，126 为播放 |
| `restart` | `true` |
| `capture` | 标签名。采集截图和 MediaSession 状态。 |
| `expect` | 支持 `state`、`contains`、`same_as`、`position_tolerance_ms` 和以秒为单位的 `timeout`。 |
| `checkpoint` | 需要手动操作或复核的说明 |

Neutron 队列和封面等画面仍需核对截图。音频是否实际输出也需实机复核。自然切歌用例可将歌曲拖到最后几秒，等待自动切歌。测试数据或 115 服务不足时选 `b` 并记录具体原因。

每轮输出到 `.tmp/device-regression/`。报告保留每个用例的 `PASS`、`FAIL` 或 `BLOCKED` 结果以及前后截图、MediaSession 状态和失败日志。只有全部用例通过时，脚本退出码才是 0。
