# AGENTS.md — MIUINavBar

基于 **libxposed API 101** 的 MIUI / HyperOS 小白条（手势栏）增强 LSPosed 模块。
从 [MIUI-Extra-YukiAPI](https://github.com/Art-Chen/MIUI-Extra-YukiAPI) 提取小白条功能并彻底重写：Hook 层为 libxposed API 101 原生写法，UI 为 miuix（Compose Multiplatform）风格。

## 必用技能

处理本项目的任务时必须加载以下技能，不要凭记忆猜测 API：

- **lsposed-module-dev** — 所有 Hook / 元数据 / 热重载 / libxposed 相关任务
- **miuix-guidance** — 所有设置界面 / 弹层 / 主题相关任务

## 技术栈与版本

| 项 | 值 | 备注 |
|---|---|---|
| AGP | 9.2.1 | |
| Kotlin | 2.4.20（compose compiler 插件） | |
| libxposed api/service | **101.0.0** | Maven Central 最新为 102.0.0；升 102 前先评估（见下文热重载） |
| miuix | **0.9.4**（稳定版） | 与 miuix-guidance 技能版本线对齐；勿升 0.9.5-rc 系列，需迁移 `miuix-icons-symbol` |
| minSdk / targetSdk / compileSdk | 31 / 35 / 37 | |
| 包名 | `io.github.NotWayOut.MIUINavBar` | |
| xposed 元数据 | `app/src/main/resources/META-INF/xposed/`（module.prop、java_init.list、scope.list） | `minApiVersion=101`、`targetApiVersion=101`、`staticScope=true`（scope.list 非空） |

## 构建与验证

```powershell
# Debug
.\gradlew assembleDebug

# Release（R8 混淆 + 资源压缩），版本号由 -P 覆盖
.\gradlew :app:assembleRelease -PversionCode=100 -PversionName="1.0.0"
```

- **用户经常要求「改完不用编译，我自己来」**：除非明确要求编译，否则只改代码并说明未编译。
- 编译通过 ≠ 运行验证。Hook 生效、SystemUI 稳定性、远程配置同步等真机行为无法本地验证，交付时必须明确区分「已编译通过」与「未真机验证」。

## miuix 0.9.4 已验证的 API 用法（0.9.1 时代反编译核实，0.9.4 编译通过沿用）

技能文档固定参考 0.9.5-rc04，本项目用 **0.9.4**，以下签名已用 javap 反编译核实：

- `Card` 有带 `onClick` 的重载，支持 `showIndication = true` 与 `pressFeedbackType = PressFeedbackType.Tilt`（触碰倾斜反馈）
- `CardDefaults.defaultColors(...)` 可用
- `BasicComponent` 存在且可用于列表行
- `OverlayDialog` 弹层需放在 Miuix `Scaffold` 下（默认 popup host）
- 右下角溢出大图标卡片的实现参照 `HyperEars-1\system-module\...\MiuixDashboardScreen.kt`

若决策升级 miuix，先核对 miuix-guidance 的迁移说明（rc04：构件坐标变化 + 两个图标 Symbol 改名）。

## 图标与图片资产约定

- **不引入 `material-icons-extended`**（约 30MB）。需要的 Material 图标按原始 24dp path 转成 vector drawable，已有：`ic_check_circle_outline.xml`（CheckCircleOutline）、`ic_error_outline.xml`（ErrorOutline）。新图标照此办理。
- **下载的图片必须校验 magic bytes**：GitHub 头像常返回 JPEG 内容却存成 `.png`，AAPT 会编译失败。校验 `89 50 4E 47`，JPEG（`FF D8`）需重编码为真 PNG。
- 头像放在 `res/drawable-nodpi/`。

## 字符串资源约定

- 中文在 `res/values/strings.xml`，英文在 `res/values-en/strings.xml`，**两套必须同步修改**。
- **新增字符串键前先 grep 两套文件确认无重复**（曾因与 Fuck_Home 已有键冲突导致构建失败）。
- 文案改动通常中英各一份，且多数情况下用户不要求编译。

## Hook 层健壮性约定（历史教训，必须遵守）

代码在 `app/src/main/java/io/github/NotWayOut/MIUINavBar/`：

| 路径 | 职责 |
|---|---|
| `hook/HomeHandleHooker.kt` | 小白条核心 Hook（insets、动画参数、模糊材质） |
| `hook/ChenInputEventDispatcher.kt` | 输入事件分发（移植自 MIUI Extra） |
| `hook/MiBlurCompatUtils.kt` | 高级材质模糊兼容 |
| `config/Config.kt` | 配置键与远程偏好读写 |
| `ui/` | miuix 设置界面（Common.kt 含状态卡、确认弹窗等公共组件） |
| `utils/BackupUtils.kt` | 备份/恢复（兼容 miuiextra JSON 格式，只识别已迁移功能） |

1. **反射构造不写死参数个数**：按构造器实际签名匹配参数（Android 15 起 `InputChannelCompat$InputEventReceiver` 首位多了 `name`，写死 4 参会炸 SystemUI），不要依赖 `SDK_INT` 判断 ROM 回移风险。
2. **Hook 初始化包 `runCatching`**：初始化失败只降级功能，不允许异常冒泡炸 SystemUI。
3. **高频回调禁止打日志、禁止每次事件 stat 文件**：曾有回调刷屏日志和「点一下就刷新」的性能问题。
4. **配置热刷新机制**：设置侧写配置后发 `ACTION_CONFIG_CHANGED` 广播 → Hook 侧置 `settingsDirty = true` → 下一次交互读取一次；`hasFileChanged()/reload()` 轮询保留但限流最多每 2 秒一次（广播未送达的框架兜底）。
5. 改动主开关 / Hook 结构需重启 SystemUI；动画参数类修改靠热刷新即时生效。README/主页文案已按此区分。

## 跨项目同步

工作区内 `E:\workspace\Fuck_Home_api101` 是同作者的姊妹项目（包名 `cn.fuckhome.xiaowine`），用户经常要求把本项目的 UI 改动（状态卡、关于页、图标）同步过去：

- 同步时注意对方的字符串键可能已存在（用不同键名，如 `ModuleVersionLine`）
- 对方的字符串在 `values`（英文）+ `values-zh-rCN`（中文），与本项目结构不同
- 参考项目：`HyperEars-1`（头部卡片、关于页样式）、Hyper Helper 源码在 `HowieHChen/XiaomiHelper`（本地无副本，按需拉取）

## 其他

- **当前 releases 版本：1.0.4（versionCode 104）**；构建时用 `-PversionCode=105 -PversionName="1.0.5"` 覆盖，不要用 `app/build.gradle.kts` 里的默认值（仅是兜底）
- 版本号默认值在 `app/build.gradle.kts`，签名配置从 `local.properties` 读取（缺失时 release 退化为 debug 签名）
- 相关技能如需补充实战经验（如上表 Hook 约定），更新用户级技能目录 `C:\Users\NotWayOut\.config\kilo\skills\` 下对应 skill 的 references
