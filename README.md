<div align="center">

<img src="imgs/icon.webp" width="120" height="120" alt="icon" />

# HyperCeiler（自用 fork）

</div>

## 说明

本仓库是 [ReChronoRain/HyperCeiler](https://github.com/ReChronoRain/HyperCeiler) 的个人自用 fork，面向 HyperOS 4（Android 17）自用裁剪。**不提供使用支持，也不维护成品分发**；需要成品包请前往上游 Releases。

## 本 fork 相对上游的改动

- 按 HyperOS 4 自用场景裁剪：移除旧版本（MIUI / HyperOS 1–3）专属入口与不可达规则，清理已下线功能的残留死规则、未使用字段与导入。
- 降低 hook 与运行开销：去掉热路径上的 `Intent.clone()`、重复偏好读取与空转线程。
- 新增充电时保持屏幕常亮（OLED 调试用，拔电后恢复）。

> 改动以本机自用为目标，未在真机逐项验证；个别锁屏 / 桌面交互项待真机确认。

## 使用

在 [LSPosed](https://github.com/LSPosed/LSPosed) 中启用本模块，再在应用内开启对应功能，重启对应作用域（需 Root）。

- 本 fork 使用独立签名，覆盖升级需保持同一签名；签名不一致时需先卸载旧版。
- 不支持修改幅度较大的第三方 HyperOS ROM 与部分国际版 ROM。

## 出处与许可证

- 上游：[ReChronoRain/HyperCeiler](https://github.com/ReChronoRain/HyperCeiler)
- 许可证：见 [MIT_License.md](MIT_License.md)，保留上游版权声明。
