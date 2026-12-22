# Way4Dive — 开源安卓版 OpenAI Skydive

免 Root，动口不动手，用任意大模型帮你操作手机。

<!-- Demo 视频 / GIF 占位：上传后在这里粘贴视频链接或插入 GIF。 -->

[![立即下载 APK](https://img.shields.io/badge/立即下载_APK_↓-16803C?style=for-the-badge&logo=android&logoColor=white)](https://github.com/way-adventurer/way4dive/releases/latest/download/Way4Dive-v0.1.0-alpha.apk)

**Android 11 及以上** · 下载后点开 APK 安装，无需 Root。

## 2 分钟配好模型与语音

### 1. 开启权限

打开 Way4Dive，在首页依次点「无障碍服务」「悬浮窗」「麦克风」旁的「去开启」。无障碍服务让它能帮你点击和滑动，悬浮窗让你在其他应用里也能叫它。

荣耀、小米等手机若提示「受限制的设置」，打开系统设置里的「应用详情 → Way4Dive」，点右上角 ⋮，选择「允许受限制的设置」，再回来开启权限。

### 2. 填入自己的模型 API Key

打开「模型设置」，选 Qwen4、OpenAI、Gemini、Claude 或 OpenRouter，粘贴对应平台的 API Key。想用自己的服务？选「自定义」，填入 OpenAI 兼容接口地址、模型 ID 和 Key。

点「测试主模型」测试连接。看到「文本连接成功」或「流式探测成功」后，点「保存配置」。要让它看懂屏幕，请选支持图片的模型。

### 3. 开启免费云端语音（推荐）

在「模型设置 → 语音识别（ASR）」选「云端 ASR」，再选 **SiliconFlow**，保留默认模型 `FunAudioLLM/SenseVoiceSmall`。

粘贴 [SiliconFlow API Key](https://cloud.siliconflow.cn/account/ak)，点「测试 ASR 连接」，通过后点「保存配置」。

国内通常可直连，无需代理。语音交给云端识别，刷视频时能减轻手机负担，流畅度取决于机型和网络。免费政策以 [SiliconFlow 价目表](https://www.siliconflow.cn/pricing) 为准。

### 4. 启动悬浮胶囊

回首页点「启动 Way4Dive 悬浮胶囊」，切回桌面，点亮胶囊上的麦克风，看到青色声波就可以说话：

- “把音量调到 40。”
- “往上滑一下。”
- “打开微信，给小林发消息说我快到了。”

执行中可以随时插话。比如刚说完调音量，马上改口说“等等，调到 20”，或直接说“停止”。

> 看屏时，屏幕内容会发给你选择的模型。开启云端语音后，语音片段会发给识别平台。请避开密码、支付等敏感页面。

## 三个亮点

- **持续语音** · 麦克风点亮一次，随时接着说、改口或叫停。
- **实时看屏** · 边看屏幕变化边操作，下一步出来就能执行。
- **自由切换模型** · 换个平台或接入自建服务，都用自己的 Key。

## 从源码构建

1. 安装 JDK 17、Android SDK 35（含 Build Tools 34.0.0 和 35.0.0）和 Gradle 8.9。
2. 在项目根目录运行 `gradle :app:assembleDebug`。
3. 安装 `app/build/outputs/apk/debug/app-debug.apk`。

[MIT 许可](LICENSE) · 喜欢 Way4Dive，欢迎点个 Star ⭐
