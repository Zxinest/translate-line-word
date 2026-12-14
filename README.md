# Translate Line Word · Windows 划词翻译

在文档、网页或 PDF 中选中文字，按 **Ctrl+Q**，在鼠标附近查看译文。新配置默认使用谷歌翻译，无需填写密钥。中文选区默认译成英文，其他语言默认译成简体中文。

本项目基于 [ahatem/QTranslate](https://github.com/ahatem/QTranslate/tree/9e64e5e97ca45e2563b90ee24cca0a3fd185f56a) 二次开发，保留原有插件、服务选择器和多译文对照。此分支重点支持 Windows x64。上游安装包不包含这里的定制改动。

## 使用

1. 按下方步骤构建便携包，完整解压到可写目录，启动 `QTranslate/QTranslate.exe`。不要只移动 EXE。若已运行其他版本，先从托盘退出。
2. 选中文字后按 **Ctrl+Q**。也可以在设置中启用拖选后显示翻译图标。弹窗右上角的齿轮可直接打开设置。
3. 在 **设置 → 服务与预设** 切换谷歌、必应、AI Translate 等服务。若中英混排或短句的方向判断有误，可在弹窗中手动切换语言。

Windows 版先尝试读取前台窗口公开的选区，Word 另有专门的读取路径。读取失败时尝试复制并恢复剪贴板。纯图片、受保护文档或无法复制的内容可能无法取词。

## 使用自己的 AI 模型

打开 **设置 → 插件 → AI 翻译服务 → 配置**，选择平台或自定义接口，填写 API 密钥。刷新模型目录并选择模型，保存后在服务预设中启用 **AI Translate**。

| 服务 | 配置提示 |
| --- | --- |
| 腾讯云 TokenHub | 选择 `hy-mt2-pro` 和 OpenAI Chat (max_tokens)，使用内置翻译提示 |
| DeepSeek | 可选独立的 DeepSeek 服务，也可在 AI Translate 里配置 |
| OpenAI、Claude、Gemini | 按模型选择 Chat Completions、Responses、Anthropic Messages 或 Gemini 接口 |
| 百炼、自建网关或其他兼容服务 | 使用平台提供的推理地址和模型 ID。目录不可用时可手填模型 |

模型目录由平台提供，实际可用性及计费取决于账号权限。使用在线翻译会把选区发送给所选服务，多服务对照会发送给多个服务。避免翻译敏感内容。便携目录可能保存历史和密钥，分发时仅使用全新构建的原始 ZIP。

## 在 Windows 构建

使用 PowerShell 7 和完整的 x64 JDK。已验证 Gradle 使用 JDK 21，打包时使用 JDK 25 的 `jlink`、`jpackage`。Windows 取词助手还需 .NET Framework 4.x 的 x64 编译器及 WPF 自动化组件。首次构建需要联网下载依赖。

```powershell
git clone https://github.com/Zxinest/translate-line-word.git
Set-Location translate-line-word
.\gradlew.bat test assemblePortable --no-configuration-cache
if ($LASTEXITCODE) { throw 'Gradle 构建失败' }

$version = '1.5.0'
$out = Join-Path $PWD ('build/windows-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
.\.github\scripts\package-windows.ps1 -PortableOnly -Version $version `
    -PortableArchive "build/release/QTranslate-$version.zip" -OutputDirectory $out
.\.github\scripts\verify-windows-package.ps1 -Version $version -PackageDirectory $out
Get-Item "$out/QTranslate-$version-windows-x64.zip"
```

验证脚本会检查常见个人数据路径，再从独立解压目录测试内置 Java 和 EXE 两个入口。只检查 ZIP 条目名时添加 `-ArchiveOnly`。

## 来源与许可

感谢 Ahmed Hatem 和 QTranslate 贡献者。本分支沿用 [MPL 2.0](LICENSE)。参见 [版权声明](NOTICE.md)、[第三方许可](THIRD_PARTY_LICENSES/) 和 [上游英文说明](README.upstream.md)。上游说明中的下载链接指向原项目。
