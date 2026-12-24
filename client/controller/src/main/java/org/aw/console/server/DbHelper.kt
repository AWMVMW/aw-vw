package org.aw.console.server

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 内嵌服务端本地数据库。表结构与 Python 后端 auth.py / storage.py 对齐，
 * 命令记录、审计事件、设备档案表先建好，后续逐模块写入。
 */
class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "aw_console_server.db"
        private const val DB_VERSION = 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE panel_accounts (
                username TEXT PRIMARY KEY,
                pwd_hash TEXT NOT NULL,
                salt TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                display_name TEXT,
                avatar TEXT,
                email TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE panel_sessions (
                token_hash TEXT PRIMARY KEY,
                username TEXT NOT NULL,
                created_at TEXT NOT NULL,
                expires_at TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE device_tokens (
                device_id TEXT PRIMARY KEY,
                token_hash TEXT NOT NULL,
                created_at TEXT NOT NULL,
                last_seen TEXT,
                legacy INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE command_records (
                row_id TEXT PRIMARY KEY,
                command_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                command_json TEXT NOT NULL,
                status TEXT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                result_json TEXT,
                error TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                delivered_at TEXT,
                acked_at TEXT,
                completed_at TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_commands_command_id ON command_records(command_id)")
        db.execSQL("CREATE INDEX idx_commands_device_time ON command_records(device_id, created_at DESC)")
        db.execSQL(
            """
            CREATE TABLE audit_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts TEXT NOT NULL,
                device_id TEXT,
                command_id TEXT,
                level TEXT NOT NULL DEFAULT 'info',
                event TEXT NOT NULL,
                detail_json TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_audit_time ON audit_events(id DESC)")
        db.execSQL("CREATE INDEX idx_audit_device_time ON audit_events(device_id, id DESC)")
        db.execSQL(
            """
            CREATE TABLE device_profiles (
                device_id TEXT PRIMARY KEY,
                device_type TEXT,
                device_name TEXT,
                brand TEXT,
                model TEXT,
                android_version TEXT,
                app_version TEXT,
                app_code TEXT,
                status_json TEXT,
                permissions_json TEXT,
                capabilities_json TEXT,
                registered_json TEXT,
                group_id TEXT,
                notes TEXT,
                legacy INTEGER NOT NULL DEFAULT 0,
                first_seen TEXT NOT NULL,
                last_seen TEXT,
                last_heartbeat TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_device_profiles_seen ON device_profiles(last_seen DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 内嵌阶段表结构尚未稳定，重建即可；后续正式版改为平滑迁移。
        db.execSQL("DROP TABLE IF EXISTS panel_accounts")
        db.execSQL("DROP TABLE IF EXISTS panel_sessions")
        db.execSQL("DROP TABLE IF EXISTS device_tokens")
        db.execSQL("DROP TABLE IF EXISTS command_records")
        db.execSQL("DROP TABLE IF EXISTS audit_events")
        db.execSQL("DROP TABLE IF EXISTS device_profiles")
        onCreate(db)
    }
}
