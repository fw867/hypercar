"""Windowed source launcher for Windows."""
import ctypes

try:
    from theme_studio import run_editor

    run_editor()
except Exception as exc:
    ctypes.windll.user32.MessageBoxW(
        None, f"启动失败，请检查 pywebview 和 WebView2 运行时。\n{exc}", "HyperCar · 主题工作室", 0x10
    )
