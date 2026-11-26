"""使用 PyMySQL 初始化本地 MySQL 数据库与专用账号（不在代码中保留任何密码）。"""

import getpass
import os
import sys

try:
    import pymysql
except ImportError:
    print("缺少 pymysql，请先执行: pip install pymysql 或使用 ai-service/.venv 中的 python 运行", file=sys.stderr)
    sys.exit(1)


def main() -> None:
    """连接本机 MySQL 并创建 smartdesk 数据库与专用账号。"""
    host = os.getenv("DB_HOST", "127.0.0.1")
    port = int(os.getenv("DB_PORT", "3306"))
    db_name = os.getenv("DB_NAME", "smartdesk")
    app_user = os.getenv("DB_USER", "smartdesk_app")

    root_password = os.getenv("MYSQL_ROOT_PASSWORD") or getpass.getpass("请输入本机 MySQL root 密码: ")
    app_password = os.getenv("DB_PASSWORD") or getpass.getpass(f"请设置 {app_user} 账号密码: ")

    if not app_password:
        print("应用账号密码不能为空", file=sys.stderr)
        sys.exit(1)

    conn = pymysql.connect(host=host, port=port, user="root", password=root_password, charset="utf8mb4")
    try:
        with conn.cursor() as cur:
            # 创建业务库与专用最小权限账号
            cur.execute(
                f"CREATE DATABASE IF NOT EXISTS `{db_name}` "
                "DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
            )
            cur.execute(
                "CREATE USER IF NOT EXISTS %s@'localhost' IDENTIFIED BY %s",
                (app_user, app_password),
            )
            cur.execute(
                "CREATE USER IF NOT EXISTS %s@'127.0.0.1' IDENTIFIED BY %s",
                (app_user, app_password),
            )
            cur.execute(f"GRANT ALL PRIVILEGES ON `{db_name}`.* TO %s@'localhost'", (app_user,))
            cur.execute(f"GRANT ALL PRIVILEGES ON `{db_name}`.* TO %s@'127.0.0.1'", (app_user,))
            cur.execute("FLUSH PRIVILEGES")
        conn.commit()
        print(f"数据库 `{db_name}` 与账号 `{app_user}` 初始化完成。")
    finally:
        conn.close()


if __name__ == "__main__":
    main()
