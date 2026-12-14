package com.omnikit.core;

import com.omnikit.model.DataSource;
import com.omnikit.model.DbType;
import com.omnikit.model.SourceFilterPreview;
import com.omnikit.util.SourceFilterUtil;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 数据库连接工具类 统一管控 MySQL / PostgreSQL 的 JDBC 连接创建、测试、资源释放
 */
public class DbConnector {
    
    /** 试运行查询的等待上限（秒）：大表 count(*) 不会无限期拖着界面 */
    private static final int PREVIEW_TIMEOUT_SECONDS = 60;
    
    /** 单个字段值的展示长度上限，超出截断 */
    private static final int PREVIEW_VALUE_LIMIT = 200;
    
    /**
     * 列详细信息
     */
    public static class ColumnDetail {
        
        public String columnName;
        
        public String dataType;
        
        public int columnSize;
        
        public boolean nullable;
        
        public String defaultValue;
        
        public boolean isPrimaryKey;
        
        public boolean isAutoIncrement;
        
        public int ordinalPosition;
        
        public String comment;
        
        @Override
        public String toString() {
            return columnName + " " + dataType + (columnSize > 0 ? "(" + columnSize + ")" : "") + (isPrimaryKey ? " PK" : "") + (nullable ? " NULL"
                    : " NOT NULL") + (isAutoIncrement ? " AUTO_INCREMENT" : "") + (defaultValue != null ? " DEFAULT " + defaultValue : "") + (
                    comment != null && !comment.isEmpty() ? " COMMENT '" + comment + "'" : "");
        }
    }
    
    private DbConnector() {
        // 工具类，禁止实例化
    }
    
    /**
     * 计算 JDBC 元数据查询所需的 catalog 与 schemaPattern。 MySQL 用 dbName 作 catalog、schemaPattern 置 null； PostgreSQL 用 schema 作 schemaPattern、catalog 置 null。
     *
     * @return [0]=catalog, [1]=schemaPattern
     */
    private static String[] catalogSchema(DataSource ds, String schema) {
        if (ds.isPostgresql()) {
            return new String[] {null, schema};
        }
        return new String[] {ds.getDbName(), null};
    }
    
    /**
     * 根据数据源配置获取数据库连接
     *
     * @param ds 数据源配置实体
     * @return 数据库连接
     * @throws SQLException           连接失败时抛出
     * @throws ClassNotFoundException 驱动类未找到
     */
    public static Connection getConnection(DataSource ds) throws SQLException, ClassNotFoundException {
        Class.forName(ds.getDriverClassName());
        return DriverManager.getConnection(ds.buildJdbcUrl(), ds.getUsername(), ds.getPassword());
    }
    
    /**
     * 测试数据源连接是否有效
     *
     * @param ds 数据源配置实体
     * @return 测试结果信息
     */
    public static String testConnection(DataSource ds) {
        if (!ds.isValid()) {
            return "[FAILED] 数据源参数不完整，请检查所有必填项";
        }
        Connection conn = null;
        try {
            conn = getConnection(ds);
            String dbName = ds.getDbName();
            String target = ds.getHost() + ":" + ds.getPort() + (dbName != null && !dbName.isBlank() ? "/" + dbName : "");
            return "[SUCCESS] 连接成功 → " + ds.getDbType().toUpperCase() + " " + target;
        } catch (ClassNotFoundException e) {
            return "[FAILED] 数据库驱动未找到 → " + e.getMessage();
        } catch (SQLException e) {
            return "[FAILED] 数据库连接失败 → " + e.getMessage();
        } finally {
            closeQuietly(conn);
        }
    }
    
    /**
     * 查询数据库服务器中的所有数据库（MySQL: SHOW DATABASES，PostgreSQL: pg_database）
     *
     * @param ds 数据源配置
     * @return 数据库名称列表，失败时返回包含当前 dbName 的列表
     */
    public static List<String> fetchDatabases(DataSource ds) {
        List<String> databases = new ArrayList<>();
        if (!ds.isValid()) {
            return databases;
        }
        String defaultDb = ds.getDbName();
        try (Connection conn = getConnection(ds);
                Statement stmt = conn.createStatement();
                ResultSet rs = ds.isPostgresql() ? stmt.executeQuery("SELECT datname FROM pg_database WHERE datistemplate = false ORDER BY datname")
                        : stmt.executeQuery("SHOW DATABASES")) {
            while (rs.next()) {
                String db = rs.getString(1);
                if (db == null) {
                    continue;
                }
                if (ds.isPostgresql()) {
                    if ("template0".equals(db) || "template1".equals(db)) {
                        continue;
                    }
                } else {
                    if ("information_schema".equals(db) || "mysql".equals(db) || "performance_schema".equals(db) || "sys".equals(db)) {
                        continue;
                    }
                }
                if (!databases.contains(db)) {
                    databases.add(db);
                }
            }
        } catch (Exception e) {
            // 不抛异常，使用默认数据库兜底
        }
        if (databases.isEmpty() && defaultDb != null && !defaultDb.isBlank()) {
            databases.add(defaultDb);
        }
        return databases;
    }
    
    /**
     * 查询 TDengine 当前数据库中的所有超级表（SHOW STABLES）
     *
     * @param ds 数据源配置（需为 TAOS 且已选定数据库）
     * @return 超级表名称列表，失败或非 TDengine 时返回空列表
     */
    public static List<String> fetchStables(DataSource ds) {
        List<String> stables = new ArrayList<>();
        if (ds.getDbTypeEnum() != DbType.TAOS || !ds.isValid()) {
            return stables;
        }
        try (Connection conn = getConnection(ds);
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SHOW STABLES")) {
            while (rs.next()) {
                String stable = rs.getString(1);
                if (stable != null && !stable.isBlank() && !stables.contains(stable)) {
                    stables.add(stable);
                }
            }
        } catch (Exception e) {
            // 不抛异常，返回空列表
        }
        return stables;
    }
    
    /**
     * 查询 PostgreSQL 数据库中的所有 Schema（非系统 schema）
     *
     * @param ds 数据源配置（需为 PostgreSQL 且已填充连接信息）
     * @return Schema 名称列表，失败时至少返回 {"public"}
     */
    public static List<String> fetchSchemas(DataSource ds) {
        List<String> schemas = new ArrayList<>();
        schemas.add("public"); // 始终包含默认值
        if (!ds.isPostgresql() || !ds.isValid()) {
            return schemas;
        }
        try (Connection conn = getConnection(ds);
                ResultSet rs = conn.getMetaData().getSchemas()) {
            while (rs.next()) {
                String schema = rs.getString("TABLE_SCHEM");
                if (schema != null && !schema.startsWith("pg_") && !"information_schema".equals(schema) && !schemas.contains(schema)) {
                    schemas.add(schema);
                }
            }
        } catch (Exception e) {
            // 不抛异常，至少返回 public
        }
        return schemas;
    }
    
    /**
     * 查询指定 Schema / Database / 超级表 下的所有用户表
     *
     * @param ds     数据源配置
     * @param schema PostgreSQL 时为 schema 名，MySQL 时为 null（用 dbName 作 catalog），TDengine 时为超级表名（列出其子表）
     * @return 表名列表
     */
    public static List<String> fetchTables(DataSource ds, String schema) {
        List<String> tables = new ArrayList<>();
        if (!ds.isValid()) {
            return tables;
        }
        try (Connection conn = getConnection(ds)) {
            if (ds.getDbTypeEnum() == DbType.TAOS) {
                // TDengine: 选中超级表时列出其子表，未选时列出当前库的普通表
                String sql = (schema != null && !schema.isBlank())
                        ? "SELECT table_name FROM information_schema.ins_tables WHERE stable_name = '" + schema.replace("'", "''") + "'"
                        : "SHOW TABLES";
                try (Statement stmt = conn.createStatement();
                        ResultSet rs = stmt.executeQuery(sql)) {
                    while (rs.next()) {
                        String tableName = rs.getString(1);
                        if (tableName != null && !tableName.isBlank() && !tables.contains(tableName)) {
                            tables.add(tableName);
                        }
                    }
                }
            } else if (ds.isPostgresql()) {
                // PostgreSQL: 使用 schema 模式查询
                try (ResultSet rs = conn.getMetaData().getTables(null, schema, "%", new String[] {"TABLE"})) {
                    while (rs.next()) {
                        String tableName = rs.getString("TABLE_NAME");
                        if (tableName != null) {
                            tables.add(tableName);
                        }
                    }
                }
            } else {
                // MySQL: 直接用 SHOW TABLES 查询，避免 getTables catalog 参数兼容性问题
                try (Statement stmt = conn.createStatement();
                        ResultSet rs = stmt.executeQuery("SHOW FULL TABLES WHERE Table_type = 'BASE TABLE'")) {
                    while (rs.next()) {
                        String tableName = rs.getString(1);
                        if (tableName != null) {
                            tables.add(tableName);
                        }
                    }
                }
            }
        } catch (Exception e) {
            // 不抛异常，返回空列表
        }
        return tables;
    }
    
    /**
     * 查询指定表的所有列名
     *
     * @param ds        数据源配置
     * @param tableName 表名
     * @param schema    PostgreSQL 时为 schema 名，MySQL 时为 null
     * @return 列名列表，失败时返回空列表
     */
    public static List<String> fetchColumns(DataSource ds, String tableName, String schema) {
        List<String> columns = new ArrayList<>();
        if (!ds.isValid() || tableName == null || tableName.isBlank()) {
            return columns;
        }
        try (Connection conn = getConnection(ds)) {
            String[] cs = catalogSchema(ds, schema);
            try (ResultSet rs = conn.getMetaData().getColumns(cs[0], cs[1], tableName, "%")) {
                while (rs.next()) {
                    String colName = rs.getString("COLUMN_NAME");
                    if (colName != null) {
                        columns.add(colName);
                    }
                }
            }
        } catch (Exception e) {
            // 不抛异常，返回空列表
        }
        return columns;
    }
    
    /**
     * 查询指定表的自增列名
     *
     * @param ds        数据源配置
     * @param tableName 表名
     * @param schema    PostgreSQL 时为 schema 名，MySQL 时为 null
     * @return 自增列名，无自增列时返回 null
     */
    public static String fetchAutoIncrementColumn(DataSource ds, String tableName, String schema) {
        if (!ds.isValid() || tableName == null || tableName.isBlank()) {
            return null;
        }
        try (Connection conn = getConnection(ds)) {
            String[] cs = catalogSchema(ds, schema);
            try (ResultSet rs = conn.getMetaData().getColumns(cs[0], cs[1], tableName, "%")) {
                while (rs.next()) {
                    String isAutoIncrement = rs.getString("IS_AUTOINCREMENT");
                    if ("YES".equalsIgnoreCase(isAutoIncrement)) {
                        return rs.getString("COLUMN_NAME");
                    }
                }
            }
        } catch (Exception e) {
            // 不抛异常
        }
        return null;
    }
    
    /**
     * 复用已有连接查询指定表的自增列名集合（避免每表重复建连）
     * <p>
     * 与 {@link #fetchAutoIncrementColumn} 的区别：查询失败时向上抛出异常， 调用方据此区分“读取失败”与“确实没有自增列”。
     *
     * @param conn      已建立的连接（不能为 null）
     * @param ds        数据源配置（用于解析 catalog / schema）
     * @param tableName 表名
     * @param schema    PostgreSQL 时为 schema 名，MySQL 时为 null
     * @return 自增列名集合（小写），无自增列时返回空集合
     * @throws SQLException 元数据查询失败时抛出
     */
    public static java.util.Set<String> fetchAutoIncrementColumns(Connection conn, DataSource ds, String tableName, String schema)
            throws SQLException {
        java.util.Set<String> autoColumns = new java.util.LinkedHashSet<>();
        if (conn == null || ds == null || tableName == null || tableName.isBlank()) {
            return autoColumns;
        }
        String[] cs = catalogSchema(ds, schema);
        try (ResultSet rs = conn.getMetaData().getColumns(cs[0], cs[1], tableName, "%")) {
            while (rs.next()) {
                String isAutoIncrement = rs.getString("IS_AUTOINCREMENT");
                String colName = rs.getString("COLUMN_NAME");
                if ("YES".equalsIgnoreCase(isAutoIncrement) && colName != null) {
                    autoColumns.add(colName.toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        return autoColumns;
    }
    
    /**
     * 复用已有连接查询指定表的列详情（列名 → 详情），用于同步前校验目标列的默认值 / 可空性
     *
     * @param conn      已建立的连接（不能为 null）
     * @param ds        数据源配置（用于解析 catalog / schema）
     * @param tableName 表名
     * @param schema    PostgreSQL 时为 schema 名，MySQL 时为 null
     * @return 列名（小写）→ 列详情，无法获取列信息时返回空 Map
     * @throws SQLException 元数据查询失败时抛出
     */
    public static java.util.Map<String, ColumnDetail> fetchColumnDetailMap(Connection conn, DataSource ds, String tableName, String schema)
            throws SQLException {
        java.util.Map<String, ColumnDetail> details = new java.util.LinkedHashMap<>();
        if (conn == null || ds == null || tableName == null || tableName.isBlank()) {
            return details;
        }
        String[] cs = catalogSchema(ds, schema);
        try (ResultSet rs = conn.getMetaData().getColumns(cs[0], cs[1], tableName, "%")) {
            while (rs.next()) {
                ColumnDetail col = new ColumnDetail();
                col.columnName = rs.getString("COLUMN_NAME");
                if (col.columnName == null) {
                    continue;
                }
                col.dataType = rs.getString("TYPE_NAME");
                col.columnSize = rs.getInt("COLUMN_SIZE");
                col.nullable = "YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")) || "1".equals(rs.getString("NULLABLE"));
                col.defaultValue = rs.getString("COLUMN_DEF");
                col.isAutoIncrement = "YES".equalsIgnoreCase(rs.getString("IS_AUTOINCREMENT"));
                details.put(col.columnName.toLowerCase(java.util.Locale.ROOT), col);
            }
        }
        return details;
    }
    
    /**
     * 安全关闭数据库连接，不抛出异常
     */
    public static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // 忽略关闭时的异常
            }
        }
    }
    
    /**
     * 查询指定表的列详细信息（列名、类型、是否可空、默认值、是否主键）
     *
     * @param ds        数据源配置
     * @param tableName 表名
     * @param schema    PostgreSQL 时为 schema 名，MySQL 时为 null
     * @return 列详情列表
     */
    public static List<ColumnDetail> fetchColumnDetails(DataSource ds, String tableName, String schema) {
        List<ColumnDetail> columns = new ArrayList<>();
        if (!ds.isValid() || tableName == null || tableName.isBlank()) {
            return columns;
        }
        try (Connection conn = getConnection(ds)) {
            String[] cs = catalogSchema(ds, schema);
            
            // 获取主键列集合
            java.util.Set<String> pkColumns = new java.util.HashSet<>();
            try (ResultSet pkRs = conn.getMetaData().getPrimaryKeys(cs[0], cs[1], tableName)) {
                while (pkRs.next()) {
                    pkColumns.add(pkRs.getString("COLUMN_NAME"));
                }
            }
            
            // 获取列详细信息
            try (ResultSet rs = conn.getMetaData().getColumns(cs[0], cs[1], tableName, "%")) {
                while (rs.next()) {
                    ColumnDetail col = new ColumnDetail();
                    col.columnName = rs.getString("COLUMN_NAME");
                    col.dataType = rs.getString("TYPE_NAME");
                    col.columnSize = rs.getInt("COLUMN_SIZE");
                    col.nullable = "YES".equalsIgnoreCase(rs.getString("IS_NULLABLE")) || "1".equals(rs.getString("NULLABLE"));
                    col.defaultValue = rs.getString("COLUMN_DEF");
                    col.isPrimaryKey = pkColumns.contains(col.columnName);
                    col.isAutoIncrement = "YES".equalsIgnoreCase(rs.getString("IS_AUTOINCREMENT"));
                    col.ordinalPosition = rs.getInt("ORDINAL_POSITION");
                    col.comment = rs.getString("REMARKS");
                    columns.add(col);
                }
            }
        } catch (Exception e) {
            // 不抛异常，返回空列表
        }
        return columns;
    }
    
    /**
     * 索引详细信息
     */
    public static class IndexDetail {
        
        public String indexName;
        
        public String columnName;
        
        public boolean nonUnique;      // true=非唯一索引, false=唯一索引
        
        public short ordinalPosition;  // 列在索引中的位置（1-based）
        
        public String ascOrDesc;       // "A"=升序, "D"=降序
        
        @Override
        public String toString() {
            return indexName + (nonUnique ? " (INDEX)" : " (UNIQUE)") + " ON " + columnName + ("D".equals(ascOrDesc) ? " DESC" : "");
        }
    }
    
    /**
     * 查询指定表的所有索引信息
     *
     * @param ds        数据源配置
     * @param tableName 表名
     * @param schema    PostgreSQL 时为 schema 名，MySQL 时为 null
     * @return 索引详情列表
     */
    public static List<IndexDetail> fetchIndexes(DataSource ds, String tableName, String schema) {
        List<IndexDetail> indexes = new ArrayList<>();
        if (!ds.isValid() || tableName == null || tableName.isBlank()) {
            return indexes;
        }
        try (Connection conn = getConnection(ds)) {
            String[] cs = catalogSchema(ds, schema);
            try (ResultSet rs = conn.getMetaData().getIndexInfo(cs[0], cs[1], tableName, false, false)) {
                while (rs.next()) {
                    // 排除统计类索引和表统计行
                    short type = rs.getShort("TYPE");
                    if (type == java.sql.DatabaseMetaData.tableIndexStatistic) {
                        continue;
                    }
                    
                    String indexName = rs.getString("INDEX_NAME");
                    // 排除主键索引（主键索引由列比较处理）
                    if (indexName == null || "PRIMARY".equalsIgnoreCase(indexName)) {
                        continue;
                    }
                    
                    IndexDetail idx = new IndexDetail();
                    idx.indexName = indexName;
                    idx.columnName = rs.getString("COLUMN_NAME");
                    idx.nonUnique = rs.getBoolean("NON_UNIQUE");
                    idx.ordinalPosition = rs.getShort("ORDINAL_POSITION");
                    idx.ascOrDesc = rs.getString("ASC_OR_DESC");
                    indexes.add(idx);
                }
            }
        } catch (Exception e) {
            // 不抛异常，返回空列表
        }
        return indexes;
    }
    
    /**
     * 试运行源数据筛选条件：按条件统计匹配行数并取少量样例数据。
     * <p>
     * 只在配置阶段用于验证条件是否符合预期，不参与同步；SQL 结构与同步时一致
     * （同一套表名限定、引号与 WHERE 包裹方式），避免“预览能查、同步却错”。
     * 统计失败（大表超时、驱动不支持）不影响样例展示，此时 matchCount 为 -1。
     *
     * @param ds        数据源配置
     * @param schema    PostgreSQL 的 schema，MySQL / TDengine 传 null 或空
     * @param tableName 源表名
     * @param filter    WHERE 片段（可为 null，表示不筛选）
     * @param limit     最多返回的样例行数
     * @return 试运行结果（不抛异常，失败信息在 error 中）
     */
    public static SourceFilterPreview previewSourceData(DataSource ds, String schema, String tableName, String filter, int limit) {
        long started = System.currentTimeMillis();
        String table = tableName == null ? "" : tableName.trim();
        if (ds == null || !ds.isValid() || table.isEmpty()) {
            return SourceFilterPreview.failure("数据源参数不完整或未选择数据表", "", 0);
        }
        String where;
        try {
            where = SourceFilterUtil.normalizeExpression(filter);
        } catch (IllegalArgumentException ex) {
            return SourceFilterPreview.failure(ex.getMessage(), "", System.currentTimeMillis() - started);
        }
        int sampleLimit = limit <= 0 ? 50 : limit;
        String qualified = SourceFilterUtil.qualifiedTableName(schema, table, ds.getDbTypeEnum());
        String whereClause = where == null ? "" : " WHERE (" + where + ")";
        String sampleSql = "SELECT * FROM " + qualified + whereClause + " LIMIT " + sampleLimit;
        String countSql = "SELECT count(*) FROM " + qualified + whereClause;
        
        long matchCount = -1;
        try (Connection conn = getConnection(ds)) {
            try (Statement countStmt = conn.createStatement()) {
                // 超大表统计可能很慢，限制等待时长，超时就不显示匹配行数
                countStmt.setQueryTimeout(PREVIEW_TIMEOUT_SECONDS);
                try (ResultSet countRs = countStmt.executeQuery(countSql)) {
                    if (countRs.next()) {
                        matchCount = countRs.getLong(1);
                    }
                }
            } catch (SQLException ignored) {
                // 统计失败不影响样例数据展示
            }
            
            List<String> columns = new ArrayList<>();
            List<String[]> rows = new ArrayList<>();
            try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sampleSql)) {
                java.sql.ResultSetMetaData meta = rs.getMetaData();
                int columnCount = meta.getColumnCount();
                for (int i = 1; i <= columnCount; i++) {
                    columns.add(meta.getColumnName(i));
                }
                while (rs.next() && rows.size() < sampleLimit) {
                    String[] row = new String[columnCount];
                    for (int i = 1; i <= columnCount; i++) {
                        row[i - 1] = previewValue(rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
            return SourceFilterPreview.success(matchCount, sampleLimit, columns, rows, sampleSql, System.currentTimeMillis() - started);
        } catch (Exception ex) {
            return SourceFilterPreview.failure(errorMessage(ex), sampleSql, System.currentTimeMillis() - started);
        }
    }
    
    /**
     * 把单个字段值转成表格里的展示文本：null 显式标记，大字段截断避免撑坏行高
     */
    private static String previewValue(Object value) {
        if (value == null) {
            return SourceFilterPreview.NULL_TEXT;
        }
        if (value instanceof byte[] bytes) {
            return "(BINARY " + bytes.length + " B)";
        }
        String text = String.valueOf(value);
        if (text.length() > PREVIEW_VALUE_LIMIT) {
            return text.substring(0, PREVIEW_VALUE_LIMIT) + "…";
        }
        return text;
    }
    
    /**
     * 提取可用于提示的异常信息：驱动异常常带一长串堆栈上下文，只保留首行
     */
    private static String errorMessage(Exception ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            message = ex.getClass().getSimpleName();
        }
        int newline = message.indexOf('\n');
        return newline > 0 ? message.substring(0, newline).trim() : message.trim();
    }
    
    /**
     * 批量关闭数据库资源（Statement、ResultSet、Connection）
     */
    public static void closeResources(Connection conn, Statement stmt, ResultSet rs) {
        if (rs != null) {
            try {
                rs.close();
            } catch (SQLException ignored) {
            }
        }
        if (stmt != null) {
            try {
                stmt.close();
            } catch (SQLException ignored) {
            }
        }
        closeQuietly(conn);
    }
}
