"""统一服务端启动入口（Windows / Termux / VPS 通用）。

监听地址与端口均从同目录 .env 读取：
  SERVER_HOST   监听网卡，默认 0.0.0.0（局域网可连）
  SERVER_PORT  监听端口，默认 8000
  PUBLIC_BASE_URL  对外基址（VPS / 内网穿透 / 容器），留空则自动探测局域网 IP

改完 .env 后重启本进程即可生效；运行中不能热改监听端口。
"""
import os

import uvicorn
from dotenv import load_dotenv

load_dotenv(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".env"))

if __name__ == "__main__":
    host = os.getenv("SERVER_HOST", "0.0.0.0")
    port = int(os.getenv("SERVER_PORT", "8000"))
    uvicorn.run("app.main:app", host=host, port=port, reload=False)
