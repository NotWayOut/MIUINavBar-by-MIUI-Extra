# MIUINavBar

基于 **libxposed API 101** 的 MIUI / HyperOS 小白条（手势栏）增强模块。

本项目从 [MIUI-Extra-YukiAPI](https://github.com/Art-Chen/MIUI-Extra-YukiAPI)（MIUI Extra，作者 [Art_Chen](https://github.com/Art-Chen)）中**提取了小白条相关的部分功能**，并进行了彻底重写：

- Hook 层由 YukiHookAPI 迁移为 **libxposed API 101 原生写法**（`hook(executable).intercept { chain -> ... }`，无 `XposedHelpers` 封装）
- 界面由 PreferenceFragment 迁移为 **miuix（Compose Multiplatform）** 风格

## 功能

- **沉浸式手势栏**（模块总开关）：手势栏不再占位（通过修改 insetSize 实现，可能引入布局错误，慎用）；关闭时模块不挂载任何 Hook
- **小白条动画**：可选的动画增强子功能，依赖沉浸式手势栏开启 （注意os2到os3官方做了个小白条跟随，需要自己关掉）
- **自定义小白条状态**：分别配置「默认时 / 按下时 / 在桌面时」三组参数
  - 自动透明程度、横向缩放、纵向缩放、X/Y 轴偏移
  - 透明（模糊）动画时长、缩放动画时长、位移动画时长
- **小白条动画增强**：效果同miuiextra，但是效果更好（注意os2到os3官方做了个小白条跟随，需要自己关掉，不然除了在桌面以外的小白条动画都会被打断）
- **模糊材质**：在小白条上应用 MIUI 高级材质模糊（需系统开启高级材质）
- **配置备份 / 恢复**：支持miuiextra的备份文件，只识别已迁移功能（JSON 格式，导入限制 `.json` 后缀）

## 环境要求

| 项目 | 要求 |
|---|---|
| 框架 | 支持 libxposed API 101 的 Xposed 框架（如 LSPosed） |
| 系统 | miui14 a13 ~ os3 a15 (miui也很简单就是了，vibe一下，主要是我没有miui的设备了) |
| 权限 | Root（用于重启系统界面；小白条功能本身不依赖 Root） |
| 作用域 | `com.android.systemui` |

## 使用

1. 在 Xposed 管理器中激活 **MIUINavBar**，确认作用域包含 `com.android.systemui`
2. 打开模块，开启「沉浸式手势栏」（总开关）；如需动画效果再开启「小白条动画」并按需调整参数
3. 修改数值参数后小白条动画即时生效，开关类操作建议重启系统界面

## 编译

```bash
# Debug
.\gradlew assembleDebug

# Release（R8 混淆 + 资源压缩）
.\gradlew :app:assembleRelease -PversionCode=100 -PversionName="1.0.0"
```

默认值在 `app/build.gradle.kts` 中，也可在 `gradle.properties` 中取消注释 `versionCode` / `versionName` 长期覆盖。

签名配置从 `local.properties` 读取

### 引用与致谢

- **[Art_Chen](https://github.com/Art-Chen)** — 原项目 [MIUI-Extra-YukiAPI](https://github.com/Art-Chen/MIUI-Extra-YukiAPI)（MIUI Extra）的作者，小白条动画、沉浸式手势栏、自动透明度等功能的原始实现均来自该项目；喜欢他的作品可以 [请作者喝杯咖啡](https://afdian.com/a/art_chen)
- **[Android Open Source Project](https://cs.android.com)** — Google.
- **[libxposed](https://github.com/libxposed)** — 提供 API 101 及官方示例模块的 Hook 写法参考
- **[LSPosed](https://github.com/LSPosed/LSPosed)** — 提供远程首选项与模块服务框架
- **[miuix](https://github.com/compose-miuix-ui/miuix)**（Apache-2.0）— Compose Multiplatform 风格 UI 组件库
- **[YukiHookAPI](https://github.com/HighCapable/YukiHookAPI)**（fankes）— 原项目使用的 Hook 框架，本项目的迁移逻辑参考了其封装的行为
- **[XiaomiHelper](https://github.com/HowieHChen/XiaomiHelper)** — 参考了关于页

## 许可证

本项目遵循上游项目的 **AGPL-3.0** 许可证，详见 [LICENSE](LICENSE)。

使用或转载代码时请遵守相关开源许可证条款。
