# 图标资源

- `icon.svg`：图标源文件（1024 超椭圆画布 + 白色 P）。
- `icon.png`：1024×1024 RGBA，桌面窗口、Linux AppImage、README 用图都由它生成。
- `icon.icns`：macOS `.app` / Finder / Dock 图标。开发壳优先用 `sips + iconutil` 从 `icon.png` 重新生成；工具不可用时退回这份预生成文件。
- `icon.ico`：Windows 安装器、桌面快捷方式和开始菜单快捷方式图标。Windows 开发壳还会从 `electron.exe` 生成同目录的 `Pilot.exe` 并替换图标，让标题栏、任务栏和窗口类图标都显示 Pilot。

修改图标时，先更新 `icon.svg` 和 `icon.png`，再从 `icon.png` 同步重新生成 `icon.icns` / `icon.ico`，避免三份文件不一致。
