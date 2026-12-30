# A7C Look Picker（Android）

> 为 **Sony α7C (`ILCE-7C`, FW 2.00 / FW 2.03)** 打造的极简暖米纸风格影像工作台  
> **无线缩略图传图 · EXIF 直读滤镜水印 · 无线 LUT 滤镜包管理**  
> *Designed by 郑星星儿*

---

## ⚠️ 使用前提（必看）

本 App **不是独立修图软件**，需要配合相机端的 **纯 RAM 扩展插件** 一起使用（现已同时提供 **Sony α7C / `ILCE-7C` FW 2.00** 与 **FW 2.03** 两套独立 `.mod` 插件，**严禁跨固件混用**）。

### 第 0 步：先安装相机基础滤镜插件（未安装必看）
- **FW 2.00 机身**：请先安装 **[harrisonzhenghanyu-web/a7c-look-picker](https://github.com/harrisonzhenghanyu-web/a7c-look-picker)**
- **FW 2.03 机身**：请先安装 FW 2.03 适配版基础插件（如 **[yyffqq261020-yu/sony-a7c-fw203-adapter](https://github.com/yyffqq261020-yu/sony-a7c-fw203-adapter)** 等兼容 SMOD v2 的 SD-Boot 底座）

装好基础滤镜插件之后，再按机身固件版本选择对应的 `.mod` 插件完成下面 3 步配置即可。

### 本项目配套相机插件（区分 FW 2.00 / FW 2.03）
| 插件（中文名） | 文件名 | 作用 |
| :--- | :--- | :--- |
| **滤镜 EXIF 写入插件** | `ExifLookTag.mod` | 拍照时自动把当前「滤镜包 + 滤镜名 + 强度」写入 JPG 的 `EXIF Artist` 字段（完整支持中文） |
| **Wi-Fi 传图与 LUT 管理插件** | `WifiServer.mod` | 在相机热点下开启本地 HTTP 服务（`192.168.122.1:7790`），支持缩略图快览、无损原图下载与无线管理 `/ZVC/*.bin` |
| **Wi-Fi 传图插件（iOS 网页版）** | `Wifiserver-ios.mod` | 支持从 `/ZVC/web.html` 加载网页版（与 `WifiServer.mod` **二选一启用**） |

> **重要提醒**：**FW 2.00 与 FW 2.03 的 `.mod` 固件符号偏移不同，绝对不要混用！** 请务必在相机 `MENU → 设置 → 版本` 核对固件号后再复制对应目录的 `.mod`。  
> **说明**：为保证相机端加载稳定，SD 卡 `/mods/` 下的 **`.mod` 文件名请保持英文原名**，不要重命名成中文。  
> **安全说明**：以上插件均为 **纯内存加载（不刷写机身固件）**，拔掉电池静置 30 秒即可完全恢复原厂状态。

---

## 新手配置教程（3 步上手）

### 第 1 步：把配套插件放进相机 SD 卡
从本仓库 **[Releases](https://github.com/harrisonzhenghanyu-web/a7c-look-watermark-android/releases)** 下载 **滤镜 EXIF 写入插件**（`ExifLookTag.mod`）与 **Wi-Fi 传图与 LUT 管理插件**（`WifiServer.mod`），复制到相机 SD 卡根目录对应位置（**请保持英文文件名**）：

```text
SD 卡根目录/
├── mods/
│   ├── ExifLookTag.mod
│   └── WifiServer.mod
└── ZVC/
    └── 你的滤镜包.bin   （最多 12 个包，单包最多 18 款）
```

安全弹出 SD 卡插回 A7C 开机加载插件即可。

### 第 2 步：手机安装 App
在 **[Releases](https://github.com/harrisonzhenghanyu-web/a7c-look-watermark-android/releases)** 下载最新的 **`A7C-Look-Picker-v3.5.0.apk`**，在安卓手机上允许「安装未知来源应用」并完成安装（单个 APK 同时兼容 FW 2.00 与 FW 2.03 相机端插件）。

### 第 3 步：选择连接方式开始使用

#### 方式 A · Wi-Fi 无线模式（推荐，不用拔卡）
1. 相机菜单打开 **「发送至智能手机」**（开启热点 `DIRECT-xxxx:ILCE-7C`，固定地址 `192.168.122.1`）。
2. 手机 Wi-Fi 连上该热点（若提示「无互联网，是否保持连接」请选择 **保持连接**）。
3. 打开 **A7C Look Picker**，主页看到 **`● 相机 Wi-Fi 已连接`** 即可开始无线导图与无线管理 LUT。

#### 方式 B · 读卡器 / SD 卡直读
1. 用 Type-C 读卡器将 SD 卡接入手机。
2. 在 App 的「导图」或「导入 LUT」页切到 **`SD 卡`**，首次按提示授权 **SD 卡根目录** 即可。

---

## 三大核心功能

### 1. 导图（Wi-Fi / SD 卡 统一缩略图相册）
- 仅读取文件头部即可快速呈现 **缩略图 + 滤镜名角标**；
- 点击顶部筛选条展开 **滤镜多选抽屉**（带滤镜包前缀 + `仅看未保存照片`）；
- **长按任意照片** 进入高清大图预览：支持 **左右滑动**、**单击勾选/取消（绿框提示）**，多选后底部自动变为 **`批量加水印 (N)`**；
- 独立 **`全选` / `反选`** 按钮，可 **`保存原图`**（无损字节拷贝至 `Pictures/A7C原图`，完整保留 EXIF 滤镜标签）或一键 **`去加水印`**。

### 2. 加水印
- 支持从「导图」无缝带入，也支持点击右上角 **`相册导入`** 读取之前保存的原图（自动读出中文 `EXIF Artist` 滤镜名）；
- **左右滑动大图** 或点击下方 **迷你胶片缩略图条** 快速切图；
- 6 种样式：**拍立得 / 居中框 / 相框 / 角标 / 极简 / 无水印（原图无损直出）**；
- 内置 **方案 B 取景框徽章**（`⌈ A7C · LOOK PICKER ⌋`）与新版衬线 **`SONY`** 字标；
- 支持 **`浅底 / 深底`** 切换与 **`展示信息`** 自由开关（前缀 / SONY / 滤镜包 / 槽位# / 强度% / 微调 / 参数 / 时间）；
- 导出后保存至 `Pictures/A7C水印`。

### 3. 导入 LUT（Wi-Fi / SD 卡 双模式）
- 无线或读卡管理 `/ZVC/` 下的 `.bin` 滤镜包（支持 **新建 / 导入 / 重命名 / 删除**）；
- 详情页采用清晰大按钮双行卡片：支持 **上移 / 下移 / 重命名 / 删除单款**，以及直接导入 **`.cube`** 文件转换写入。

---

## 常见问题（FAQ）

- **Q：Wi-Fi 连上了但主页显示未连接？**  
  请确认手机没有自动切回移动数据或家里 Wi-Fi，且相机停留在「发送至智能手机」热点开启界面。
- **Q：为什么有些老照片没有显示滤镜名？**  
  只有安装 `ExifLookTag.mod` 之后拍摄的照片才带有 `EXIF Artist` 滤镜标签；老照片可在「加水印」页点右上角 **`改标注`** 手动补上。
- **Q：Wi-Fi 写回滤镜包安全吗？**  
  安全。`WifiServer.mod` 严格限定仅允许操作 `/ZVC/*.bin`，写入前强制校验 `ZVLOOK01` 文件头与长度；重命名采用「先写新包确认成功，再删旧包」策略，避免丢包。
- **Q：会改坏相机或原图吗？**  
  不会。所有 `.mod` 均为纯 RAM 运行，拔电池 30 秒即可恢复原厂；导图「保存原图」为无损字节拷贝。
- **Q：支持其他机型或 iOS 吗？**  
  目前支持 **Sony α7C (`ILCE-7C`) FW 2.00 与 FW 2.03**（请按固件号选择对应 `.mod`，安卓 App 通用）。iOS 版 SwiftUI 工程已另行开源在 [a7c-look-picker-ios](https://github.com/harrisonzhenghanyu-web/a7c-look-picker-ios)（测试中）。

---

## 版本更新亮点
- **v3.5.0**：新增 **FW 2.03** 相机端全套插件（`ExifLookTag.mod` / `WifiServer.mod` / `Wifiserver-ios.mod`）；主页动态显示已连接固件版本（`FW 2.00` / `FW 2.03`）；修复 Wi-Fi 原图并发下载与残缺缓存问题（串行锁 + `.part` 原子改名 + `Content-Length` 与 JPEG `FFD8..FFD9` 完整性校验 + 自动重试）
- **v3.4.0**：同步手写风图标与水印排版层次优化
- **v3.3.0**：新增静态 LUT 滤镜市场、分页扫描与日期目录支持、修复无线新建 `.bin` 缺少 `O_CREAT`
- **v3.2.1**：LUT 详情页双行大按钮、`.bin` 包与滤镜名重命名、全局触感振动反馈、预览绿框勾选与批量加水印
- **v3.1.0**：打通 `WifiServer.mod` v0.5.1（UTF-8 中文包名解码），实现无线 LUT 管理
- **v3.0.0**：全新 `A7C Look Picker` 暖米纸主题主页、统一 Wi-Fi / SD 缩略图导图相册、相册导入、胶片缩略图条

---

## 致谢（Acknowledgments）

本项目的顺利落地离不开以下开源项目与社区研究者的启发与基础工作，在此由衷感谢：

- **[a7c-look-picker](https://github.com/harrisonzhenghanyu-web/a7c-look-picker)**：本项目的基础前置相机端滤镜切换插件与 `ZVLOOK01` `.bin` 滤镜包格式体系。
- **[edwardvon / a7c_lut_studio](https://github.com/edwardvon/a7c_lut_studio)**：为相机 Wi-Fi 传图与 LUT 管理工作流提供了重要思路参考。
- **BIONZ X 逆向研究社区（`bionz-x-research` / `zv-e10-toolkit` / `Sony-PMCA-RE`）**：提供了 SMOD v2 插件构建工具链（`pack_mod_v2`）与相机通讯研究基础，使纯内存（Zero-Flash）扩展插件成为可能。
- **所有参与真机测试与提出反馈的 Sony α7C 玩家与网友**：感谢你们在真实拍摄场景下帮忙定位问题、打磨细节！

---

## 加入交流群

欢迎扫码加入 **「A7C LOOK PICKER 讨论群」**，一起交流滤镜包、晒直出成片、反馈使用建议！

<p align="center">
  <img src="docs/wechat_group_qr.png" width="280" alt="A7C LOOK PICKER 讨论群微信二维码" />
</p>

> 提示：微信群二维码 7 天内有效（当前二维码有效期至 **1 月 2 日**）。若已过期，欢迎在仓库提 Issue 提醒更新。


