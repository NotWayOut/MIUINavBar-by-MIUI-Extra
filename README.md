# MIUINavBar

基于 **libxposed API 101** 的 MIUI / HyperOS 小白条（手势栏）增强模块。

功能提取自 [MIUI-Extra-YukiAPI](https://github.com/Art-Chen/MIUI-Extra-YukiAPI)（原作者 [Art_Chen](https://github.com/Art-Chen)）并彻底重写：

- **Hook 层**：从 YukiHookAPI 迁移为 libxposed API 101 原生写法
- **界面**：从 PreferenceFragment 迁移为 [miuix](https://github.com/compose-miuix-ui/miuix)（Compose Multiplatform）风格

---

## 功能

### 基础

- **沉浸式手势栏**（模块总开关，默认开启）
  手势栏不再占位（通过修改导航栏 insetSize 实现，可能引入布局错误，慎用）。

- **小白条动画**（可选子功能，依赖沉浸式手势栏）
  开启后提供以下能力，数值参数修改后热刷新即可生效：
  - **自定义小白条状态**：分别配置「默认时 / 按下时 / 在桌面时」三组参数——自动透明程度、横向/纵向缩放、X/Y 轴偏移，以及对应的透明度、缩放、位移动画时长
  - **模糊材质**：在小白条上应用 MIUI 高级材质模糊（需系统开启高级材质；**仅 Android 14+ 显示，MIUI 14 上隐藏**）
  - **允许小白条跟手位移**：拖动小白条时跟随手指横向移动
  - **小白条动画增强**：小白条可突破手势栏一倍的范围活动（依赖跟手位移开启；效果参考 MIUI Extra 并做了位置校准）

### 其他

- **配置备份 / 恢复**：兼容 miuiextra 备份文件（JSON 格式，只识别已迁移的功能键，导入限制 `.json` 后缀）
- **重置配置**：将全部配置恢复为默认（只打开了沉浸小白条）
- **重启系统界面**：需要 root
- **隐藏桌面图标**：隐藏模块的桌面启动器图标

---

## 环境要求

| 项目 | 要求 |
|---|---|
| 框架 | 支持 libxposed API 101 的 Xposed 框架（如 LSPosed） |
| 系统 | miui14 a13 ~ os3 a15 |
| 作用域 | `com.android.systemui` |
| 权限 | root 仅用于「重启系统界面」快捷操作，小白条功能本身不依赖 root |

---

## 使用

1. 在 Xposed 管理器中启用 **MIUINavBar**，确认作用域包含 `com.android.systemui`
2. 打开模块：默认已开启「沉浸式手势栏」
3. 如需动画效果，开启「小白条动画」并按需调整参数

### 注意事项

- **数值参数**修改后即时生效；**开关类设置**（沉浸式手势栏、小白条动画、跟手位移、动画增强）建议重启系统界面后生效
- **OS2 → OS3**：官方新增了「小白条跟随」行为，如果不自行处理动画会被打断在卡片内
- miui14 a13为云适配，我手上并没有这种设备，参考miuiextra的逻辑
- 「重置配置」会写回默认值；若涉及总开关/动画开关变化，同样需要重启系统界面

---

## 构建

```windows
# Debug
.\gradlew assembleDebug

# Release（R8 混淆 + 资源压缩，版本号由 -P 覆盖）
.\gradlew :app:assembleRelease -PversionCode=105 -PversionName="1.0.5"
```

- 版本号默认值位于 `app/build.gradle.kts`，可用 `-PversionCode` / `-PversionName` 覆盖
- 签名配置从 `local.properties` 读取（缺失时 Release 退化为 debug 签名）

### 项目结构

```
app/src/main/java/io/github/NotWayOut/MIUINavBar/
├── MainHook.kt                 # libxposed 模块入口（SystemUI 进程）
├── App.kt                      # 模块 App 进程 / XposedService 绑定
├── activity/SettingsActivity.kt
├── config/Config.kt            # 配置键、默认值、RemotePreferences
├── hook/
│   ├── HomeHandleHooker.kt     # 小白条核心 Hook（insets、动画、跟手、位置校准）
│   ├── ChenInputEventDispatcher.kt  # 输入事件分发（移植自 MIUI Extra）
│   └── MiBlurCompatUtils.kt    # 高级材质模糊兼容（反射安全封装）
├── ui/                         # miuix 设置界面
└── utils/BackupUtils.kt        # 备份 / 恢复 / 重置
```

---

## 引用与致谢

- **[Art_Chen](https://github.com/Art-Chen)** — 原项目 [MIUI-Extra-YukiAPI](https://github.com/Art-Chen/MIUI-Extra-YukiAPI)（MIUI Extra）作者，小白条动画、沉浸式手势栏、自动透明度等功能的原始实现均来自该项目；喜欢他的作品可以 [请作者喝杯咖啡](https://afdian.com/a/art_chen)
- **[libxposed](https://github.com/libxposed)** — 提供 API 101 及官方示例模块的 Hook 写法参考
- **[LSPosed](https://github.com/LSPosed/LSPosed)** — 提供远程首选项与模块服务框架
- **[miuix](https://github.com/compose-miuix-ui/miuix)**（Apache-2.0）— Compose Multiplatform 风格 UI 组件库
- **[YukiHookAPI](https://github.com/HighCapable/YukiHookAPI)**（fankes）— 原项目使用的 Hook 框架
- **[XiaomiHelper](https://github.com/HowieHChen/XiaomiHelper)** — 关于页参考
- **[Android Open Source Project](https://cs.android.com)** — Google

---

## 许可证

本项目遵循上游项目的 **AGPL-3.0** 许可证，详见 [LICENSE](LICENSE)。

使用或转载代码时请遵守相关开源许可证条款。
