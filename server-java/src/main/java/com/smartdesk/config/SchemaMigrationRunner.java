package com.smartdesk.config;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 幂等增量表结构迁移器：在已存在 P0 表的本机 MySQL 上补齐 P1 新增字段。
 */
@Component
@Order(1)
public class SchemaMigrationRunner implements ApplicationRunner {

    private record ColumnMigration(String table, String column, String definition) {
    }

    private static final List<ColumnMigration> MIGRATIONS = List.of(
            new ColumnMigration("ai_call_log", "call_type", "VARCHAR(16) NOT NULL DEFAULT 'QA'"),
            new ColumnMigration("ticket", "suggested_category", "VARCHAR(64) NULL"),
            new ColumnMigration("ticket", "suggested_priority", "VARCHAR(16) NULL"),
            new ColumnMigration("ticket", "suggested_assignee_role", "VARCHAR(16) NULL"),
            new ColumnMigration("ticket", "triage_summary", "VARCHAR(200) NULL"),
            new ColumnMigration("ticket", "triage_reason", "VARCHAR(500) NULL"),
            new ColumnMigration("ticket", "response_due_at", "DATETIME NULL"),
            new ColumnMigration("ticket", "resolve_due_at", "DATETIME NULL"),
            new ColumnMigration("ticket", "first_response_at", "DATETIME NULL")
    );

    private final DataSource dataSource;

    public SchemaMigrationRunner(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            String catalog = conn.getCatalog();
            for (ColumnMigration item : MIGRATIONS) {
                if (!columnExists(meta, catalog, item.table(), item.column())) {
                    String sql = "ALTER TABLE " + item.table() + " ADD COLUMN " + item.column() + " " + item.definition();
                    try (Statement st = conn.createStatement()) {
                        st.execute(sql);
                    }
                }
            }
        }
    }

    private boolean columnExists(DatabaseMetaData meta, String catalog, String table, String column) throws Exception {
        for (String t : List.of(table, table.toUpperCase(Locale.ROOT))) {
            for (String c : List.of(column, column.toUpperCase(Locale.ROOT))) {
                try (ResultSet rs = meta.getColumns(catalog, null, t, c)) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
