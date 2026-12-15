# 川工商小助手

为四川工商学院学生开发的校园 App。首页按时间排列今天的课程和作业，课表、成绩和待办同步后可以离线查看。

支持 Android 8.0+ 和 iOS 16+。手机直连学校教务系统、学习通和趣智校园。

[更新日志](CHANGELOG.md)

打开应用或返回前台时，手机每 24 小时最多向 GitHub 查询一次最新正式版。发现新版本后，点击「查看更新」可前往 [GitHub Release](https://github.com/Voltucit/StbuHelper/releases/latest) 查看说明并手动下载。应用不会自动下载或安装更新。

## 快速上手

1. 在「我的」连接学校账号，下拉刷新课表，查看整学期课程、考试和成绩。手动添加的课程会保留。
2. 连接学习通，在「学习 → 待办 → 课程追踪」选择要同步的课程。默认追踪全部课程，列表同时显示课程名和授课教师。
3. 在「我的 → 设置」开启作业提醒，调整学期、冬夏作息、主题、夜间模式和背景亮度。

首页的「接下来」列出最多三项未来截止的作业。待办只显示有明确截止时间、尚未过期的未交作业。App 每隔 12 小时自动检查一次作业，iOS 在返回前台时检查。遇到学习通验证码时，从待办页完成官方验证后重新同步。

桌面组件「下一节课」显示今天的课程，「未完成作业」显示追踪课程里最早截止的一项。点按组件可打开本周课表或待办。无课和作业完成时的提示语可在设置里自定义。

## 校园生活

在「生活」查看趣智校园余额，选择月份查询消费账单。点击「充值」会打开支付宝，返回后自动刷新余额。

Android 支持扫码绑定洗澡器和饮水机。开启蓝牙，选择设备，读取水表状态后点击开始。设备面板显示预扣金额，实际消费以账单为准。遇到断线或自动停水，可在原设备上点击「重新读取水表」。iOS 用户可通过趣智校园官方 App 用水。[蓝牙水表与账单](docs/蓝牙水表与账单.md)

## 账号与数据

各平台独立登录，有效会话保存在手机上。Android 使用 Keystore 保护保存的凭据，iOS 使用钥匙串保存会话。学习通接入为只读。导出的学习数据备份不含密码、登录令牌或 Cookie。

Android 输入时若键盘反复收起，可在「我的 → 设置」开启输入法兼容模式。vivo 和 iQOO 的 Android 16 及以上设备默认开启。

## GitHub Actions 构建与发布

打开 **Actions → Build & Release → Run workflow**，选择分支和 `mode`。默认只构建 Android 调试包。

| mode | 执行内容 |
| --- | --- |
| `apk-debug` | 构建 Android Debug APK |
| `apk-release` | 构建 Android Release APK |
| `ipa` | 构建 iOS 侧载 IPA，仅含主应用 |
| `both` | 并行构建 Release APK 和侧载 IPA |
| `draft` | 构建双端安装包，附到 GitHub Release 草稿，供你确认后发布 |
| `publish` | 构建双端安装包，上传两个附件后直接公开发布 |

**版本标签可选。** `version_tag` 留空时使用 [AppConfig.java](buildSrc/src/main/java/cn/stbu/config/AppConfig.java) 的 `VERSION_NAME`。填写 `0.4.7` 或 `v0.4.7` 时，GitHub 标签保留输入格式，Release 标题为 `v0.4.7`，两端安装包版本均为 `0.4.7`。手填版本只对这次运行生效，不修改仓库文件和 Android 的 `VERSION_CODE`。

### 发布新版本

1. 在 [CHANGELOG.md](CHANGELOG.md) 顶部添加对应版本的二级标题，例如 `## 0.4.7` 或 `## 0.4.7 - 2026-12-15`。正文用 `###` 分组。发布 Android 新版时记得递增 `VERSION_CODE`，将改动推送到 GitHub。
2. 选择 `draft` 或 `publish`。工作流提取该版本标题下的正文，到下一个二级标题为止。缺少更新说明、构建失败或附件不全时会停止。已有同标签的草稿或正式发布会保留。
3. 从运行摘要打开 Release。如果选了 `draft`，核对说明和附件后点击 **Publish release**。

每次构建的安装包也可在运行详情的 **Artifacts** 下载，保留 7 天。未配置 Android 签名时，`publish` 会公开附上 `StbuHelper-release-unsigned.apk`，需要签名后安装。想在本地签名时，可选 `draft`，在草稿里替换 APK 后再发布。

### Android 发布签名

要让 Actions 签名，在仓库 **Settings → Secrets and variables → Actions** 中添加以下四个 Repository secrets。覆盖安装已有版本时，使用原发布密钥。

| Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | `storeFile` 指向的密钥文件，编码为 Base64 |
| `ANDROID_KEYSTORE_PASSWORD` | `storePassword` |
| `ANDROID_KEY_ALIAS` | `keyAlias` |
| `ANDROID_KEY_PASSWORD` | `keyPassword` |

在项目根目录用 PowerShell 将已有密钥文件转为 Base64 并复制到剪贴板。请将路径换成你的实际 `storeFile`。

```powershell
$keystorePath = (Resolve-Path -LiteralPath 'signing/stbu-helper-release.jks').ProviderPath
Set-Clipboard -Value ([Convert]::ToBase64String([IO.File]::ReadAllBytes($keystorePath)))
```

将剪贴板内容粘贴到 `ANDROID_KEYSTORE_BASE64`。如果只配置了部分签名信息，工作流会提示缺少的项目。

### 在 Windows 上安装 iOS 侧载包

用 AltServer 将 AltStore Classic 安装到 iPhone。把 IPA 传到手机，在 AltStore 的 **My Apps** 点击 **+**，选择 IPA 并用自己的 Apple ID 签名。需要桌面组件时，请使用下方的 Xcode 工程。[AltStore Windows 安装说明](https://faq.altstore.io/altstore-classic/how-to-install-altstore-windows)

## 本地开发

Android 使用 Kotlin 和 WebView，iOS 使用 Swift 和 WKWebView。两端共用 [前端页面](app/src/main/assets/frontend)，各页面放在 `pages/`，公共模型、路由和样式放在 `shared/`。

### Android

使用 JDK 17 和 Android SDK 35，在 IDEA 中通过根目录的 `settings.gradle.kts` 导入工程。发布前将 `keystore.properties.example` 复制为 `keystore.properties`，填写密钥路径、别名和密码。

软件名、版本号和图标资源在 [AppConfig.java](buildSrc/src/main/java/cn/stbu/config/AppConfig.java) 中配置。自定义图标可放入 `app/src/main/res/drawable-nodpi/`，将 `ICON_RESOURCE` 设为对应的资源名，例如 `@drawable/my_logo`。

### iOS

在 Mac 上安装 Xcode 和 [XcodeGen](https://github.com/yonaskolb/XcodeGen)，从仓库根目录执行以下命令。

```sh
cd ios
xcodegen generate
open StbuHelper.xcodeproj
```

在 Xcode 的 Signing & Capabilities 中，为 `StbuHelper` 和 `StbuWidgets` 选择同一签名团队。真机安装时，两者须使用同一个已注册的 App Group。若默认标识无法注册，在 `ios/project-base.yml` 修改 `STBU_BUNDLE_ID`，在 `ios/project.yml` 修改 `STBU_APP_GROUP` 后重新生成工程，再运行 `StbuHelper` scheme。组件扩展随主应用安装。XcodeGen 会从现有项目图标生成 iOS 图标。

### IDEA 运行配置

| 运行配置 | 打包方式 | 输出 |
| --- | --- | --- |
| Android Debug | `:app:publishDebug` | `app/Debug/`（APK） |
| Android Release | `:app:publishRelease` | `app/Release/`（APK） |
| iOS Debug | Xcode 模拟器构建 | `ios/Debug/StbuHelper.app` |
| iOS Release | Xcode 真机归档和签名导出 | `ios/Release/StbuHelper.xcarchive` 与 `StbuHelper.ipa` |

Android 打包可直接运行。iOS 配置需要 macOS、Xcode、XcodeGen 和 IDEA Shell Script 插件。

iOS Release 默认按 App Store Connect 方式签名并导出到本地。请在该运行配置的环境变量中设置 `STBU_IOS_TEAM` 为你的 Apple 开发团队 ID，并在 Xcode 配好主应用、组件目标及共用 App Group 的签名。如需让 Xcode 更新签名配置，再设置 `STBU_IOS_ALLOW_PROVISIONING_UPDATES=1`。

若要用 iPhone 调试，可在 iOS Debug 配置里设置 `STBU_IOS_DEBUG_DEVICE=1` 及 `STBU_IOS_TEAM`，将签名后的 Debug IPA 和归档输出到 `ios/Debug/Device/`。默认的模拟器 `.app` 用于 iOS Simulator。如需自定义导出方式，可将 `STBU_IOS_EXPORT_OPTIONS` 指向 Xcode 导出的本机 plist，例如 `ExportOptions.local.plist`（相对于 `ios/`）。

[贡献者名单](CONTRIBUTORS.md) · [开源来源与许可](THIRD_PARTY_NOTICES.md)
