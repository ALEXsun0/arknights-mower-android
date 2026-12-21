# Android 独立发行

Mower 主仓发布后发送 `mower-release` 通知。Android APK 工作流从默认分支 `main` 检出宿主源码，读取 `client_payload.tag`，只从 [Mower 主仓 Release](https://github.com/ArkMowers/arknights-mower/releases) 下载该标签对应的 Android ARM64 完整更新包。标签须为 `vX.Y.Z` 或 `vX.Y.Z-alpha.N`。标签缺失、格式错误、发行尚未公开、返回标签不符、缺包或摘要校验失败时，工作流停止，不会改用 Nightly 或其他版本。发行清单的 `channel` 为 `beta`，实际标签记录在 `bundled.mower.tag`。

手动运行 [Android APK](../.github/workflows/android-apk.yml) 时，所选分支提供宿主源码。`mower_channel` 决定内置的 Mower 版本和 APK 发行类型。

| 手动选择 | 内置 Mower | 发布方式 |
| --- | --- | --- |
| `alpha`（默认） | MowerRelease 的 `dev` 索引指定的 Nightly | 普通版 |
| `beta` | 按发布时间选择主仓最新的正式版或公测版 | 普通版 |
| `dev` | 与 `alpha` 相同，校验包内提交与 Nightly 标签 | 开发版 |

工作流只接受主仓通知和手动触发。MAA 使用官方公测渠道最新的 Android ARM64 组件。自动发布以最近的普通版 APK 为准。若通知指定的 Mower 版本更低，或无法识别上一普通版的内置版本，工作流停止。若普通版内置 Nightly，先比较基础版本。重发相同基础版本的通知时，只有更新包中的提交与 Nightly 标签的提交前缀一致才继续。提交不同或缺失时，需等待更新的主仓版本。Mower、MAA 和 Python 兼容接口都未变化时跳过发布。需要重试指定版本时，确认附件可用后重新发送相同标签的通知。手动选择 `beta` 时先核对最新发行是否为目标版本。

收到有效触发且需要构建时，依次构建 ARM64 Python 运行环境、校验 Python 兼容接口、组装并校验沿用原签名的 Release APK。APK、Python 兼容 ZIP、发行元数据上传完毕后才公开 Release。只刷新内置组件时保留宿主更新标识，避免要求现有用户更新 APK。

Android 宿主回归测试由 [Android host tests](../.github/workflows/android-host-tests.yml) 在 PR、main 推送或手动触发时运行，分别检查 Android 原生、Python 和 WebUI。Android 原生检查使用 JDK 21、SDK 36 执行 JVM／Robolectric 单元测试，无需设备、发行签名或完整运行时包；失败时保留测试报告七天。Python 和 WebUI 测试使用该提交中保存的源码与依赖，不执行发行准备，也不下载替换为最新 Mower。这些测试用于验证 Android 仓库的改动；依赖上游内部函数、调度状态或测试替身的断言不作为新版 Mower 发行的阻断条件。

[Android APK](../.github/workflows/android-apk.yml) 和[本地构建脚本](../scripts/build.sh) 在应用上游发行快照后不运行上述 Python 和 WebUI 回归测试，只检查实际包的兼容性与构建产物：更新包协议及摘要、Mower 调用的 MAA Python 接口、Android 使用的 MAA 原生符号、WebUI 组件更新支持及同源 API 地址。云端在下载运行时包和恢复签名密钥之前先执行 Android 原生单元测试，通过后再组装 APK，继续执行 Release lint、运行包摘要与 APK 签名校验。这些检查失败仍会停止构建；它们不代表已验证上游全部业务行为或手机实机任务。

Mower 主仓库只发布 Android 热更新 ZIP，正文链接到本仓库 Releases，不再转存 APK / Python 包。Mower 主仓主动通知需要有目标 Android 仓库权限的 `ANDROID_RELEASE_TOKEN`；缺少该 Secret 时使用 Android 手动入口。验证时运行 Android APK 的 workflow_dispatch 并保持 publish=false；不会公开新版本。

手动发布开发版时选择 `mower_channel=dev`、`publish=true`；`publish=false` 仅验证构建。开发版使用 `v版本-dev.版本代码` 标签，标记为 Pre-release，保留普通版的 Latest 标记并沿用固定签名。普通版和开发版共享递增 versionCode。
