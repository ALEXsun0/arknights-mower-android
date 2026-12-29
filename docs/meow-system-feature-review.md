# MAA-Meow 后台与系统功能核对（2026-09-11）

来源：[MAA-Meow 发布记录](https://github.com/Aliothmoon/MAA-Meow/releases)，共 73 条公开 Release，从 v0.0.4-alpha 到 v0.21.4，包含预发布版本。源码基线为 [`042e21b6a7c826f1dcd4ecef0004e5288f7601f2`](https://github.com/Aliothmoon/MAA-Meow/tree/042e21b6a7c826f1dcd4ecef0004e5288f7601f2)。该基线与先前保留的 Meow 来源一致，本次主要补齐未适配的能力。

本文核对公开 Release 正文与该基线相关源码；早期仅给出 compare 链接的 Release 没有逐条描述，不能据此声称逐个审查了所有历史提交或所有 ROM 的行为。附录保留相关发布条目的原文和永久链接。

## 2026-10-21 手机修复同步

本次对照 [MAA-Meow 源码](https://github.com/Aliothmoon/MAA-Meow/tree/1e20a5fc2d249aea983bbbd2f0240d4ddb6905d4)，选择性适配以下修复；原始来源基线保持不变，各提交记录在 [UPSTREAM.json](../UPSTREAM.json) 的 `selective_android_fixes`。

- 预览 Surface 通过异步 Binder 事务更新；关闭预览时，在渲染线程等待所用的互斥锁内设置停止状态，避免遗漏唤醒通知。
- 创建虚拟显示器遇到权限拒绝时，尝试减少权限要求。设置页显示回退状态：此时锁屏或熄屏会暂停后台游戏，输入可能切换手机焦点，需要保持亮屏运行。该修复来自稳定版 v0.24.0 发布后的提交。
- 提权服务通过独立管道和 Binder 死亡通知检测应用退出。退出时先尝试恢复主屏，清理最多等待 5 秒；过期启动请求返回的服务也会被销毁。
- Root 启动时优先进入 init 的挂载命名空间；不支持时沿用当前命名空间。提权服务统一使用 shell 身份，并修复旧版 Root 服务在专用 MAA 目录创建的文件归属。

Mower 保留固定 1920×1080 分辨率、现有 AIDL 事务编号以及本地服务同步清理的处理。FPS 监控已有同步保护；定时唤醒未使用上游会影响勿扰模式的系统闹钟调用。Android 17 最近任务列表调整依赖 Meow 的任务对象控制路径，本次未移植。任务调度、更新器和原生进程死亡记录功能不在本次范围内。构建和离线测试不能代替 ROM 上的预览、熄屏及 Root/Shizuku 验证。

## 独立 MAA 进程和厂商系统兼容性

在 v0.2.31 的基础上，Mower 参考 [Meow 的核心进程管理](https://github.com/Aliothmoon/MAA-Meow/blob/189c3afe28cbd94ef922acc927f4351675536c38/app/src/main/java/com/aliothmoon/maameow/core/CoreWorkerManager.kt) 适配了以下功能。参考文件见 [UPSTREAM.json](../UPSTREAM.json) 的 `android_worker_proximity`。

- 「后台游戏 → MAA 独立进程（实验性）」默认关闭，重启服务后生效。开启后，后台服务持有虚拟屏并转发触控，独立进程通过共享内存读取画面并运行 MaaCore。进程退出、调用超时、连接未确认或停止超时后，监测器可在原显示器仍可用时重载核心。手动操作、预览、解锁或服务停止期间暂停自动重载。两次尝试至少间隔 30 秒，10 分钟内最多尝试 3 次。中断的任务需要重新创建。任务持续返回运行状态时，监测器不会仅凭耗时判定卡死。
- 后台显示日志中的 `worker_lost` 表示核心进程需要重新连接，`worker_failures` 和 `worker_error` 分别记录异常次数和最近原因。检测到系统过滤 INFO 日志时，桥接库在系统接口可用的情况下调整当前 shell 进程的日志级别。系统全局属性保持不变。
- 「屏幕与唤醒 → 唤醒时临时关闭防误触（华为、荣耀）」默认关闭。仅在防误触遮罩挡住自动唤醒或解锁时启用。Mower 先记录原设置，流程结束后尝试恢复。若发生异常退出或恢复失败，保留记录供后续恢复。
- 监测器曾在虚拟屏看到游戏，之后连续两次确认游戏进程已退出、屏上没有任务且帧号不变时，采集器再次核对帧号，用黑帧替换识别画面。新帧到达后正常显示。屏幕静止、进程查询失败或无法识别显示器时保留原画面。
- 开启游戏静音后，如果系统未接受应用级静音，Mower 会尝试调整该游戏 UID 的播放器音量，监听新建播放器。恢复时将播放器音量系数重置为 1，不修改系统媒体音量。恢复记录只用于同一次开机、同一游戏 UID。此功能依赖系统允许读取和控制播放器。
- MAA 独立进程意外退出或后台服务下次启动时，尝试从 Android 崩溃日志提取匹配进程名和进程号的原生堆栈。诊断包的运行日志最多保留每次 48 帧，仅记录信号、模块文件名、指令偏移等信息。系统未生成或已清理记录时无法补取。

Python 调度器根据任务状态计算下一次唤醒时间。Android 继续使用现有唤醒机制，未引入 Meow 的固定预约守护进程和漏触发统计。

## MAA-Meow v0.31.0-beta.1 适配

[MAA-Meow v0.30.2 至 v0.31.0-beta.1 的变更](https://github.com/Aliothmoon/MAA-Meow/compare/v0.30.2...v0.31.0-beta.1)中，Android 宿主采用的修复见 [UPSTREAM.json](../UPSTREAM.json) 的 `android_host_0_31_0_beta_1`。

- Mower 异步提交 MAA 连接请求，按请求编号核对回调，并确认核心仍然连接。回调等待预算为 9.5 秒，每次最多等待 1.5 秒。服务停止、后台进程切换或用户开始接管游戏时，Mower 取消等待。更新核心前也会复查原后台进程是否仍在线。
- 主屏仍在熄屏或低功耗显示状态时，Mower 按冷唤醒处理。输入前若屏幕再次熄灭，最多补亮一次，并重新确认锁屏和手势录制时的屏幕方向、尺寸。Mower 每次解锁只提交一次 PIN 或手势。
- 定时唤醒和备用任务记录系统启动次数，设备重启后清理上次开机的预约。系统无法打开文件选择器时，WebUI 结束本次选择并显示提示。

### 截图与操作诊断

Meow 增加了画面尺寸和取帧错误日志。Mower 另保留上一张未转换的画面。最新帧转换失败时，优先尝试这张画面，再考虑上次成功转换的画面。取帧或转换失败后，Mower 拒绝使用到达时间已超过或等于 1 秒的回退画面。静止画面没有新帧且未发生错误时仍可正常读取。

MAA 运行期间，Android 宿主在监测时将核心版本、取帧和触控状态写入诊断包的 `python.log`。取帧锁忙时只记 `capture=busy`，监测不等待转换。

- `frame_count` 是收到的帧数。`published` 是最近成功转换的帧号，`age_ms` 从该帧到达时算起。
- `image`、`buffer`、`stride` 和 `format` 记录图像与硬件缓冲区的尺寸、行跨度和像素格式。`acquire_errors`、`conversion_errors` 和 `fallbacks` 分别统计取帧失败、转换未完成和回退读取次数。
- `uptime_ms`、`down_ms` 和 `up_ms` 均使用 Android 的开机运行时间，分别表示采样、最近按下和最近抬起的时间。`rejected` 统计注入失败的触控事件。日志不记录触点坐标。

Mower 沿用现有的 Python 调度、WebUI 和 Android 后台进程。Meow 独立 worker、定时守护进程、日志拦截器及 Compose 界面的内部修复不适用于这些路径。Mower 将用户指定的关卡编号直接交给 MAA，未改写已有作战计划。本次同步不修改 MaaCore 的关卡识别资源。

## MAA-Meow v0.30.2 适配

[MAA-Meow v0.30.2](https://github.com/Aliothmoon/MAA-Meow/tree/6bca55e6da4e54b6fe56a49b12a1f52fba1523d2) 的对应提交见 [UPSTREAM.json](../UPSTREAM.json) 中的 `android_host_0_30_2`。

- MAA 启动前再次检查服务和手动操作状态。唤醒或静音设置期间若服务开始停止、用户接管游戏或手机正在解锁，Mower 取消启动，仅在核心空闲时清理已追加的任务。
- MAA 运行时可以复用原有连接，切换游戏或重新连接需等当前任务停止。Mower 继续使用同步连接和原有的进程回调。
- ARM64 设备按行批量转换截图像素。输出仍为紧密排列的 BGR 数据，预览和取帧接口保持不变。
- 后台显示日志增加 `primary`，表示 Android 报告的主屏状态。主屏状态未知时根据系统交互状态推断。`screen_on` 仍表示系统能否交互，`display` 和 `state` 分别表示后台显示器编号和状态。

## MAA-Meow v0.30.1 适配

[MAA-Meow v0.30.1 源码](https://github.com/Aliothmoon/MAA-Meow/tree/a1491e1571498748b9858b9e9f514c96898d2a8a)提供触控、虚拟显示、截图和预览实现。对应提交及适配范围见 [UPSTREAM.json](../UPSTREAM.json) 的 `android_host_0_30_1`。Mower 保留 1080p 画面、原生控制库接口和 Python 调度。

- 主屏和虚拟屏分别维护触点。系统明确拒绝按下事件时，触控层可在清理残留指针后重试一次。超时或服务断开时不重放输入。
- 未开启[假熄屏挂机](#假熄屏挂机)时，只给独立显示组的虚拟屏保活。重连时若确认独立虚拟屏已休眠，Android 16 及以上版本尝试定向唤醒。无法唤醒时，沿用 Mower 重连前的任务与手动操作检查，再重建显示器。
- 截图和 MAA 取帧时转换最新画面，帧率统计按采集到的帧数计算。画中画预览的最小帧间隔为 50 毫秒。预览代理、原生窗口和采集画面分别由持有方释放。
- 后台进程异常退出后，仍在运行的启动器执行一次恢复。恢复进程取得独占锁并确认退出进程的身份后，尝试恢复面板、自动熄屏超时和游戏声音。若启动器也被终止，下次启动后台进程时读取恢复记录。任务结束后，自动锁屏需等到屏保窗口移除且屏幕恢复成功。
- 实验性唤醒保护通过 Android JobScheduler 启动独立进程，将同一预约交给主进程核对。原生设置和手动输入条件见 [Android 使用说明](../README.md)。

## 功能映射

以下“已实现”指源码及本地构建；设备验证记录见 [validation.md](validation.md)，不代表全部 ROM 已实测。

| 范围 | 当前实现 | 验证或差异 |
| --- | --- | --- |
| 静音与恢复 | 单独保存并恢复游戏 PLAY_AUDIO；启动静音、预览恢复声音、服务退出恢复、失败记录重试 | 保留目标游戏原模式，不重置整包 AppOps；厂商是否实际静音需要听音验证 |
| 唤醒和解锁 | 滑动、数字 PIN、手动操作录制；Doze 唤醒等待、录制/测试、失败单次退出 | 录制最多 90 秒，支持点击/长按/滑动；PIN/轨迹以 AndroidKeyStore AES-GCM 加密存于 noBackupFilesDir，不进 WebUI 或导出 |
| 熄屏与屏保 | 黑色悬浮屏保、移动提示、长按退出；[假熄屏挂机](#假熄屏挂机)支持首页手动开启及任务期间自动开启；保留任务前已亮屏状态 | 手动失败提示并恢复显示；自动失败保留屏保；不同厂商显示服务需实测 |
| 后台游戏 | 固定 1080p、原生横屏、虚拟显示存活检查、游戏漂移自动拉回 | Mower 识别、输入与 MAA 均使用 1080p |
| 预览与输入 | 16:9 预览、系统画中画、可选自动进入、多点触控、自动/手动触点显示 | 默认仅观察；点“手动操作”才暂停任务；主屏解锁触点不进入游戏预览 |
| 连接与身份 | 自有启动器直连 AIDL、Shizuku/Sui、可选 Root、Root 服务统一使用 shell 身份、20 秒连接超时、Binder 死亡清理 | 避免依赖 Shizuku 管理器 UserService provider；不重新发送结果未知的输入 |
| 保活与定时 | CPU 唤醒锁、精确闹钟及无权限回退、电池权限入口、可选开机恢复服务 | 复用 Mower `/status` 的下一任务时间，Android 不建立第二套排班；冷启动是否启任务由 Mower 自身配置决定 |
| 收尾 | 原生三选项读写 Mower 原收尾配置（无操作/返回首页/退出游戏），由 Mower 执行；安卓版 WebUI 隐藏入口且不回写旧值。原生另提供可选锁屏和原亮屏状态保留 | 手动停止、冷启动不会误触发收尾；监测线程停止后再释放引擎 |
| 监控 | FPS、持续低帧率提醒、后台连接中断/游戏退出时停止任务，原生异常通知 | 不把静止画面当掉线，不复制 Meow 作战队列；每 5 秒采样 |
| 通知 | 常驻运行状态/FPS/下一任务时间、停止服务与恢复屏幕按钮、异常/建议独立渠道、Android 实时通知权限入口 | 任务通知仍由 Mower 管理；设备异常可选择复用其邮件配置和等级（每类限频 60 秒）。小米超级岛及其授权机制尚未移植 |
| 日志 | 原生查看、完整运行日志文件 ZIP 导出，过滤访问令牌，排除配置和解锁记录 | 时间范围仅用于截图；服务启动失败也可导出，详见[诊断导出与清理](diagnostic-export.md) |
| 界面 | Android 原生软件设置，白底/深夜背景，横屏安全区，局域网和日志统一入口 | 不加入共享 WebUI；不复制 Meow 成就、皮肤、任务编辑器 |
| 更新 | 最新 Mower alpha 加兼容 PR，官方 Android MAA、独立 Python 接口、Mower ZIP 热更新 | 不移植 Meow 的 MAA 更新器；APK 与 Mower/MAA 独立发版 |

## 原生界面变化

| 原来 | 现在 |
| --- | --- |
| 只提供简单唤醒/滑动解锁 | 设置页顶部提供收尾选择和独立“自动解锁”入口；选择方式、录制、测试、清除；设置 PIN 时禁止截屏 |
| 进入游戏预览即暂停任务 | 默认观察继续调度，手动输入需点击“手动操作” |
| 基础亮屏和后台选项 | 分组管理预览、监测、任务收尾、屏保和保活，依赖未开启时禁用对应开关 |
| 启动超时后仍显示运行 | 显示明确失败原因，清理后恢复启动按钮 |

## 实现边界

设置只存于 Android 应用私有存储，无 `/android/settings` 或 `/android/action` HTTP 接口。共享配置导入不覆盖设备设置。解锁录制/凭证只通过原生 Binder 传递，不进入 Mower 的网络控制接口、触点预览或日志压缩包。

代码保留来源与许可证，参考基线不变，后续选择性同步见上文。任务调度、任务外部通知、MAA 配置及热更新继续复用 Mower。本文保留尚未移植和未实测项，不将源码对齐等同于所有设备功能验证完成。

## 假熄屏挂机

首页「假熄屏挂机」替代原「一键息屏」，需要后台服务就绪，手动模式不需要悬浮窗权限。实现参考 [fakeScreen 公开源码](https://github.com/chuyb-re/fakeScreen/tree/87e220c0080d5e24e44156abea4a0489ab767b39)：先确保 Android 处于交互状态，再将自动熄屏超时临时设为最大值 `2147483647`，最后通过 `SurfaceControl` 关闭物理面板。游戏沿用现有 Legacy 或 VDM 后台显示器。

Android 12 及以上版本在假熄屏期间按游戏所在的显示器编号申请屏幕唤醒锁，防止虚拟屏因空闲超时而休眠。即使虚拟屏和主屏共用显示组，Mower 也会每 4 秒向两者报告用户活动。虚拟屏在假熄屏期间创建或更换时，唤醒锁随之绑定到当前虚拟屏。恢复面板、移除虚拟屏或停止服务时释放对应的锁。

参考 [MAA-Meow 的独立显示组保活检查](https://github.com/Aliothmoon/MAA-Meow/commit/70a1c7f22c49a7bcfcdab2af05f2d022a8e20e4a)，Android 14 及以上版本在假熄屏期间每 12 秒检查一次独立虚拟屏的交互状态。确认休眠后，Android 16 及以上版本只向该虚拟屏发出一次唤醒请求。状态未知时不唤醒，持续休眠时不重复发送。

后台日志中的 `wakeLockDisplay` 表示申请成功的虚拟屏编号，`-1` 表示未持锁。系统拒绝申请时，Mower 记录警告，继续报告用户活动并暂停自动熄屏。Android 11 及以下版本只向主屏报告用户活动，不申请全局屏幕唤醒锁。

手动模式不会因调度进入等待而退出，也会暂时阻止任务完成后的自动锁屏。返回应用、点击运行通知「恢复屏幕」、系统真正休眠或停止服务时恢复面板和原超时。实体电源键仍按系统原行为处理，部分手机需要短按两次才能恢复显示；本功能不提供全局电源键拦截，fakeScreen 原模块的此项能力需要 LSPosed。

设置中的「任务期间显示黑色屏保」及「屏保期间使用假熄屏挂机」继续控制自动模式，保留原设置值。自动屏保仍需悬浮窗权限并支持长按退出，离开工作状态时恢复。手动进入失败会提示并恢复显示；自动硬件熄屏失败沿用黑色屏保。

关闭面板前，原超时及所属 Android 用户原子写入 `/data/local/tmp/mower_screen_timeout`。重复进入保留原值；若用户在外部改过超时，下次进入前保存新值。退出时先恢复面板，再恢复超时并释放物理屏保活；外部已修改的超时值予以保留。失败时保留恢复记录，后台重连和退出也会尝试恢复。回退 APK 前应先恢复显示或停止新版服务，让新版清理超时记录；仅替换代码不能自动恢复已改写的系统设置。

物理面板成功关闭时可以减少屏幕耗电和持续显示导致的烧屏风险，CPU/GPU 仍耗电。仅显示黑色屏保时，LCD 背光仍工作，OLED 的固定亮字仍有老化风险。唤醒锁无法阻止用户主动锁屏或厂商系统冻结、终止进程。超时设置恢复、屏幕事件、虚拟屏保活和整夜调度仍需在目标设备上验证。

屏幕操作沿用原生 `systemRpc` Binder 能力，仅供持有后台服务引用的应用调用；没有新增 HTTP、WebSocket 或 Python 桥接操作，不改变现有网络访问令牌边界。定向离线验证覆盖面板操作顺序、超时持久恢复、外部设置变更、Android 用户切换、失败补偿及实际调度监测中的手动关屏保护：

```sh
ANDROID_HOME=/path/to/android-sdk bash android/gradlew -p android :app:testDebugUnitTest --tests '*FakeScreenPowerSessionTest' --tests '*ScreenTimeoutOverrideTest' --tests '*ScreenPowerSessionTest' --tests '*DisplayKeepAliveTargetsTest' --tests '*DisplayWakeLockTest' --tests '*TaskCyclePolicyTest' --tests '*MowerRuntimeMonitorTest' :app:lintDebug --console=plain
```

## 发布记录摘录

以下从全部公开Release正文筛出后台/系统相关条目；不相关的MAA任务策略和作战资源条目省略。预发布与正式版可能重复，保留原版本归属。

### [v0.21.4](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.21.4)

- 统一更换主题面板添加按钮圆角 @Aliothmoon
- 任务名缩短为四字「更换主题」 @Aliothmoon
- 定时任务时间选择器改用自绘滚轮 @Aliothmoon
- 新增更换游戏主题任务 @Aliothmoon
- 按设定时间开始定时任务倒计时 @Aliothmoon
- Doze 唤醒后 PIN 注入过早无法解锁的问题 @Aliothmoon
- 定时任务不触发与冷启动解锁方式错误 @Aliothmoon
- 掉线中止后定时任务不关闭游戏 @Aliothmoon

### [v0.21.3](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.21.3)

- 定时任务时间选择器改用自绘滚轮 @Aliothmoon
- 新增更换游戏主题任务 @Aliothmoon
- 按设定时间开始定时任务倒计时 @Aliothmoon
- Doze 唤醒后 PIN 注入过早无法解锁的问题 @Aliothmoon
- 定时任务不触发与冷启动解锁方式错误 @Aliothmoon
- 掉线中止后定时任务不关闭游戏 @Aliothmoon

### [v0.21.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.21.1)

- 游戏静音前二次确认并建议改用系统音量 @Aliothmoon
- 肉鸽默认主题改为傀影 @Aliothmoon
- 预览宿主切换只重建 EGLSurface @Aliothmoon

### [v0.21.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.21.0)

- 后台任务监控增强：游戏帧率监控与低帧率提示、任务实况通知升级（小米超级岛）、掉线升级为错误通知
- 连接稳定性：Shizuku 直连 AIDL 重构修复连接超时，新增多点触控
- 后台模式游戏帧率监控与低帧率提示 @Aliothmoon
- 任务实况通知优化（小米超级岛 / 实时更新 / 通知栏） @Aliothmoon
- 掉线提示升级为错误等级并支持外部通知，掉线即停整条队列 @Aliothmoon
- 多点触控 @Aliothmoon
- 后台任务日志页新增导出日志压缩包入口 @Aliothmoon
- 定时解锁手势选项更名「手动录制」并前移至 PIN 之前 @Aliothmoon
- 重构 Shizuku Bootstrap 流程，服务绑定改为直连 AIDL，修复部分设备连接超时 @Aliothmoon
- 修复不同服务器切换后干员识别失败 @Aliothmoon
- 动画优化和跨页效果调整 @Aliothmoon
- 压缩自动战斗页签选择器高度，窄屏自动单列 @Aliothmoon

### [v0.20.1-beta.6](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.1-beta.6)

- 掉线提示升级为错误等级并支持外部通知 @Aliothmoon
- 后台任务日志页增加导出日志压缩包入口 @Aliothmoon
- 压缩自动战斗页签选择器高度，窄屏自动单列 @Aliothmoon
- 后台模式游戏帧率监控与低帧率提示 @Aliothmoon
- 调整 systemBars 自由窗口区域 @Aliothmoon
- 外部通知的开关判断收敛为统一发送入口 @Aliothmoon

### [v0.20.1-beta.5](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.1-beta.5)

- 多点触控 @Aliothmoon
- 动画优化和跨页效果调整 @Aliothmoon
- 开始唤醒账号切换提示补充单账号留空说明 @Aliothmoon
- 修订首启引导文案，移除启动服务步骤 @Aliothmoon
- 重构 Shizuku Bootstrap 流程 @Aliothmoon
- Shizuku 服务绑定改为直连 AIDL，修复部分设备连接超时 @Aliothmoon

### [v0.20.1-beta.4](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.1-beta.4)

- 动画优化和跨页效果调整 @Aliothmoon
- 开始唤醒账号切换提示补充单账号留空说明 @Aliothmoon
- 修订首启引导文案，移除启动服务步骤 @Aliothmoon
- 重构 Shizuku Bootstrap 流程 @Aliothmoon
- Shizuku 服务绑定改为直连 AIDL，修复部分设备连接超时 @Aliothmoon

### [v0.20.1-beta.3](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.1-beta.3)

- 任务实况通知优化（小米超级岛 / 实时更新 / 通知栏） @Aliothmoon
- 定时解锁手势选项更名「手动录制」并前移至 PIN 之前 @Aliothmoon
- 不同服务器切换后干员识别失败 @Aliothmoon

### [v0.20.1-beta.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.1-beta.2)

- 跟随上游移除掉线重连，掉线即停整条队列 @Aliothmoon

### [v0.20.1-beta.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.1-beta.1)

- 跟随上游移除掉线重连，掉线即停整条队列 @Aliothmoon
- 定时任务全面增强：新增调度环境检查、权限引导、解锁手势录制
- 后台任务回桌面自动进入画中画，底部操作栏与快捷选项进一步优化
- 统一 App 动效语言，并跟随系统「减弱动画」设置

### [v0.20.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.20.0)

- 定时任务全面增强：新增调度环境检查、权限引导、解锁手势录制
- 后台任务回桌面自动进入画中画，底部操作栏与快捷选项进一步优化
- 统一 App 动效语言，并跟随系统「减弱动画」设置
- 后台任务回桌面时自动进入画中画 @Aliothmoon
- 定时任务新增调度环境检查与权限引导 @Aliothmoon
- 定时任务支持录制解锁手势 @Aliothmoon
- 统一 App 动效语言并跟随系统减弱动画 @Aliothmoon
- 定时新增迁到顶栏，并补精确闹钟设置与提示 @Aliothmoon
- 后台任务底部操作栏合并开始/停止，⋮ 改为「快捷选项」 @Aliothmoon
- 解锁手势步骤列表改为只读 @Aliothmoon
- 定时亮屏失败后回退按键，避免误报系统不支持 @Aliothmoon
- 横屏更新提示按钮从标题行挪到底栏 @Aliothmoon
- 调整公告弹窗横竖屏底栏布局 @Aliothmoon
- 定时唤醒按熄屏挂机/滑动/PIN 三种用法放行 @Aliothmoon

### [v0.19.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.19.2)

- 定时策略支持运行期间启用屏保 @Aliothmoon
- 定时熄屏新增「启动时已亮屏则不熄屏」 @Aliothmoon
- 并发定时触发不再互相拆掉前台服务 @Aliothmoon
- 定时闹钟重复投递不再记为跳过执行 @Aliothmoon

### [v0.19.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.19.1)

- 完善锁屏跳过与解锁失败的提示文案 @Aliothmoon

### [v0.19.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.19.0)

- **自动化与锁屏唤醒支持**：新增锁屏定时唤醒与自动解锁功能（支持全局滑动/PIN设置），定时策略支持任务结束后自动关闭游戏，并重构了统一启动流程与前台服务自停机制，显著提升定时任务的可靠性
- **交互细节与系统兼容性打磨**：优化设置页布局与页面自动缩放推荐算法；虚拟显示启动失败时能够智能识别 Root 授权 Shizuku 并提示切换模式，基建设施与设置项 UI 主题细节优化
- 定时策略支持任务结束后关闭游戏 @Aliothmoon
- 定时解锁改为全局滑动/PIN 设置 @Aliothmoon
- 统一启动流程并支持自动解锁 @Aliothmoon
- 锁屏定时唤醒功能 (#195) @dorkytiger @Aliothmoon
- 通知发送结果改为结构化 NotificationSendResult @Aliothmoon
- 定时策略编辑页分节间距过挤 @Aliothmoon
- 无锁屏设备解锁测试明确提示 @Aliothmoon
- 任务前台服务改为自停避免 startForeground 竞态崩溃 @Aliothmoon
- 虚拟显示启动失败时识别 Root 授权 Shizuku 并提示改用内置 Root 模式 @Aliothmoon
- 页面缩放自动推荐按系统大字体下压并整体收紧一档 @Aliothmoon
- 完善前台定时启动与前置校验 @Aliothmoon
- 基建设施全选/清除按钮统一主题圆角 @Aliothmoon
- 优化设置项说明与开关间距及主题区分隔 @Aliothmoon
- 精简唤醒解锁 API 命名与返回码归属 @Aliothmoon
- 设置页拆出任务设置并优化强制全屏文案 @Aliothmoon

### [v0.18.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.18.2)

- 后台 VD 模式游戏漂移到主屏时自动拉回 (#194) @dorkytiger @Aliothmoon

### [v0.18.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.18.1)

- 后台 VD 模式游戏漂移到主屏时自动拉回 (#194) @dorkytiger @Aliothmoon

### [v0.18.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.18.0)

- 静音恢复改用 appops reset 兜底 @Aliothmoon
- RemoteService 连接状态机加锁、连接超时与死亡通知去竞态 @Aliothmoon
- 修复虚拟屏关闭后的静音状态 @Aliothmoon
- 简化游戏静音状态机 @Aliothmoon

### [v0.17.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.17.2)

- 任务结束不再自动恢复游戏声音
- 修复重复静音导致游戏声音无法恢复
- 重构游戏静音实现

### [v0.17.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.17.1)

- 修复重复静音导致游戏声音无法恢复
- 重构游戏静音实现

### [v0.17.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.17.0)

- **作战体验与任务配置精细化**：自动战斗新增内置作业选择器，支持动态调整理智作战备选关卡；定时任务新增跳过锁屏检查选项，进一步提升自动化执行的流畅度。
- **UI 交互与视觉打磨**：底层通知组件由 Snackbar 全面切换为更现代的 Sonner Toast 设计，补充任务结束自动关闭游戏时的 Toast 提示，并优化了自动战斗布局与屏保表现。
- **系统优化与边缘问题修复**：调整硬件熄屏运行条件，应用启动时支持自动清理缓存 APK 释放空间；同时修复了主线关卡误判未开放、输入框焦点残留等历史遗留问题。
- 新增定时任务跳过锁屏检查选项
- 微调一下屏保表现
- 调整硬件熄屏运行条件

### [v0.17.0-beta.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.17.0-beta.1)

- 新增定时任务跳过锁屏检查选项
- 微调一下屏保表现
- 调整硬件熄屏运行条件

### [v0.16.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.16.1)

- **界面与交互焕新**：设置页面迎来全面重构与组件提取，新增**成就系统**，配合全新的 Tab 页切换动画，带来更丝滑流畅的视觉体验
- **Shizuku 深度优化**：加入 Shizuku 快捷入口与服务开关控制，按安卓系统版本智能切换运行身份，并统一了引导弹窗，设备兼容性与易用性大幅提升
- **体验打磨与架构优化**：优化后台静音逻辑，ViewModel 层架构优化，并修复了深色模式日志显示、未安装游戏死循环等边缘场景问题，整体运行更稳健
- 仅限 API 34+ 继承 root 权限
- 调整后台游戏静音实现，提高设备兼容性
- Tab页动画切换效果 (#154) @Blood-meow
- 设置页面改造与成就系统 (#153) @Blood-meow
- 增加 Shizuku 快捷入口与服务开关控制 (#147) @3265204
- 首次启动公告弹窗在矮屏/大字体设备上确认按钮显示补全
- 按安卓版本切换服务运行身份 (#148) @ClozyA
- 统一 Shizuku 就绪检测与引导弹窗 & 简化 Shizuku 快捷入口

### [v0.16.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.16.0)

- **界面与交互焕新**：设置页面迎来全面重构与组件提取，新增**成就系统**，配合全新的 Tab 页切换动画，带来更丝滑流畅的视觉体验
- **Shizuku 深度优化**：加入 Shizuku 快捷入口与服务开关控制，按安卓系统版本智能切换运行身份，并统一了引导弹窗，设备兼容性与易用性大幅提升
- **体验打磨与架构优化**：优化后台静音逻辑，ViewModel 层架构优化，并修复了深色模式日志显示、未安装游戏死循环等边缘场景问题，整体运行更稳健
- 调整后台游戏静音实现，提高设备兼容性
- Tab页动画切换效果 (#154) @Blood-meow
- 设置页面改造与成就系统 (#153) @Blood-meow
- 增加 Shizuku 快捷入口与服务开关控制 (#147) @3265204
- 首次启动公告弹窗在矮屏/大字体设备上确认按钮显示补全
- 按安卓版本切换服务运行身份 (#148) @ClozyA
- 统一 Shizuku 就绪检测与引导弹窗
- 简化 Shizuku 快捷入口

### [v0.16.0-beta.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.16.0-beta.1)

- 成就系统 (#141) @WhiteMoon319
- 修复任务执行通知实时性与重复触发问题
- 清理Android低版本残留进度通知 (#145) @WhiteMoon319

### [v0.14.3](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.14.3)

- 修复部分设备定时任务无法正常启动

### [v0.14.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.14.2)

- 补充服务启动日志
- 修复无精确闹钟权限设备上定时任务不触发
- **ui**: 添加强制横屏选项并优化横屏下对话框布局 (#131) @atemukesu
- **schedule**: 实现前台模式定时任务执行逻辑与悬浮球联动 (#130) @atemukesu
- 服务连接中时启动任务导致资源加载失败

### [v0.14.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.14.1)

- **ui**: 添加强制横屏选项并优化横屏下对话框布局 (#131) @atemukesu
- **schedule**: 实现前台模式定时任务执行逻辑与悬浮球联动 (#130) @atemukesu
- 服务连接中时启动任务导致资源加载失败

### [v0.14.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.14.0)

- **ui**: 添加强制横屏选项并优化横屏下对话框布局 (#131) @atemukesu
- **schedule**: 实现前台模式定时任务执行逻辑与悬浮球联动 (#130) @atemukesu
- 服务连接中时启动任务导致资源加载失败
- Revert "feat: 新增「游戏时不在后台中展示」设置项"

### [v0.13.3](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.13.3)

- Revert "fix: 修复 Shizuku 服务连接卡在连接中的问题"
- 新增「游戏时不在后台中展示」设置项
- 修复 Shizuku 服务连接卡在连接中的问题
- 修复前台模式适配分辨率后悬浮窗入口检查失败
- 界面主题「出猎」& 增加怪猎联动二期 TD-6/7/8 等核心更新 详见 [v6.11.0](https://github.com/MaaAssistantArknights/MaaAssistantArknights/releases/tag/v6.11.0)

### [v0.13.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.13.2)

- 新增「游戏时不在后台中展示」设置项
- 修复 Shizuku 服务连接卡在连接中的问题
- 修复前台模式适配分辨率后悬浮窗入口检查失败
- 界面主题「出猎」& 增加怪猎联动二期 TD-6/7/8 等核心更新 详见 [v6.11.0](https://github.com/MaaAssistantArknights/MaaAssistantArknights/releases/tag/v6.11.0)
- 修复定时启动时自定义基建时间轮换恒走首个班次
- 修复任务完成/停止后 Live Update 通知未关闭的问题

### [v0.13.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.13.1)

- 新增「游戏时不在后台中展示」设置项
- 修复 Shizuku 服务连接卡在连接中的问题
- 修复前台模式适配分辨率后悬浮窗入口检查失败
- 界面主题「出猎」& 增加怪猎联动二期 TD-6/7/8 等核心更新 详见 [v6.11.0](https://github.com/MaaAssistantArknights/MaaAssistantArknights/releases/tag/v6.11.0)
- 修复定时启动时自定义基建时间轮换恒走首个班次
- 修复任务完成/停止后 Live Update 通知未关闭的问题

### [v0.13.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.13.0)

- 界面主题「出猎」& 增加怪猎联动二期 TD-6/7/8 等核心更新 详见 [v6.11.0](https://github.com/MaaAssistantArknights/MaaAssistantArknights/releases/tag/v6.11.0)
- 修复定时启动时自定义基建时间轮换恒走首个班次
- 修复任务完成/停止后 Live Update 通知未关闭的问题

### [v0.12.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.12.2)

- 允许 CustomWebhook 向本地 HTTP 服务器发送请求
- 自动战斗与小工具在后台模式下补充 VD 存活检查
- 新增虚拟屏全屏启动设置项
- 启动应用时时默认使用全屏flag
- 增大通知图标 (#115)
- 后台模式下检查游戏是否运行在目标vd上
- 后台模式及浮球模式下隐藏无障碍权限项

### [v0.12.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.12.1)

- 新增虚拟屏全屏启动设置项
- 允许 CustomWebhook 向本地 HTTP 服务器发送请求
- 启动应用时时默认使用全屏flag
- 增大通知图标 (#115)
- 后台模式下检查游戏是否运行在目标vd上
- 后台模式及浮球模式下隐藏无障碍权限项

### [v0.12.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.12.0)

- 允许 CustomWebhook 向本地 HTTP 服务器发送请求
- 启动应用时时默认使用全屏flag
- 增大通知图标 (#115)
- 后台模式下检查游戏是否运行在目标vd上
- 后台模式及浮球模式下隐藏无障碍权限项

### [v0.11.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.11.0)

- 提高 Root 模式兼容性 &补充链路日志
- 修复横屏原生设备（如 AYN Odin2）后台模式显示竖屏问题
- 修复定时任务闹钟丢失及 Android 12 不触发问题

### [v0.10.7](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.10.7)

- 修改熄屏挂机解锁避免全面屏手势冲突
- 主题模式新增「随系统」选项并设为默认

### [v0.10.6](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.10.6)

- 修改熄屏挂机解锁避免全面屏手势冲突
- 主题模式新增「随系统」选项并设为默认
- 游戏静音重置失效

### [v0.10.5](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.10.5)

- 修改熄屏挂机解锁避免全面屏手势冲突
- 主题模式新增「随系统」选项并设为默认
- 游戏静音重置失效

### [v0.10.3](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.10.3)

- 移除后台全屏监控的渐入动画，修复平板透明遮罩问题
- 信用收支面板内联添加面板背景色适配主题
- 适配生息演算新主题「重启锚点」
- 优化后台管理机制
- 修复开关“开始唤醒”后服务器资源加载错误的问题
- 调整静音恢复逻辑，改为仅重置 `PLAY_AUDIO` 操作 (op)

### [v0.10.2](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.10.2)

- 信用收支面板内联添加面板背景色适配主题
- 适配生息演算新主题「重启锚点」
- 优化后台管理机制
- 修复开关“开始唤醒”后服务器资源加载错误的问题
- 调整静音恢复逻辑，改为仅重置 `PLAY_AUDIO` 操作 (op)

### [v0.10.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.10.1)

- 适配生息演算新主题「重启锚点」
- 优化后台管理机制
- 修复开关“开始唤醒”后服务器资源加载错误的问题
- 调整静音恢复逻辑，改为仅重置 `PLAY_AUDIO` 操作 (op)

### [v0.9.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.9.1)

- 为通知添加Android 16 实时动态通知适配 @WhiteMoon319

### [v0.7.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.7.1)

- 补充硬件熄屏状态管理
- 调整服务退出回调权限处理

### [v0.7.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.7.0)

- 支持后台虚拟屏分辨率 720p/1080p 可选
- 任务结束时恢复自动熄屏
- 移除selinux域降级，修复部分Root设备无法正常启动任务

### [v0.6.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.6.1)

- 新增间隔调度策略类型，支持指定开始时间和执行间隔
- 调整拉起Activity实现

### [v0.6.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.6.0)

- 合并游戏声音控制
- 调整理智恢复通知格式
- 修复禁用唤醒后 clientType 回退为官服的问题
- 屏保"向上滑动解锁"提示随机偏移

### [v0.5.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.5.1)

- 修复通知渠道失效问题

### [v0.5.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.5.0)

- 支持系统通知
- 支持外部通知
- 支持定时任务强制启动
- 支持定时任务触发日志
- 完善应用后台运行限制
- 修复前台模式自定义基建文件崩溃
- 选用前台模式时初始化存在问题
- remove INTERACT_ACROSS_USERS_FULL from ShizukuProvider
- 优化快捷分辨率调整按钮样式

### [v0.4.1](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.4.1)

- 修复熄屏悬浮窗仍显示状态栏的问题
- 修复定时周期遗漏的问题

### [v0.4.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.4.0)

- 支持定时任务
- 支持暗黑模式 & 重构主题
- 增加触控预览显示
- 根据客户端类型自动调整分辨率
- 微调触控流程
- 调整心跳实现避免doze模式下调度延迟
- 修复root模式下的调试模式
- 服务关闭时自动恢复游戏静音
- 简化定时逻辑

### [v0.3.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.3.0)

- 熄屏挂机功能优化
- 支持纯root模式 & 重构服务权限层级
- 定时检查热更资源变化，启动任务前按需重载
- disable SELinux permissive mode enforcement in root launcher
- split root service creation & use explicit IContentProvider bootstrap
- 修复非 Activity Context 打开外链崩溃
- 修复root权限启动检测
- 前台模式颜色主题修复
- 前台模式面板修复
- SUI 检测弹窗确认后持久跳过检查
- 优化触控注入实现
- 优化熄屏挂机 & 额外选项布局
- 拆分 RemoteServiceImpl 职责并实现 Root 模式的关闭清理
- **ui**: 统一颜色主题配置并移除硬编码颜色

### [v0.2.0](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.2.0)

- 支持启动时关闭游戏声音
- 支持熄屏挂机
- 补充启动应用电池优化白名单
- 将运行模式默认值改为后台模式
- 调整抄作业按钮大小 & 修复开始唤醒无法滚动的问题
- 仅在后台模式显示一键长草编辑入口
- 修复熄屏挂机在高版本的异常崩溃

### [v0.1.9](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.1.9)

- 后台模式全屏预览时支持触控
- 启动应用时排除后台任务列表

### [v0.1.8](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.1.8)

- 调整后台模式分辨率
- 修复一些小问题- 细化权限申请，不启动多余的无障碍权限
- 修复前台模式无法滚动的问题- 修复初始化设置读取错误
- 简化 BackgroundTaskViewModel 的 Surface 生命周期管理
- 移除 ResourceInitService 中不必要的存储权限检查
- 调整后台运行时全屏展示逻辑

### [v0.1.7](https://github.com/Aliothmoon/MAA-Meow/releases/tag/v0.1.7)

- 修复Android11下后台模式无法正常预览小窗的问题
