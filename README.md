# 白驹换机 · Baiju Huanji

<p align="center">
  <img src="docs/icon.png" width="128" alt="白驹换机图标" />
</p>

免电脑、局域网直传的 Android 换机工具：把旧设备上的**应用（APK + 数据）**、**文件 / 文件夹**、**WiFi**、**联系人**、**录音**、**图片**、**视频**直接传到新设备并恢复。全程不经过电脑、不依赖互联网，只需要两台设备在同一局域网或热点下，并拥有 Root 权限。

> 当前版本：**v1.12**（`versionCode 13`）  
> 应用包名：`com.minanol.migrate`  
> 最低系统：Android 7.0（API 24），目标 API 34

## 功能特性

### 应用迁移
- 「传应用」按应用勾选，应用与数据分开：勾选应用默认不勾数据，可按需单独勾选数据。
- 分别显示应用包大小与数据大小；数据大小异步统计、列表实时刷新。
- 接收端恢复应用 APK 后写入数据目录，自动修正属主、权限和 SELinux 上下文。
- 恢复完成后逐项核对 MD5，只有双方握手且 MD5 一致才标记「已传过」。
- 「已传过」仅在本次 App 运行生命周期内有效，重新打开即失效；至少完成一个应用恢复并恢复成功后，才出现「仅未完成」快捷筛选。

### 文件传输
- 发送端 / 接收端与「传应用」同级提供「传文件」入口，共用同一个连接会话。
- 按旧设备 `/data/media/0` 的真实目录树浏览，文件夹和文件平等作为原子；勾选文件夹自动包含其下完整路径树与文件。
- 目标路径下缺少任意上级目录时，接收端自动逐级复刻创建（含属主、权限、SELinux 上下文）。
- 目标已存在同名文件或非空文件夹时，发送端弹窗让用户选择「跳过」或「替换」，可连续处理多组冲突。
- 文件列表支持四种排序：按字母、按大小（文件夹包含内部所有文件的总大小）、按类型（文件夹 → 无扩展名 → 按扩展名分组）、按时间（修改时间新 → 旧）。
- 每项同时显示大小（文件大小 / 文件夹总大小）与修改时间戳。

### WiFi / 联系人 / 录音 / 图片 / 视频
- 在发送端与「传应用」「传文件」同级的分类栏中，提供「传WiFi」「联系人」「传录音」「传图片」「传视频」五个入口。
- **传WiFi**：通过 Root 读取旧设备已保存的 WiFi 配置（SSID、加密方式、密码、隐藏网络等），接收端用 `cmd wifi add-network` 写入；EAP 企业网络自动跳过。
- **联系人**：读取旧设备联系人并按拼音首字母排序，接收端通过系统联系人 Provider 批量写入姓名与号码。
- **传录音**：快速扫描 `/data/media/0` 下的音频文件，可按「名称 / 时间」切换排序。
- **传图片**：快速扫描 `/data/media/0` 下的图片文件，可按「时间 / 文件夹」切换排序（按文件夹分组显示，带「文件夹 · N 张」分组标题）。
- **传视频**：快速扫描 `/data/media/0` 下的视频文件，可按「时间 / 大小」切换排序。
- 所有种类共用同一个选择队列与「开始传输」序列：可以同时勾选应用、文件、WiFi、联系人、录音、图片、视频后一次发出。
- 每个分类标签右上角带橙色数量角标，实时显示该分类已选中的项目数（超过 99 显示 `99+`）；底部同步汇总「已选 N 项 · 各类明细」。

### 连接与传输
- 发送端或接收端都可以开热点（默认热点名 `Kuaichuan`，密码 `12345678`），控制通道自动发现对端。
- 两端都会显示握手速率（Link speed）与实时传输速度；控制通道每 4 秒保活并互报速率。
- 不主动关闭 WiFi，尽量保持设备联网；退出传输后恢复原有网络 / 热点状态。
- 前台服务 + WakeLock + 通知进度，退到后台仍可继续传输。
- 文件通过 `tar` 流式传输，接收端落盘前进行路径安全校验（禁止 `..` 与 `Android` 目录），接收后回传 MD5 供发送端校验。

## 使用方式

1. 在两台设备上安装 `BaijuHuanji-v1.12.apk`，并授予 Root 权限、通讯录权限与通知权限。
2. 旧设备选择「发送端 · 旧设备」，新设备选择「接收端 · 新设备」；一端开热点，另一端连接该热点。
3. 发送端顶部可在「传应用 / 传文件 / 传WiFi / 联系人 / 传录音 / 传图片 / 传视频」之间切换（传输中不可切换），各分类的选择会累计并显示在标签角标上，可混合勾选后一起开始传输。
   - **传应用**：勾选要迁移的应用，按需勾选「数据」。
   - **传文件**：进入目录树勾选文件或文件夹；遇到同名冲突按弹窗选择「跳过 / 替换」。
   - **其他分类**：按需勾选 WiFi、联系人、录音、图片、视频，可切换排序方式查找。
4. 等待接收端完成恢复。传输结束后确认结果，再退出传输界面恢复原网络。

> 微信、QQ 等强校验应用的数据迁移后可能仍需在目标端重新登录或验证；建议迁移前先在旧设备做好备份。

## 构建

项目不使用 Gradle，使用 `build.sh` 完成 `aapt2 → javac → d8 → zipalign → apksigner` 全流程。

### 依赖
- JDK 17
- Android SDK build-tools（含 `aapt2`、`zipalign`、`lib/d8.jar`、`lib/apksigner.jar`、`core-lambda-stubs.jar`）
- Android 34 平台 `android.jar`

### 构建命令

```bash
# 方式一：通过环境变量指定工具路径
export JAVA_HOME=/path/to/jdk-17
export ANDROID_BUILD_TOOLS=/path/to/android-sdk/build-tools/34.0.0
export ANDROID_JAR=/path/to/android-sdk/platforms/android-34/android.jar
bash build.sh

# 方式二：使用仓库外同级的 tools/ 目录（如 ../tools/sdk/android-14、../tools/jdk17）
bash build.sh
```

输出 APK：`dist/BaijuHuanji-v1.12.apk`。首次构建时若不存在 `keystore.jks`，脚本会自动生成调试签名密钥（不纳入版本库）；正式分发请替换为自己的签名密钥。

## 项目结构

```text
.
├── AndroidManifest.xml          # 应用清单（包名、权限、前台服务）
├── build.sh                     # 无 Gradle 构建脚本
├── docs/icon.png                # 应用图标预览
├── res/
│   ├── drawable/                # 卡片、按钮、角标等 XML drawable
│   ├── layout/                  # 首页 / 发送端 / 接收端 / 文件页 / 分类选择页布局
│   ├── mipmap-*/ic_launcher.png # 多分辨率应用图标
│   └── values/                  # 颜色、字符串、主题
└── src/com/minanol/migrate/
    ├── MainActivity.java        # 单 Activity 界面与交互逻辑
    ├── SenderEngine.java        # 发送端：热点发现、应用/文件传输、MD5 校验、冲突询问
    ├── ReceiverEngine.java      # 接收端：控制通道、落盘恢复、权限上下文修正
    ├── NetAgent.java            # 热点 / WiFi 管理与速率获取
    ├── KeepAlive.java           # 前台服务、通知、WakeLock 保活
    ├── MigrateService.java      # 前台服务实现
    ├── AppInfo.java             # 应用信息模型与安装包/数据扫描
    ├── Proto.java               # 控制协议读写与格式化工具
    ├── Root.java                # Root shell 封装
    └── Hub.java                 # 跨界面共享状态单例
```

## 权限说明

| 权限 | 用途 |
| --- | --- |
| `INTERNET` / `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` | 局域网 Socket 通信、热点与 WiFi 状态管理 |
| `QUERY_ALL_PACKAGES` | 列出设备上已安装应用供勾选迁移 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` | 后台持续传输 |
| `POST_NOTIFICATIONS` | 显示传输进度与结果通知 |
| `READ_CONTACTS` / `WRITE_CONTACTS` | 发送端读取联系人；接收端写入恢复联系人 |
| `WAKE_LOCK` | 传输过程中保持 CPU 唤醒 |
| Root (`su`) | 读取应用数据、APK 与 `/data/media/0` 文件，并在接收端写入恢复 |

## 说明与免责声明

- 本项目仅用于迁移自有设备上的数据，请确保你对两台设备均拥有合法控制权。
- 所有传输都只发生在本地局域网内，应用不会上传或收集任何用户数据。
- 应用数据恢复依赖 Root 与系统版本兼容性，不同 ROM 的行为可能存在差异；重要数据请提前备份。
- 图标为水彩风格的白马标识，仅用于本项目视觉识别。

## License

[MIT](LICENSE) © 2026 Minanol
