# Arknights Mower Android

在安卓本机运行 Mower Python 后端，共用原版 Mower WebUI，通过 Shizuku 创建后台明日方舟显示器，并调用 **MAA 官方 Android ARM64 核心**。无需电脑持续连接。

## 架构

```text
手机 WebView / 局域网浏览器
        ↓ 带访问凭证的 HTTP / WebSocket
安卓应用 UID 下的 Python + 原版 Mower（PRoot / Linux 用户态）
        ↓ Asst Python 兼容接口 / 本机认证桥接
Shizuku 后台服务：官方 Android MaaCore + 显示器、截图、触控
        ↓
固定 1080p 后台明日方舟
```

Android `.so` 使用 Bionic，不能由 Linux 用户态 Python 直接通过 ctypes 加载。因此 Python 适配器保留 Mower 使用的 Asst 调用方式，由 Android 原生服务加载官方库并转发回调。它实现的是当前 Mower 所需接口，并非官方 Python API 的完整替代。

`MAAComponent-v6.21.4-android-arm64.tar.gz` 包含核心、原生控制器和 NCNN OCR 资源，但没有 Python 绑定。构建和更新直接使用官方包中的 NCNN 模型，不再提供旧 ONNX OCR 模型的本地转换。MaaCore 使用所选版本的官方二进制，Android 原生控制库固定采用 MaaFramework v5.15.0，详见[运行时组件说明](docs/third-party-runtime.md)。版本、来源和 SHA-256 见 [UPSTREAM.json](UPSTREAM.json) 与 [组件锁定文件](scripts/maa-android.lock.json)。

后台游戏能力参考 [MAA-Meow](https://github.com/Aliothmoon/MAA-Meow)，基于其中的后台显示、截图、预览与输入代码适配；本项目独立运行，并保留相关来源与许可证。

## 使用

1. 安装 ARM64 APK，建议预留至少 4 GB 空间。安装并启动 Shizuku，可通过无线调试或 Root 启动。
2. 点击顶部「启动服务」并授予 Shizuku 权限。首次启动需要解压 Python 和 MAA 环境。
3. 点击「游戏画面」进入后台显示器，登录明日方舟。默认仅查看画面，不影响调度。点屏幕边缘的「菜单」，再点「手动操作」暂停 Mower 和 MAA。结束后按需恢复调度。
4. 在原版 WebUI 中导入或编辑排班与任务。安卓自动管理 ADB、模拟器、截图方式和 MAA 路径；导入桌面配置会保留任务并覆盖设备连接参数。
5. 使用「停止服务」或常驻通知停止运行；「软件设置 → 诊断日志」显示启动错误。

服务就绪后，首页「假熄屏挂机」替代原「一键息屏」：确保系统唤醒，临时暂停自动熄屏，再关闭物理面板，不调用系统锁屏，也不需要悬浮窗权限。调度进入等待时继续保持假熄屏，并暂时阻止任务结束后的自动锁屏。重新进入应用、点击通知「恢复屏幕」、系统真正休眠或停止服务时会请求恢复面板和原自动熄屏时间。实体电源键仍按系统原行为处理；部分手机需要先短按一次，未亮屏时稍等再按一次，恢复后可能出现锁屏页面。旧版一键关屏已在三星 SM-G9880 / Android 13 上验证系统保持 Awake 及两次电源键恢复；本次新增的自动熄屏设置恢复和长期任务运行尚待实机验证，不能据此保证厂商系统不会冻结或限制游戏渲染。详见[假熄屏挂机说明](docs/meow-system-feature-review.md#假熄屏挂机)。

**跑单设置：**Android 推荐保持「跑单前置延时」5 分钟、「葛朗台缓冲时间」15 秒；前者为导航选人留余量，后者为确认入驻留余量。两项均可自行修改；设备较慢时可适当增加。

**文件导出：**WebUI 的排班图片、排班 JSON、配置 ZIP、日志 ZIP、仓库图片和报表图片通过系统“另存为”选择文件名与保存位置。取消选择不写入文件；保存完成后显示提示，保存失败可重新导出。单文件上限 512 MiB，同时只处理一个导出，无需授予整个存储空间访问权限。此功能需要更新 Android APK，单独更新 Mower 热更新包不增加原生文件选择能力。

启动前自动检查后台授权、ARM64 启动组件、可用空间、WebUI 端口及 Python 关键文件。正常启动只做轻量读取；首次安装、内置环境变更或关键文件缺失时才解压，显示校验、解压和完成安装的分阶段进度。新环境的 WebUI 确认就绪后才在后台清理旧环境；启动失败时下次启动恢复旧环境，用户配置及独立组件更新位于单独的数据目录。解压前要求至少 1.5 GiB 可用空间。

「诊断日志」显示存储占用明细、Mower 文件日志、最近一次启动检查与失败阶段，窗口内的「导出并分享」会生成 ZIP 并打开系统分享面板，可选择 QQ 等已安装应用。目录大小仅在打开诊断或导出时统计，不读取文件内容。导出还包含最近最多四份 Mower 轮转日志（每份最多 512 KiB），便于排查早先的设备连接错误。导出不包含配置、解锁凭证或录制轨迹，并对日志中的访问凭证脱敏。

界面和游戏预览保持横屏。在原生「软件设置 → 显示模式」选择亮色（白色背景）或暗色，设置入口只显示当前选择，原版 WebUI 同步使用该主题，Android WebUI 隐藏重复的主题选择。图标直接使用 Mower 原图，只改变背景颜色；服务运行期间不切换桌面入口，桌面图标在下次冷启动时更新。安卓设置隐藏桌面托盘选项。

「软件设置 → 权限与后台运行」集中显示 Shizuku / Sui、悬浮窗、通知、精确唤醒和电池优化状态；进入页面、返回系统授权页及停留期间自动刷新，无需点击检查。主页启动前也会检查所需权限。缺少后台授权时会阻止启动，并提供直接处理入口；其他功能提醒不阻止使用本机 WebUI。Root 后端的实际授权在启动连接时验证。

电池优化入口直接请求对 Mower Android 的豁免，由用户在系统弹窗中决定；已经豁免或系统不支持快捷授权时，打开本应用的系统详情。旧版跳转的电池优化列表可能默认仅显示“未优化”的应用，需要切换为“全部应用”才能找到尚未豁免的 Mower Android。

Python 的 DNS 随 Android 当前网络同步，切换 Wi-Fi 或 VPN 后自动更新；没有外网时仍可启动本机 WebUI。诊断导出包含 Android 提供的进程退出原因，用于区分应用异常、系统后台限制及安装时的正常退出。正常 HTTP 轮询不再逐条写入日志，警告和错误继续保留。

## 截图保存

在「软件设置 → 截图保存时间」中设置，Android 默认 0 小时：实时预览保留，Mower 普通、调试和跑单截图不写盘。正数会显示频繁写入可能加速闪存磨损的提示，建议仅排查问题时临时启用；保留时间越长，占用空间越多。支持小数，服务运行时保存立即应用。桌面配置导入不会覆盖此原生设置，Android WebUI 不再显示重复入口。

## 局域网 WebUI

在「软件设置 → 局域网连接」中开启访问，可设置固定端口（1024–65535）和访问 Token（长度不限，支持字母、数字、下划线或短横线）。留空时端口和 Token 自动生成并保存，后续重启复用；保存失败会明确提示，不显示成功。保存后停止并重新启动服务，再复制当前完整地址。其他设备连接同一局域网，通过该地址访问；页面静态资源和 WebSocket 同样需要认证。端口被占用时会提示修改，不会悄悄换用其他端口。

默认仅监听本机。启用后监听所有网卡；局域网浏览器与手机共享同一个后端和任务状态。不要公开带令牌的地址。MuMu 使用虚拟网卡，其他设备能否直连取决于模拟器网络路由；已在三星 SM-G9880 / Android 13 上验证实际 Wi-Fi 访问及 WebUI 显示，其他设备仍需验证。

## MAA 更新

WebUI 保留 Mower 的官方 GitHub 稳定版／公测版更新入口，安卓版仅选择 `MAAComponent-…-android-arm64.tar.gz`，校验官方 SHA-256、解压并准备 NCNN 模型，再生成 Android 服务所用的组件包。Python 兼容接口位于应用运行时，不会被 MAA 包覆盖。

每轮 MAA 初始化时下载并校验官方活动导航，由宿主在空闲时加载到当前组件，再提交并启动任务，普通导航刷新无需重启服务。下载失败时保留旧缓存并记录错误；加载失败阻止本轮任务。旧宿主没有导航热加载接口时，复用现有组件打包流程；若当前组件未包含下载的导航，则准备新组件并要求停止、重启手机服务，并说明更新 APK 后可直接热加载导航。重启后核对组件哈希再提交任务。

更新完成后必须停止并重新启动服务，才能释放已加载的原生库并启用新版。资源更新保留已安装的 NCNN OCR 模型，并重新打包组件后提示重启。组件准备可能持续数分钟；请保证空间和网络。Mower 本体使用主仓库的 Android 更新包，停止并重启服务后生效，无需更新 APK。Android 核心使用官方组件包，资源更新支持 GitHub 和 Mirror酱，并分别选择来源。

## 构建

### GitHub Actions

APK 只响应 Mower 主仓主动发送的 `mower-release` 通知或手动触发；仓库不定时检查 Mower/MAA 发行，不响应 MAA 通知或分支推送。Mower 通知默认内置 alpha 分支最新已发布的 Android Nightly 和 MAA 公测渠道组件，无组件变化时不重复发布。每次被触发时固定本次内置组件版本，Release 正文列出实际内置版本。

手动普通构建：打开 [Actions → Android APK](https://github.com/ALEXsun0/arknights-mower-android/actions/workflows/android-apk.yml)，点击 **Run workflow**，选择 `main`，保留默认的 `mower_channel=alpha`，或选择 `beta` 内置有发行标签的公测核心；`publish=false` 仅构建，`publish=true` 同时发布。

手动开发版发布：将 `mower_channel` 设为 `dev`、`publish` 设为 `true`。流水线固定读取 MowerRelease 的 `dev` 索引所指向的已发布 Nightly Android 完整运行包，MAA 沿用最新公测渠道；缺包或校验失败时终止。开发版使用 `v版本-dev.版本代码` 标签，发布为 Pre-release，不替换 Latest；Mower 主仓通知使用 `alpha`。开发版沿用固定签名，可从 Release 下载 APK 并通过系统覆盖安装。每次手动发布分配递增 versionCode，普通版本后续发布也继续递增。

每期 [Release](https://github.com/ALEXsun0/arknights-mower-android/releases) 同时提供四个配套附件：

| 附件 | 用途 |
| --- | --- |
| `mower-android-arm64.apk` | 完整 Android 应用，已内置当期运行时和 MAA |
| `mower-maa-python-版本.zip` | 本次 APK 对应的 Android MAA Python 兼容接口 |
| `android-release.json` | 供 Mower 主仓库自动附带兼容 APK/接口的版本与宿主协议清单 |
| `distribution.json` | 当期构建共用的上游版本快照及组件变更信息 |

仅刷新内置 Mower、MAA 或 Python 接口的 Release 不提示升级 APK；原生更新检查按宿主内容和版本判断，仍会提醒使用旧宿主的用户安装必要更新。每期都会构建 Python 兼容包，但接口内容不变时保持版本，不重复通知更新。Release 正文记录兼容范围，从当前支持版本起持续到下次接口变更。

附件校验值使用 GitHub 自带的 SHA256 digest，不额外发布 `.sha256` 文件。CI 内部继续验证运行时、官方核心和 APK 签名。

CI 先在 ARM64 runner 构建 Python、WebUI 和官方 MAA 组件，再由 x86_64 runner 使用 Android SDK/NDK 打包签名 APK。临时安装包产物保留 7 天，运行时中间产物保留 1 天。

仓库 Secret `MOWER_DEBUG_KEYSTORE_BASE64` 保存固定的开发签名，当前与已安装的实验版相同，因此 CI APK 可以覆盖安装。CI 显式指定签名文件，并在上传前核对 APK 签名证书指纹。密钥只在签名步骤写入临时 runner，不进入源码、日志或产物；不要删除或更换，否则旧版不能直接覆盖升级。正式 APK 沿用此固定证书用于 GitHub 分发，不更换现有签名。首次在其他仓库使用时，应先将自己的 Android debug keystore 以 Base64 写入该 Secret，并更新工作流中的公开证书指纹。

### 本地构建

需要 JDK 21、Android SDK 36、NDK `29.0.13113456`、CMake `3.22.1`、Node.js 22+、Python 3 和 Docker（ARM64）。在 `android/local.properties` 设置 `sdk.dir`，或配置 `ANDROID_HOME`：

```sh
bash scripts/build.sh
```

输出：`artifacts/mower-android-arm64-debug.apk`，使用本机 Android debug 签名。Python 依赖快照见 `scripts/requirements-android.lock`；PRoot 及依赖的下载校验见 `scripts/engine-assets.lock.json`。

- `android/`：独立安卓入口、前台服务、官方核心加载器与背景显示代码。
- `runtime/`：固定版本的 Mower、原 WebUI 和 `mower_android/` 平台适配。
- `scripts/`：官方组件下载、模型准备、Python 运行包及 APK 构建、设备验证。
- `tests/`：桥接、设置接管与更新测试。
- [验证记录](docs/validation.md)：实际通过的检查与未验证范围。

## 限制与许可证

这是 Android 独立发行版，仅支持 ARM64。APK 版本独立于内置 Mower；0.2.0 内置 Mower v4.1.6-alpha.5，以已验证的 d8cbb41b 快照为基础，包含本仓库的 Android 适配与组件更新补丁。为运行内置 PRoot，当前 targetSdk 为 28、compileSdk 为 36，尚不适合作为 Play 商店发行包。需要允许后台运行；系统杀进程后的自动恢复、多日排班、不同品牌实机及 B 服尚未充分验证。手动文本输入暂限 ASCII。

整体采用 AGPL-3.0，保留 Mower 的 MIT 许可、后台游戏代码及各组件声明。参见 [LICENSE](LICENSE)、[runtime/LICENSE](runtime/LICENSE)、[第三方代码声明](docs/licenses/Meow-THIRD-PARTY-NOTICES.md) 和 [运行时声明](docs/third-party-runtime.md)。个人配置、凭证、游戏截图和日志不会提交到 Git。

### 后台与系统设置

「软件设置 → 后台游戏 → 使用 VDM 虚拟屏（实验性）」参考 [MAA-Meow 的 VDM 实现](https://github.com/Aliothmoon/MAA-Meow/commit/95b27c50a801e067447d24ce5629f83cfb9fa27b)，仅支持 Android 14 及以上版本，默认关闭；Android 13 及以下版本继续使用 Legacy，不能开启此项。修改后停止并重新启动服务生效。VDM 创建失败会报告错误，关闭此项并重启服务即可恢复 Legacy，不会自动换用其他显示后端。两种后端均使用固定 1920×1080，截图、触控、MAA 和状态查询共用同一个后台显示。

VDM 要求特权后台进程持续以 shell 身份运行，并申请独立显示组。系统未授予始终解锁权限时，界面会提示锁屏可能暂停游戏；其他厂商限制也可能影响出帧，不能保证所有手机锁屏后正常挂机。停用或停止服务时会释放显示、虚拟设备与本功能创建的伴生设备关联。本功能尚待 Android 14+ 实机验证，不改变当前 Android 13 手机的息屏结果。

游戏画面按 16:9 居中显示，悬浮球可以拖动，松手后停在较近的左侧或右侧。点击悬浮球展开菜单，点「×」或按系统返回键收起。点菜单外的画面也会收起菜单，这次点击不会传给游戏。进入画中画后悬浮球自动隐藏。

手动接管成功后，悬浮球变为绿色并显示「手动」。选中游戏输入框后，点「手动」展开菜单，再点「输入」。此功能要求虚拟屏有独立焦点。英文和数字等字符通过按键发送，中文等字符需要临时使用系统剪贴板。VDM 隔离剪贴板时无法粘贴。发送完成后，仅当剪贴板仍是本次写入的内容时才恢复原内容。

「软件设置 → 后台保活」提供两个默认关闭的实验选项。「定时唤醒保护」通过系统任务调度在独立进程中备份下一次唤醒，和系统闹钟使用同一时间。停止服务会取消预约。系统可能延迟唤醒，强行停止应用后请手动启动。「小米主屏防变暗」适用于任务运行时主屏变暗导致游戏不响应点击的设备，会增加耗电。

游戏意外退出时，Android 11 及以上版本可在运行日志中显示系统记录的退出原因。需要检查后台限制时，点「软件设置 → 后台运行与自启动设置」。若系统不提供厂商设置入口，将打开应用详情。

手机顶栏「软件设置」管理静音、窗口恢复、画中画、触点、FPS 与掉线提醒、屏保/物理熄屏、CPU 保活、唤醒、开机恢复和日志导出。「自动解锁」支持滑动、PIN 或手动录制，PIN 和录制操作加密保存在本机，不进入 WebUI 或配置导出。设置可在 Python 未启动时修改，实际操作需要后台权限。

应用不声明 Android 游戏类别。三星 SM-G9880 / Android 13 上曾验证声明该类别，手动加入 Gaming Hub 后仍提示“不是游戏”，不提供息屏挂机，因此已移除此声明。加入厂商游戏列表不能代替后台运行授权，也不能作为后台游戏保活的保证。

任务完成后的「无操作／返回游戏首页／退出游戏」统一在原生设置中选择，读写 Mower 原有配置，由原调度器执行；安卓版 WebUI 隐藏重复入口，其自动保存也不会覆盖手机上的新选择。其他平台保留原 WebUI。原生锁屏选项还可保留本轮开始前已亮着的屏幕。

后台与系统的适配结果与未引入功能见 [后台与系统功能核对](docs/meow-system-feature-review.md)。

### Android 独立发行与导入

Android APK 由本仓库 CI 构建。WebUI 的内置 Mower 更新支持正式版、公测版和开发版；开发版比较 MowerRelease 的开发版、公测版和正式版索引，公测版比较公测版和正式版索引，接收其中更新且可校验的 Android 版本；正式版只接收正式版。升级保留所选渠道，并优先使用精确匹配当前版本的 OTA，缺少差分包或重建失败时使用同一目标的完整包。普通发行包隐藏仓库与源码版本管理，APK 更新仍由原生设置管理。

「Mower 设置 → 软件更新」支持选择文件或全局拖拽：

- 主仓库 `arknights-mower_版本_android_arm64.zip`：校验兼容协议，独立保存版本并在重启服务后切换；启动失败可回退，WebUI 软件更新页可恢复内置 Mower。APK 更新请使用原生「软件设置 → APK 版本与更新」。
- MowerRelease `arknights-mower-ota_起点_to_目标_android_arm64.zip`：从当前已安装的内置 Mower 重建目标版本，校验失败不切换版本；也可离线手动导入。Python 运行时按内部文件生成差异包，变化的运行时文件随 Mower 一起更新。在线 OTA 不适用或失败时改用完整包。
- 官方 `MAAComponent-v版本-android-arm64.tar.gz`：校验官方 SHA256，直接打包官方 NCNN 模型后暂存，重启服务后生效。内置版本可离线导入；其他版本需读取 GitHub 的校验值。
- 本仓库生成的 `mower-maa-python-版本.zip`：更新 Android 兼容 MAA Python 接口，校验协议、最低 APK 版本、完整性与接口结构；当前实例不变，新实例使用新接口，失败时回退内置接口。官方 ctypes Python 包不能直接用于 Android 桥接。

WebUI 支持下载和恢复内置 Python 接口，仅在 MAA 检查发现更新后检查接口更新；按接口内容判断是否有更新，兼容包随 APK 重新发布不会重复提示。除 APK 外，组件更新设置均放在 WebUI，也可通过已认证的局域网页面使用。

MAA 核心默认随 APK 提供，也可通过官方组件包独立更新。Android 核心使用官方组件包；MAA 资源支持 GitHub 和 Mirror酱。主仓库每次发布可从本仓库 Release 自动附带兼容的 APK 与接口 ZIP，不要求 APK 跟随 Mower 发版。

### 游戏内性能测试

配合提供该入口的 Mower 版本，在「Mower 设置 → 设备性能适配」点击「游戏内性能测试」。Android 与桌面端均从极高开始，每档连续三次完整选人通过后给出建议，首次选人失败立即降档重新计数。测试使用应用管理的后台设备，滑动时在抬手前截图；完成或取消后放弃暂选，点击「采用建议」才保存档位。此接口需要更新 APK 与 Android 平台适配器，Mower 程序可通过软件更新独立更新。

### APK 体积

运行环境使用整包 XZ 压缩；移除运行期不需要的 Git、头文件、测试、字节码缓存和当前 Mower 未使用的 OCR beta 模型。MAA 保留所有地区的官方 NCNN OCR 模型，不打包 OCR 目录中的 ONNX 文件，也不附带模型转换器；其他 ONNX 推理模型与原生库保留。APK 仍内置 Python、Mower、MAA，首次启动无需额外下载运行环境。

更新备份会在验证成功后自动清理：Mower 等新版本 WebUI 启动就绪，MAA 核心与资源等首次任务正常完成。失败、取消或尚未验证时保留；配置备份和用户数据不受影响。

### Android 活动导航与主题验证

支持 `maa_navigation` 的宿主在 MAA 空闲时接收非空任务对象，每个任务定义必须是 JSON 对象。已安装资源或增量缓存存在 `resource/tasks/` 目录时，导航写入当前组件的 `cache/resource/tasks/tasks.json`；旧式布局仍写入 `cache/resource/tasks.json`。宿主保留其他任务和 OCR 热修复文件，原子替换导航后确认 `AsstLoadResource` 成功，再允许调用方继续提交任务。加载返回失败或抛出异常时，恢复旧文件的原始内容；原来没有文件时移除新文件，并向调用方报告失败，不自动重试。本地旧导航超过 4 MiB 时拒绝替换并保留原文件。

旧宿主通过组件打包和服务重启加载，导航与已加载组件相同时直接继续。资源整包更新仍经过 OCR 模型准备、组件打包和服务重启。Mirror酱资源来源复用 [MAA-Meow 的 MaaResource 接口](https://github.com/Aliothmoon/MAA-Meow/blob/4e6a4d910d8b5f0b34c9cce2e5cc08a9da4f4f1b/app/src/main/java/com/aliothmoon/maameow/data/datasource/update/MirrorChyanResourceDownloadUrlResolver.kt)；MAA-Meow 的 APK 更新接口不提供 Mower 核心组件。

亮暗主题切换遍历背景的实际图层数量，空涟漪背景保留原样。原生界面更新在主线程协程内完成，异常交回现有设置错误处理。离线回归覆盖空背景、多次往返切换、宿主 RPC 加载顺序、关卡拒绝诊断和导航缓存保留。
