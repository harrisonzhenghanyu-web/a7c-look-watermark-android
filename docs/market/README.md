# LUT 静态市场仓库搭建指南

App 默认拉取的清单地址（可在 App「LUT 市场 → 源地址」中随时切换为 CDN 或镜像）：

```text
https://raw.githubusercontent.com/harrisonzhenghanyu-web/a7c-look-market/main/catalog.json
```

## 推荐目录结构

在 GitHub 新建公开仓库 `a7c-look-market`：

```text
a7c-look-market/
├── catalog.json          # 参考本目录下的 catalog.example.json
├── packs/
│   └── film_classic.bin  # 通过 App 或工具生成的 ZVLOOK01 v1 包
└── previews/
    ├── film_before.jpg   # 原图（建议压缩至 1080px 宽）
    └── film_after.jpg    # 套用效果后的对比图
```

## 计算 `.bin` 的 SHA-256（可选但推荐）

Windows PowerShell：

```powershell
Get-FileHash .\packs\film_classic.bin -Algorithm SHA256
```

把输出的小写哈希填进 `catalog.json` 的 `sha256` 字段。App 下载时会自动校验 SHA-256 以及 `ZVLOOK01` 文件头与 CRC32；留空则仅校验 `ZVLOOK01` + CRC32。

## 国内加速建议

如果部分用户直连 `raw.githubusercontent.com` 较慢，可以将 `catalog.json` 及资源地址换成：
- jsDelivr CDN：`https://cdn.jsdelivr.net/gh/harrisonzhenghanyu-web/a7c-look-market@main/catalog.json`
- 或 Cloudflare R2 / 国内对象存储的公开只读链接。
