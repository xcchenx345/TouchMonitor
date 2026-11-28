@echo off
chcp 65001 >nul
cd /d "%~dp0"

if not exist ".venv" (
    echo [1/3] 创建虚拟环境...
    python -m venv .venv
)

echo [2/3] 安装依赖...
.venv\Scripts\python -m pip install -q -r requirements.txt

echo [3/3] 启动服务（Ctrl+C 停止）...
.venv\Scripts\python server.py %*
