# 临行图标

0.1.1 起使用本项目原创“开门出发”图形：深青绿渐变底、奶白门框、薄荷门扇和暖黄色向外箭头。无文字，颜色兼顾小尺寸识别；圆形、圆角方形与 Android 13+ 单色主题图标共用轮廓。图标源文件遵守项目 Apache-2.0 许可证，不使用外部素材或生成式图像服务。

![临行图标](../assets/icon/preview.png)

## 文件与适配

- 可编辑几何源与生成器：`assets/icon/generate.py`，统一生成 SVG、Android VectorDrawable 和 WebP，避免两套几何漂移。
- `assets/icon/lingxing.svg`：108×108 画布；前景保持在中心安全区。
- `drawable/ic_launcher_background.xml` / `ic_launcher_foreground.xml`：自适应图标背景与前景。
- `mipmap-anydpi-v26/` 与 `mipmap-anydpi-v33/`：均显式声明 foreground / background / monochrome，避免旧资源的 Lint 警告；Android 8.0–12 忽略 monochrome，Android 13+ 使用独立单色层。
- `mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/`：Android 7.x 的 48/72/96/144/192px 旧式与圆形图标。
- `drawable/ic_notification.xml`：独立纯白高对比通知图形，保持系统着色可用，不把彩色桌面资源当通知小图标。

## 复现与验证

在开发环境安装 Pillow 与 CairoSVG（Alpine 可用 `apk add py3-pillow py3-cairosvg`）：

```sh
python3 assets/icon/generate.py
python3 assets/icon/generate.py --check
python3 scripts/verify_branding.py
```

生成操作只更新列出的图标资源与预览，不访问网络。`--check` 只校验现存 XML、十张 legacy WebP 尺寸/透明通道与 adaptive/monochrome 引用；CI 另用 `aapt dump xmltree` 检查 APK 内的实际自适应资源。

实际裁切/主题色仍由手机桌面决定。资源预览不能替代所有厂商 Launcher 的实测。旧 UI 截图保留为 0.1.0 历史记录，不代表改名后的最新页面。
