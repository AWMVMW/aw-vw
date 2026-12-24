"""可选邮件发送：只有配置了 SMTP_* 环境变量才会真的发信。

用途：把登录提醒、操作摘要或账号资料备份发到用户邮箱。
未配置时返回明确提示，不抛异常，避免面板报 500。
"""
from __future__ import annotations

import os
import smtplib
from email.mime.text import MIMEText
from email.header import Header
from email.utils import formataddr
from typing import Optional


def smtp_config() -> Optional[dict]:
    host = os.getenv("SMTP_HOST", "").strip()
    user = os.getenv("SMTP_USER", "").strip()
    password = os.getenv("SMTP_PASS", "").strip()
    if not host or not user or not password:
        return None
    return {
        "host": host,
        "port": int(os.getenv("SMTP_PORT", "465")),
        "user": user,
        "password": password,
        "ssl": os.getenv("SMTP_SSL", "1") != "0",
        "sender_name": os.getenv("SMTP_FROM_NAME", "VW 服务端"),
    }


def is_configured() -> bool:
    return smtp_config() is not None


def send_mail(to_addr: str, subject: str, body: str) -> tuple[bool, str]:
    cfg = smtp_config()
    if cfg is None:
        return False, (
            "还没配置发信服务器。在 server/.env 里补上 SMTP_HOST / SMTP_USER / SMTP_PASS "
            "（QQ邮箱、163 用授权码）后再试；在此之前资料只保存在本机数据库。"
        )
    if not to_addr or "@" not in to_addr:
        return False, "邮箱地址不正确"

    msg = MIMEText(body, "plain", "utf-8")
    msg["Subject"] = Header(subject, "utf-8")
    msg["From"] = formataddr((str(Header(cfg["sender_name"], "utf-8")), cfg["user"]))
    msg["To"] = to_addr

    try:
        if cfg["ssl"]:
            server = smtplib.SMTP_SSL(cfg["host"], cfg["port"], timeout=12)
        else:
            server = smtplib.SMTP(cfg["host"], cfg["port"], timeout=12)
            server.starttls()
        with server:
            server.login(cfg["user"], cfg["password"])
            server.sendmail(cfg["user"], [to_addr], msg.as_string())
        return True, "已发送"
    except Exception as exc:  # 网络/授权失败都归到用户可读提示
        return False, f"发送失败：{exc}"
