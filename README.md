# sidebar-hook

> 解除真我/OPPO 智能侧边栏最多添加 20 个应用限制的 LSPosed 模块

![platform](https://img.shields.io/badge/Platform-Android-3DDC84?logo=android)
![xposed](https://img.shields.io/badge/Xposed-LSPosed-blue)
![license](https://img.shields.io/badge/License-MIT-green)

## 功能

- 解除智能侧边栏编辑模式下最多添加 20 个应用/工具的限制
- 绕过 EdgePanelFileUtil 读取 XML 时的 20 条截断，杀掉进程/重启后超出 20 个的应用不会丢失
- 通过方法签名特征定位被混淆的 EdgePanelFileUtil（`(FileInputStream,List)->int`、`(File,List)->int`、`(FileOutputStream,List,int)->XmlSerializer`），不再写死混淆类名/方法名，可跟随版本更新适配
- 纯模块，无桌面图标，无设置页面，勾选作用域即生效

## 使用方式

1. 安装并启用 LSPosed
2. 安装本模块 APK
3. 在 LSPosed 中勾选「智能侧边栏」（`com.coloros.smartsidebar`）作用域
4. 强制停止智能侧边栏后重新打开即可

## 测试设备版本

- 真我 GT8 Pro / realme RMX5200（ColorOS 17 / realme UI 6）
- 智能侧边栏版本 v17.11.2（另兼容 v16.14.6、v17.9.8 的 `utils.n` 混淆形态）
- 其他 OPPO/真我设备理论通用，如遇问题请提 Issue或者找酷安作者：时安Halcyon

## 内核逻辑

| 版本 | EdgePanelFileUtil 混淆类 | 读取方法 |
| --- | --- | --- |
| v16.14.6 | `com.oplus.smartsidebar.utils.n` | `u(XmlPullParser, List)` |
| v17.9.8 | `com.oplus.smartsidebar.utils.n` | `t(XmlPullParser, List)` |
| v17.11.2 | `com.oplus.smartsidebar.utils.o` | `t(XmlPullParser, List)` |

解析方法内部有 `if (list.size() < 20) list.add(bean)` 的硬截断，这是“进程重启后超限应用消失、需要重新添加”的根因。
模块改成 hook 上游的流读取方法 `(FileInputStream, List) -> int`，把调用方传入的 List 换成 `size()` 恒为 0 的收集列表，解析完成后合并回真实列表，从而不依赖具体方法名。

## 免责声明

**本项目完全免费，无需任何付费即可获取使用。**

禁止任何形式的二次开发收费行为，包括但不限于：转售、付费订阅、植入广告获取收益等商业牟利手段。

本项目仅供学习与研究用途，请勿用于违反设备使用协议或当地法律法规的场景。
