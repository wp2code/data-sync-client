package com.omnikit.core;

import com.omnikit.model.ConnectionWrapper;
import com.omnikit.model.DataSource;
import com.omnikit.model.DbType;
import com.omnikit.util.LogUtil;
import com.omnikit.util.SourceFilterUtil;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import lombok.Getter;

/**
 * 数据同步核心业务类 封装单表全量数据同步逻辑：字段解析、SQL 动态构建、批量插入、事务管控、异常回滚
 */
public class OmniKitService {
    
    private static final int BATCH_SIZE = 500; // 每批次插入数据量
    
    /** 全量缓冲模式的行数上限；源表行数超过此值则切换为分批读取模式（可用 -Domnikit.syncBufferMaxRows 覆盖） */
    public static final int DEFAULT_BUFFER_MAX_ROWS = 20000;
    
    /** 全量缓冲模式的内存估算上限（字节）；估算占用超过此值同样切换为分批读取模式（可用 -Domnikit.syncBufferMaxBytes 覆盖） */
    public static final long DEFAULT_BUFFER_MAX_BYTES = 64L * 1024 * 1024;
    
    public static final int LIMIT_COUNT = -1;
    
    public static final int LIMIT_QUERY_COUNT = 10000;
    
    /**
     * 执行单表全量数据同步（复用已有连接）
     *
     * @param source      源数据库配置
     * @param target      目标数据库配置
     * @param tableName   待同步表名
     * @param srcWrapper  源库已有连接（可为 null，null 时自动创建）
     * @param tgtWrapper  目标库已有连接（可为 null，null 时自动创建）
     * @param logConsumer 日志回调（用于 UI 实时输出）
     * @return 同步成功的数据条数；-1 表示失败
     */
    public int syncTableWithConn(DataSource source, DataSource target, String tableName, String tgtTable, boolean truncateBeforeSync,
            ConnectionWrapper srcWrapper, ConnectionWrapper tgtWrapper, Consumer<String> logConsumer) {
        return syncTableWithConn(source, target, tableName, tgtTable, truncateBeforeSync, false, null, srcWrapper, tgtWrapper, logConsumer);
    }
    
    /**
     * 执行单表全量数据同步（复用已有连接，可忽略自增列）
     *
     * @param source             源数据库配置
     * @param target             目标数据库配置
     * @param tableName          待同步表名
     * @param tgtTable           目标表名
     * @param truncateBeforeSync 同步前是否先清空目标表
     * @param ignoreAutoIncrement 是否忽略自增列（不写入目标库，由目标库自动生成）
     * @param srcWrapper         源库已有连接（可为 null，null 时自动创建）
     * @param tgtWrapper         目标库已有连接（可为 null，null 时自动创建）
     * @param logConsumer        日志回调（用于 UI 实时输出）
     * @return 同步成功的数据条数；-1 表示失败
     */
    public int syncTableWithConn(DataSource source, DataSource target, String tableName, String tgtTable, boolean truncateBeforeSync,
            boolean ignoreAutoIncrement, ConnectionWrapper srcWrapper, ConnectionWrapper tgtWrapper, Consumer<String> logConsumer) {
        return syncTableWithConn(source, target, tableName, tgtTable, truncateBeforeSync, ignoreAutoIncrement, null, srcWrapper, tgtWrapper,
                logConsumer);
    }
    
    /**
     * 执行单表全量数据同步（复用已有连接，可忽略自增列，可按条件筛选源数据）
     *
     * @param source             源数据库配置
     * @param target             目标数据库配置
     * @param tableName          待同步表名
     * @param tgtTable           目标表名
     * @param truncateBeforeSync 同步前是否先清空目标表
     * @param ignoreAutoIncrement 是否忽略自增列（不写入目标库，由目标库自动生成）
     * @param sourceFilter       源数据筛选条件（WHERE 片段，null / 空白表示不筛选）；只影响读取哪些行，不改变列结构
     * @param srcWrapper         源库已有连接（可为 null，null 时自动创建）
     * @param tgtWrapper         目标库已有连接（可为 null，null 时自动创建）
     * @param logConsumer        日志回调（用于 UI 实时输出）
     * @return 同步成功的数据条数；-1 表示失败
     */
    public int syncTableWithConn(DataSource source, DataSource target, String tableName, String tgtTable, boolean truncateBeforeSync,
            boolean ignoreAutoIncrement, String sourceFilter, ConnectionWrapper srcWrapper, ConnectionWrapper tgtWrapper,
            Consumer<String> logConsumer) {
        // ── 日志工具 ──
        Consumer<String> log = msg -> {
            if (logConsumer != null) {
                logConsumer.accept(msg);
            }
        };
        // 目标表名允许与源表不同：未指定时回落到源表名，保持“同名表同步”的原行为
        String targetTable = (tgtTable == null || tgtTable.isBlank()) ? tableName : tgtTable.trim();
        // 源数据筛选：空白视为不筛选；含分号 / 注释符时整表失败，避免在源库执行多条语句
        String filter;
        try {
            filter = normalizeSourceFilter(sourceFilter);
        } catch (IllegalArgumentException ex) {
            log.accept("[ERROR] 源表 [" + tableName + "] 的筛选条件不合法：" + ex.getMessage());
            return -1;
        }
        if (filter != null) {
            log.accept("[INFO] 源表 [" + tableName + "] 筛选条件：" + filter);
        }
        
        Connection srcConn = null;
        Connection tgtConn = null;
        boolean srcSelfCreated = false;
        boolean tgtSelfCreated = false;
        Statement srcStmt = null;
        ResultSet rs = null;
        PreparedStatement tgtPstmt = null;
        boolean srcTxStarted = false;
        PagedSourceReader pageReader = null;
        
        try {
            // ── 1. 建立双端连接 ──
            if (srcWrapper != null && srcWrapper.getConnection() != null) {
                srcConn = srcWrapper.getConnection();
                log.accept("[INFO] 复用源数据库已有连接");
            } else {
                log.accept("[INFO] 正在连接源数据库...");
                srcConn = DbConnector.getConnection(source);
                srcSelfCreated = true;
                log.accept("[INFO] 源数据库连接成功");
            }
            
            if (tgtWrapper != null && tgtWrapper.getConnection() != null) {
                tgtConn = tgtWrapper.getConnection();
                log.accept("[INFO] 复用目标数据库已有连接");
            } else {
                log.accept("[INFO] 正在连接目标数据库...");
                tgtConn = DbConnector.getConnection(target);
                tgtSelfCreated = true;
                log.accept("[INFO] 目标数据库连接成功");
            }
            
            // ── 2. 预读源表自增列信息（必须早于源游标：流式读取期间同一连接无法再执行元数据查询）──
            java.util.Set<String> autoIncrementColumns = java.util.Collections.emptySet();
            if (ignoreAutoIncrement) {
                autoIncrementColumns = fetchAutoIncrementColumns(source, tableName, srcConn, log);
            }
            
            // ── 3. 查询源库数据：源/目标共用一条连接时无法边读游标边写，改为分页读取（主键区间 / ctid / OFFSET）──
            String qualifiedTable = qualifiedTableName(source, tableName);
            PagingPlan paging = planPaging(source, tableName, target, targetTable, srcConn, tgtConn, filter, log);
            String selectSql = paging != null ? paging.firstPageSql : buildSourceSelectSql(qualifiedTable, filter);
            log.accept("[INFO] 执行查询: " + selectSql);
            
            srcStmt = srcConn.createStatement();
            // 源端尽量走流式读取，避免驱动先把整表结果集缓冲进堆内存
            srcTxStarted = enableStreaming(srcConn, tgtConn, srcStmt, source, log);
            rs = srcStmt.executeQuery(selectSql);
            
            // ── 4. 解析字段结构 ──
            ResultSetMetaData meta = rs.getMetaData();
            // 分页模式会在结果集末尾追加伪列（如 ctid），不能当作业务列写入目标库
            int columnCount = meta.getColumnCount() - (paging != null ? paging.extraColumns : 0);
            String[] columnNames = new String[columnCount];
            int[] columnTypes = new int[columnCount];
            for (int i = 0; i < columnCount; i++) {
                columnNames[i] = meta.getColumnName(i + 1);
                // 先记下列类型：源 ResultSet 关闭后 setNull 仍需使用
                columnTypes[i] = meta.getColumnType(i + 1);
            }
            log.accept("[INFO] 表 [" + tableName + "] 共 " + columnCount + " 个字段: " + String.join(", ", columnNames));
            
            // ── 5. 计算需写入目标库的列下标（可选忽略自增列）──
            int[] insertIndexes = resolveInsertIndexes(columnNames, autoIncrementColumns, tableName, log);
            String[] insertColumns = new String[insertIndexes.length];
            for (int i = 0; i < insertIndexes.length; i++) {
                insertColumns[i] = columnNames[insertIndexes[i]];
            }
            // 被裁剪的列需校验目标表能否自行取值，否则整表插入会直接失败，提前告警
            if (insertIndexes.length < columnCount) {
                warnIgnoredColumnsOnTarget(target, targetTable, insertIndexes, columnNames, tgtConn, log);
            }
            
            // ── 6. 动态构建 INSERT SQL（冲突目标可达时才追加 upsert 子句）──
            boolean conflictReachable = isConflictReachable(target, targetTable, insertColumns, tgtConn, log);
            String insertSql = buildInsertSql(target, targetTable, insertColumns, tgtConn, conflictReachable);
            log.accept("[INFO] 目标库 INSERT SQL: " + insertSql);
            // TDengine 按时间戳覆盖写入，纯 INSERT 是其正常语义，无需告警重复数据
            if (!conflictReachable && target.getDbTypeEnum() != DbType.TAOS) {
                if (truncateBeforeSync) {
                    log.accept("[INFO] 插入列未覆盖目标表主键/唯一索引，本次使用纯 INSERT（已开启同步前清空目标表，不会产生重复数据）");
                } else {
                    log.accept("[WARN] 插入列未覆盖目标表主键/唯一索引，本次使用纯 INSERT，重复同步将产生重复数据");
                }
            }
            
            // ── 7. 预读源表数据：分页 / 分批 / 全量缓冲三种模式，避免大表整表驻留堆内存 ──
            // 全量缓冲能让“清空”紧挨插入，把目标表的锁窗口压到最短；
            // 大表改用分批读取，或用主键区间 / ctid / OFFSET 分页读取，内存中只保留当页 / 当前批次。
            int bufferMaxRows = bufferMaxRows();
            long bufferMaxBytes = bufferMaxBytes();
            long rowBytes = estimateRowBytes(meta, insertIndexes);
            List<Object[]> bufferedRows = new ArrayList<>();
            long bufferedBytes = 0;
            boolean chunkedMode = false;
            if (paging != null) {
                // 同一连接：首页读完即关闭游标，后续页在事务内按主键区间续读
                pageReader = new PagedSourceReader(srcConn, paging, insertIndexes, bufferMaxBytes, rowBytes, log);
                bufferedRows = pageReader.readFirst(rs);
                closeStatement(srcStmt);
                srcStmt = null;
                rs = null;
                log.accept("[INFO] 源表首页已读入内存，共 " + bufferedRows.size() + " 条，开始写入目标库");
            } else {
                while (rs.next()) {
                    bufferedRows.add(readRow(rs, insertIndexes));
                    bufferedBytes += rowBytes;
                    if (bufferedRows.size() >= bufferMaxRows || bufferedBytes >= bufferMaxBytes) {
                        chunkedMode = true;
                        break;
                    }
                }
                if (chunkedMode) {
                    log.accept("[INFO] 源表数据量超过内存缓冲阈值（" + bufferMaxRows + " 行 / " + (bufferMaxBytes >> 20) + " MB，单行估算 " + rowBytes
                            + " 字节），切换为分批读取模式，边读边写");
                } else {
                    // 源端已读完，立即释放游标；分批模式需保留游标继续读取
                    closeStatement(srcStmt);
                    srcStmt = null;
                    rs = null;
                    log.accept("[INFO] 源表数据已读入内存，共 " + bufferedRows.size() + " 条，开始写入目标库");
                }
            }
            
            // ── 8. 开启事务（清空之前：PostgreSQL 下“清空 + 插入”作为一个原子操作，失败时清空一并回滚）──
            tgtConn.setAutoCommit(false);
            
            // ── 9. 清空目标表（可选）──
            if (truncateBeforeSync) {
                String tgtQualifiedTable = qualifiedTableName(target, targetTable);
                // TDengine 不支持 TRUNCATE TABLE，清空表数据用 DELETE FROM（不带 WHERE 即删除全部）；
                // PostgreSQL 追加 RESTART IDENTITY，使自增序列归零（MySQL 的 TRUNCATE 本身会重置自增）
                boolean pgRestartIdentity = target.isPostgresql();
                String clearSql;
                if (target.getDbTypeEnum() == DbType.TAOS) {
                    clearSql = "DELETE FROM " + tgtQualifiedTable;
                } else if (pgRestartIdentity) {
                    clearSql = "TRUNCATE TABLE " + tgtQualifiedTable + " RESTART IDENTITY";
                } else {
                    clearSql = "TRUNCATE TABLE " + tgtQualifiedTable;
                }
                log.accept("[INFO] 正在清空目标表: " + clearSql);
                try (Statement truncateStmt = tgtConn.createStatement()) {
                    try {
                        truncateStmt.executeUpdate(clearSql);
                    } catch (SQLException ex) {
                        // 仅当失败原因是“序列权限/属主不足”时才降级；外键引用、锁等待超时等场景普通 TRUNCATE 同样会失败，直接抛出更贴近真实原因
                        if (!pgRestartIdentity || !isPermissionDenied(ex)) {
                            throw ex;
                        }
                        // 事务内的语句失败后事务已 aborted，须先回滚才能继续执行
                        if (!tgtConn.getAutoCommit()) {
                            tgtConn.rollback();
                        }
                        log.accept(LogUtil.warn(LogUtil.logTime() + "[WARN] 无权重置自增序列（" + ex.getMessage() + "），降级为普通 TRUNCATE"));
                        truncateStmt.executeUpdate("TRUNCATE TABLE " + tgtQualifiedTable);
                    }
                }
                log.accept("[INFO] 目标表已清空");
            }
            
            // ── 10. 批量插入（事务已在步骤 8 开启；分批模式下源游标保持打开，边读边写）──
            tgtPstmt = tgtConn.prepareStatement(insertSql);
            
            BatchInserter inserter = new BatchInserter(tgtPstmt, columnTypes, insertIndexes, conflictReachable, log);
            // 先写入预读缓冲的行（首页 / 首批）
            for (Object[] row : bufferedRows) {
                inserter.add(row);
            }
            // 及时释放已写入的行：分批 / 分页模式下堆内存只保留当页或当前批次
            bufferedRows.clear();
            
            if (pageReader != null) {
                // 分页模式：按主键区间逐页读取并写入，每页读完立即关闭游标
                while (!pageReader.isExhausted()) {
                    for (Object[] row : pageReader.nextPage()) {
                        inserter.add(row);
                    }
                }
            } else {
                // 分批模式：继续从源游标读取，边读边写
                while (rs != null && rs.next()) {
                    inserter.add(readRow(rs, insertIndexes));
                }
                if (rs != null) {
                    // 关闭源语句即释放其结果集
                    closeStatement(srcStmt);
                    srcStmt = null;
                    rs = null;
                }
            }
            inserter.flush();
            int totalRows = inserter.getTotalRows();
            
            // ── 11. 提交事务 ──
            tgtConn.commit();
            String conflictDesc;
            if (conflictReachable) {
                conflictDesc = "（遇主键冲突自动更新）";
            } else if (target.getDbTypeEnum() == DbType.TAOS) {
                conflictDesc = "";
            } else if (truncateBeforeSync) {
                conflictDesc = "（纯 INSERT，同步前已清空目标表）";
            } else {
                conflictDesc = "（纯 INSERT，重复同步会产生重复数据）";
            }
            String targetDesc = targetTable.equals(tableName) ? "[" + tableName + "]" : "[" + tableName + "] → [" + targetTable + "]";
            String summary =
                    "<html><body><span style='font-weight:bold;color:green;'>" + LogUtil.logTime() + "[SUCCESS] 同步完成！共同步 " + totalRows + " 条数据"
                            + " 到表 " + targetDesc + conflictDesc + "</span></body></html>";
            log.accept(summary);
            return totalRows;
            
        } catch (Exception e) {
            log.accept(LogUtil.failed(LogUtil.logTime() + "[ERROR] 同步异常 → " + e.getMessage()));
            // ── 12. 异常回滚（仅在事务已开启时回滚：autoCommit=true 的连接调用 rollback 会被驱动拒绝）──
            if (tgtConn != null) {
                try {
                    if (!tgtConn.getAutoCommit()) {
                        tgtConn.rollback();
                        log.accept("[INFO] 事务已回滚，目标库数据未受影响");
                    }
                } catch (SQLException rollbackEx) {
                    log.accept(LogUtil.failed(LogUtil.logTime() + "[ERROR] 事务回滚失败 → " + rollbackEx.getMessage()));
                }
            }
            return -1;
            
        } finally {
            // ── 13. 统一资源释放（只关闭自己创建的连接，复用连接不关闭）──
            closeStatement(srcStmt);
            if (rs != null) {
                try {
                    closeStatement(rs.getStatement());
                } catch (SQLException ignored) {
                }
                try {
                    rs.close();
                } catch (SQLException ignored) {
                }
            }
            if (pageReader != null) {
                pageReader.close();
                pageReader = null;
            }
            closeStatement(tgtPstmt);
            // 流式读取要求 PostgreSQL 源连接处于非自动提交状态，这里恢复，避免遗留事务长期占用源库快照
            if (srcTxStarted && srcConn != null) {
                restoreSourceAutoCommit(srcConn);
            }
            // 恢复复用连接的 autoCommit，避免后续同步的清空语句落在遗留事务中（自建连接直接关闭，无需恢复）
            if (tgtConn != null && !tgtSelfCreated) {
                try {
                    if (!tgtConn.getAutoCommit()) {
                        tgtConn.setAutoCommit(true);
                    }
                } catch (SQLException ignored) {
                }
            }
            if (srcSelfCreated) {
                DbConnector.closeQuietly(srcConn);
            }
            if (tgtSelfCreated) {
                DbConnector.closeQuietly(tgtConn);
            }
            log.accept("[INFO] 同步资源已释放");
        }
    }
    
    // ────────── 私有辅助方法 ──────────
    
    /**
     * 构造源表取数 SQL：有筛选条件时只读取符合条件的行（条件整体加括号，避免与后续 ORDER BY / LIMIT 抢占优先级）
     */
    private static String buildSourceSelectSql(String qualifiedTable, String filter) {
        String sql = "SELECT * FROM " + qualifiedTable;
        return filter == null ? sql : sql + " WHERE (" + filter + ")";
    }
    
    /**
     * 归一化源数据筛选条件：null / 空白返回 null（等于不筛选）。
     * <p>
     * 条件会被原样拼进源库 SELECT，因此只允许单条布尔表达式：出现分号或多行注释符时拒绝，
     * 防止误写成分号分隔的多条语句（PostgreSQL 驱动会执行多语句）。行注释符会把后续附上的 ORDER BY / LIMIT 注释掉，同样拒绝。
     * 检查会跳过字符串字面量：条件值由界面转成字面量后可能包含分号 / 注释符，那不属于 SQL 结构
     *
     * @param sourceFilter 用户填写的 WHERE 片段（可省略结尾分号）
     * @return 可直接拼接的条件；无需筛选时为 null
     * @throws IllegalArgumentException 条件包含分号或注释符，或引号未闭合
     */
    public static String normalizeSourceFilter(String sourceFilter) {
        return SourceFilterUtil.normalizeExpression(sourceFilter);
    }
    
    /**
     * 判断异常是否为“权限/属主不足”。
     * <p>
     * PostgreSQL 权限不足的 SQLState 恒为 42501，序列属主不匹配时消息为 “must be owner of sequence ...”； 其余 TRUNCATE 失败（外键引用、锁超时、表被占用）不应被当作序列权限问题降级处理。
     */
    private boolean isPermissionDenied(SQLException ex) {
        if ("42501".equals(ex.getSQLState())) {
            return true;
        }
        String message = ex.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("permission denied") || lower.contains("must be owner");
    }
    
    /**
     * 计算实际参与同步的源列下标。
     * <p>
     * autoColumns 为空时返回全部列下标；否则排除源表中命中的自增列（名称比较不区分大小写）， 全部列均为自增列时回退为同步全部列。自增列信息由 {@link #fetchAutoIncrementColumns} 提前读取，本方法不再访问源库连接。
     */
    private int[] resolveInsertIndexes(String[] columnNames, java.util.Set<String> autoColumns, String tableName, Consumer<String> log) {
        int[] all = new int[columnNames.length];
        for (int i = 0; i < columnNames.length; i++) {
            all[i] = i;
        }
        if (autoColumns.isEmpty()) {
            return all;
        }
        
        List<Integer> kept = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        for (int i = 0; i < columnNames.length; i++) {
            if (autoColumns.contains(columnNames[i].toLowerCase(java.util.Locale.ROOT))) {
                ignored.add(columnNames[i]);
            } else {
                kept.add(i);
            }
        }
        if (kept.isEmpty()) {
            log.accept("[WARN] 表 [" + tableName + "] 全部字段均为自增列，无法忽略，将同步全部字段");
            return all;
        }
        
        log.accept("[INFO] 已忽略自增列: " + String.join(", ", ignored));
        int[] indexes = new int[kept.size()];
        for (int i = 0; i < kept.size(); i++) {
            indexes[i] = kept.get(i);
        }
        return indexes;
    }
    
    /**
     * 校验被忽略（裁剪）的列在目标表中能否自动取值。
     * <p>
     * 若目标表同名列非自增、NOT NULL 且无默认值，则裁剪后的 INSERT 必然因缺少该列取值而整表失败， 此处提前输出告警，避免用户只看到一句模糊的同步异常。
     */
    private void warnIgnoredColumnsOnTarget(DataSource target, String tableName, int[] insertIndexes, String[] columnNames,
            Connection tgtConn, Consumer<String> log) {
        java.util.Set<Integer> kept = new java.util.HashSet<>();
        for (int idx : insertIndexes) {
            kept.add(idx);
        }
        List<String> ignoredColumns = new ArrayList<>();
        for (int i = 0; i < columnNames.length; i++) {
            if (!kept.contains(i)) {
                ignoredColumns.add(columnNames[i]);
            }
        }
        if (ignoredColumns.isEmpty()) {
            return;
        }
        
        java.util.Map<String, DbConnector.ColumnDetail> tgtColumns;
        try {
            tgtColumns = DbConnector.fetchColumnDetailMap(tgtConn, target, tableName, target.getSchema());
        } catch (Exception ex) {
            // 仅前置提示，驱动不支持元数据（如 TDengine 抛 RuntimeException）时不应影响同步主流程
            log.accept("[WARN] 读取目标表 [" + tableName + "] 列信息失败，无法校验被忽略列的取值: " + ex.getMessage());
            return;
        }
        
        List<String> risky = new ArrayList<>();
        for (String column : ignoredColumns) {
            DbConnector.ColumnDetail detail = tgtColumns.get(column.toLowerCase(java.util.Locale.ROOT));
            if (detail == null || detail.isAutoIncrement || detail.nullable) {
                continue;
            }
            if (detail.defaultValue == null || detail.defaultValue.isBlank()) {
                risky.add(column);
            }
        }
        if (!risky.isEmpty()) {
            log.accept("[WARN] 目标表 [" + tableName + "] 的被忽略列 [" + String.join(", ", risky)
                    + "] 非自增且 NOT NULL 无默认值，本次同步可能因缺少该列取值而整表失败");
        }
    }
    
    /**
     * 判断 upsert 的冲突目标是否可达：只有主键 / 唯一索引的列集被插入列完整覆盖时，冲突才可能命中。
     * <p>
     * 例如勾选“忽略自增ID”后自增主键不在插入列中时，PostgreSQL 的 ON CONFLICT 与 MySQL 的 ON DUPLICATE KEY UPDATE 永远不会触发， 此时应退化为纯 INSERT 并向调用方告警。
     */
    private boolean isConflictReachable(DataSource ds, String tableName, String[] columns, Connection tgtConn, Consumer<String> log)
            throws SQLException {
        if (ds.getDbTypeEnum() == DbType.TAOS) {
            return false;
        }
        java.util.Set<String> inserted = new java.util.HashSet<>();
        for (String col : columns) {
            inserted.add(col.toLowerCase(java.util.Locale.ROOT));
        }
        if (ds.isPostgresql()) {
            List<String> pkColumns = getPrimaryKeyColumns(ds, tableName, tgtConn);
            if (pkColumns.isEmpty()) {
                return false;
            }
            for (String pk : pkColumns) {
                if (!inserted.contains(pk.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
            return true;
        }
        // MySQL：任一唯一索引（含主键 PRIMARY）的列都被插入列覆盖，即可触发 ON DUPLICATE KEY UPDATE
        java.util.Map<String, java.util.Set<String>> uniqueIndexes = new java.util.LinkedHashMap<>();
        try (ResultSet idxRs = tgtConn.getMetaData().getIndexInfo(ds.getDbName(), null, tableName, true, true)) {
            while (idxRs.next()) {
                String indexName = idxRs.getString("INDEX_NAME");
                String columnName = idxRs.getString("COLUMN_NAME");
                if (indexName == null || columnName == null) {
                    continue;
                }
                uniqueIndexes.computeIfAbsent(indexName, k -> new java.util.LinkedHashSet<>())
                        .add(columnName.toLowerCase(java.util.Locale.ROOT));
            }
        } catch (SQLException ex) {
            // 索引元数据读取失败时回退到旧的 upsert 行为（无冲突时无副作用），避免新增的元数据查询导致原本可用的同步失败
            log.accept("[WARN] 读取目标表 [" + tableName + "] 索引信息失败，按可冲突处理（保留 upsert 子句）: " + ex.getMessage());
            return true;
        }
        for (java.util.Set<String> indexColumns : uniqueIndexes.values()) {
            if (!indexColumns.isEmpty() && inserted.containsAll(indexColumns)) {
                return true;
            }
        }
        return false;
    }
    
    /**
     * 动态构建 INSERT 语句（遇主键冲突自动更新字段） MySQL: INSERT INTO ... ON DUPLICATE KEY UPDATE col1=VALUES(col1), ... PostgreSQL: INSERT INTO ... ON CONFLICT
     * (pk_cols) DO UPDATE SET col1=EXCLUDED.col1, ...
     * <p>
     * 仅当冲突目标可达（conflictReachable=true）时才追加 upsert 子句，否则退化为纯 INSERT。
     */
    private String buildInsertSql(DataSource ds, String tableName, String[] columns, Connection tgtConn, boolean conflictReachable)
            throws SQLException {
        String dbType = ds.getDbType();
        String qualifiedTable = qualifiedTableName(ds, tableName);
        StringBuilder cols = new StringBuilder();
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                cols.append(", ");
                placeholders.append(", ");
            }
            cols.append(quoteIdentifier(columns[i], dbType));
            placeholders.append("?");
        }
        String baseSql = "INSERT INTO " + qualifiedTable + " (" + cols + ") VALUES (" + placeholders + ")";
        
        // TDengine: 不支持 ON DUPLICATE KEY UPDATE / ON CONFLICT，
        // 时间戳重复写入按建库 UPDATE 参数处理，此处仅生成纯 INSERT（单表批量）
        if (ds.getDbTypeEnum() == DbType.TAOS || !conflictReachable) {
            return baseSql;
        }
        
        String updateSet = buildUpdateSet(columns, dbType, ds.isPostgresql());
        if (ds.isPostgresql()) {
            // PostgreSQL: 通过 JDBC 元数据获取主键列作为 ON CONFLICT 冲突目标
            String conflictTarget = getConflictTarget(ds, tableName, tgtConn);
            return baseSql + " ON CONFLICT (" + conflictTarget + ") DO UPDATE SET " + updateSet;
        }
        // MySQL: INSERT ... ON DUPLICATE KEY UPDATE
        return baseSql + " ON DUPLICATE KEY UPDATE " + updateSet;
    }
    
    /**
     * 构建主键冲突时的更新子句。 PostgreSQL: col = EXCLUDED.col；MySQL: col = VALUES(col)
     */
    private String buildUpdateSet(String[] columns, String dbType, boolean postgres) {
        StringBuilder updateSet = new StringBuilder();
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                updateSet.append(", ");
            }
            String col = quoteIdentifier(columns[i], dbType);
            updateSet.append(col).append(" = ").append(postgres ? "EXCLUDED." + col : "VALUES(" + col + ")");
        }
        return updateSet.toString();
    }
    
    /**
     * 通过 JDBC 元数据获取表的主键列名（保持元数据返回顺序）
     */
    private List<String> getPrimaryKeyColumns(DataSource ds, String tableName, Connection conn) throws SQLException {
        // MySQL 的库名走 catalog，PostgreSQL 走 schema（可能为 null，传 null 让 JDBC 使用当前 schema）
        String catalog = ds.getDbTypeEnum() == DbType.MYSQL ? ds.getDbName() : null;
        String schema = ds.isPostgresql() ? ds.getSchema() : null;
        // 复合主键必须按 KEY_SEQ 排序，否则行比较 (pk1, pk2) > (?, ?) 与 ORDER BY 的顺序不一致
        java.util.TreeMap<Short, String> ordered = new java.util.TreeMap<>();
        try (ResultSet pkRs = conn.getMetaData().getPrimaryKeys(catalog, schema, tableName)) {
            while (pkRs.next()) {
                String columnName = pkRs.getString("COLUMN_NAME");
                if (columnName != null) {
                    ordered.put(pkRs.getShort("KEY_SEQ"), columnName);
                }
            }
        }
        return new ArrayList<>(ordered.values());
    }
    
    /**
     * 通过 JDBC 元数据获取表的主键列名，拼接为逗号分隔的带引号标识符
     */
    private String getConflictTarget(DataSource ds, String tableName, Connection conn) throws SQLException {
        StringBuilder pkCols = new StringBuilder();
        for (String columnName : getPrimaryKeyColumns(ds, tableName, conn)) {
            if (!pkCols.isEmpty()) {
                pkCols.append(", ");
            }
            pkCols.append(quoteIdentifier(columnName, ds.getDbType()));
        }
        if (pkCols.isEmpty()) {
            throw new SQLException("表 [" + qualifiedTableName(ds, tableName) + "] 未找到主键，无法构建 ON CONFLICT 语句");
        }
        return pkCols.toString();
    }
    
    /**
     * 生成 schema 限定的表名（PostgreSQL 专属；MySQL 返回纯表名）
     */
    private String qualifiedTableName(DataSource ds, String tableName) {
        if (ds.isPostgresql() && ds.getSchema() != null && !ds.getSchema().isBlank()) {
            return quoteIdentifier(ds.getSchema(), ds.getDbType()) + "." + quoteIdentifier(tableName, ds.getDbType());
        }
        return quoteIdentifier(tableName, ds.getDbType());
    }
    
    /**
     * 根据数据库类型对标识符加引号
     */
    private String quoteIdentifier(String name, String dbType) {
        if ("postgresql".equalsIgnoreCase(dbType)) {
            return "\"" + name + "\"";
        }
        // MySQL 使用反引号
        return "`" + name + "`";
    }
    
    private void closeStatement(Statement stmt) {
        if (stmt != null) {
            try {
                stmt.close();
            } catch (SQLException ignored) {
            }
        }
    }
    
    /**
     * 统计批量操作中实际影响的行数 Statement.SUCCESS_NO_INFO（-2）视为成功（计1），Statement.EXECUTE_FAILED（-3）视为失败（不计）
     */
    private int countAffected(int[] results) {
        int count = 0;
        for (int r : results) {
            if (r == Statement.EXECUTE_FAILED) {
                continue;
            }
            // SUCCESS_NO_INFO(-2) 和 >=0 都视为成功
            count++;
        }
        return count;
    }
    
    /**
     * 读取源表自增列集合（供“忽略自增ID”使用）。
     * <p>
     * 必须在打开源表游标之前调用：分批读取模式下源游标会跨整个写入阶段保持打开，流式驱动不允许在同一连接上再执行元数据查询。 读取失败返回空集合（等同不忽略任何列）。
     */
    private java.util.Set<String> fetchAutoIncrementColumns(DataSource source, String tableName, Connection srcConn, Consumer<String> log) {
        try {
            java.util.Set<String> autoColumns = DbConnector.fetchAutoIncrementColumns(srcConn, source, tableName, source.getSchema());
            if (autoColumns.isEmpty()) {
                log.accept("[INFO] 表 [" + tableName + "] 未检测到自增列，将同步全部字段");
            }
            return autoColumns;
        } catch (Exception ex) {
            // 区分“读取失败”与“确实无自增列”，避免用户误以为忽略已生效；驱动不支持元数据时可能抛 RuntimeException
            log.accept("[WARN] 读取源表 [" + tableName + "] 自增列信息失败，将写入全部列: " + ex.getMessage());
            return java.util.Collections.emptySet();
        }
    }
    
    /**
     * 尽力让源端查询走流式读取，避免驱动先把整表结果集缓冲进堆内存。
     * <p>
     * MySQL 只有 fetchSize=Integer.MIN_VALUE 才是逐行读取（正数会被驱动忽略并整表缓冲）； PostgreSQL 仅在非自动提交 + fetchSize&gt;0 时使用游标分块获取，因此需要临时关闭源连接的自动提交。
     * <p>
     * 逐行模式下必须保证游标被关闭后连接才可再次使用：正常路径会读完整个结果集，异常路径由 finally 先关闭源语句释放游标。 源库与目标库复用同一条连接时不开流式：驱动不允许流式游标未读完时在同一连接上执行写入。
     *
     * @param tgtConn 目标库连接（仅用于判断是否与源连接为同一个）
     * @return 是否临时关闭了源连接的自动提交（调用方需在收尾时恢复）
     */
    private boolean enableStreaming(Connection srcConn, Connection tgtConn, Statement stmt, DataSource source, Consumer<String> log) {
        if (srcConn == tgtConn) {
            log.accept("[INFO] 源库与目标库复用同一连接，跳过流式读取，改为按页缓冲结果集");
            return false;
        }
        // 记录原始状态：只有原本是自动提交时才允许改动，避免误回滚调用方自己的事务
        boolean wasAutoCommit = false;
        boolean flipped = false;
        try {
            if (source.getDbTypeEnum() == DbType.MYSQL) {
                stmt.setFetchSize(Integer.MIN_VALUE);
            } else if (source.isPostgresql()) {
                wasAutoCommit = srcConn.getAutoCommit();
                if (wasAutoCommit) {
                    srcConn.setAutoCommit(false);
                    flipped = true;
                }
                stmt.setFetchSize(BATCH_SIZE);
            }
        } catch (Exception ex) {
            // 驱动不支持流式读取时退回默认缓冲，分块仍能把应用侧内存限制在一批之内
            log.accept("[WARN] 开启源表流式读取失败，将按驱动默认方式缓冲结果集: " + ex.getMessage());
            if (wasAutoCommit) {
                // 切换途中失败时自动提交可能已被关闭，立即恢复，避免把复用连接留在事务里
                restoreSourceAutoCommit(srcConn);
            }
            return false;
        }
        return flipped;
    }
    
    /**
     * 把源连接恢复为自动提交：先结束只读事务，再切回 autoCommit。
     * <p>
     * 两步分开 try/catch —— rollback 失败（连接已断、驱动异常）时仍需继续尝试恢复 autoCommit， 否则复用连接会以 autoCommit=false 被放回连接池，污染后续同步。
     */
    private void restoreSourceAutoCommit(Connection srcConn) {
        try {
            srcConn.rollback();
        } catch (SQLException ignored) {
        }
        try {
            srcConn.setAutoCommit(true);
        } catch (SQLException ignored) {
        }
    }
    
    /** 分页读取方式 */
    private enum PagingKind {
        /** 主键区间（keyset）：用主键值作为游标，唯一且有序 */
        KEYSET,
        /** PostgreSQL 物理行号（ctid）：无主键表也能做有序 keyset，但同步期间源表被 UPDATE 会让行位置改变 */
        CTID,
        /** OFFSET 翻页：无主键且无物理行号时的兜底，靠“按全部列排序 + 偏移量”保证多集一致 */
        OFFSET
    }
    
    /** 分页读取计划 */
    private static final class PagingPlan {
        
        /** ctid 伪列别名（追加在结果集末尾，不属于业务列） */
        static final String CTID_ALIAS = "__omnikit_ctid";
        
        final PagingKind kind;
        /** KEYSET 模式的主键列（按 KEY_SEQ 排序） */
        final List<String> keyColumns;
        final int pageLimit;
        final String firstPageSql;
        final String pagedSql;
        /** 结果集末尾追加的伪列数量（CTID 模式为 1） */
        final int extraColumns;
        
        PagingPlan(PagingKind kind, List<String> keyColumns, int pageLimit, String firstPageSql, String pagedSql, int extraColumns) {
            this.kind = kind;
            this.keyColumns = keyColumns;
            this.pageLimit = pageLimit;
            this.firstPageSql = firstPageSql;
            this.pagedSql = pagedSql;
            this.extraColumns = extraColumns;
        }
    }
    
    /**
     * 规划分页读取（仅当源库与目标库共用同一条连接时启用）。
     * <p>
     * 同一连接在流式游标未读完时无法执行写入，于是改为「读一页 → 关游标 → 写一页」：有主键时用主键区间 keyset（不用 OFFSET，避免深翻页重扫）； 无主键时 PostgreSQL 退到物理行号 ctid 做 keyset，其他库再用 OFFSET 兵底，让大表在禁用流式的情况下仍受内存阈值约束。
     *
     * @return 分页计划；连接不同 / 源同表 / TDengine 时返回 null，保持原有全量缓冲或分批读取行为
     */
    private PagingPlan planPaging(DataSource source, String tableName, DataSource target, String targetTable, Connection srcConn,
            Connection tgtConn, String filter, Consumer<String> log) {
        if (srcConn != tgtConn || source.getDbTypeEnum() == DbType.TAOS) {
            return null;
        }
        if (source.getDbTypeEnum() != DbType.POSTGRESQL) {
            // MySQL 的 TRUNCATE 是隐式提交的 DDL，同连接分页路径尚无真实实例验证，保持原有的分批 / 全量缓冲行为
            return null;
        }
        // 同一连接上源表与目标表是同一张物理表时，分页会在读完全部数据前清空源表，剩余页将读不到数据；
        // 这种自表同步只能退回“先全量读入内存、再清空写入”的旧行为（也意味着此场景无法限内存）
        if (isSamePhysicalTable(source, tableName, target, targetTable, srcConn)) {
            log.accept("[WARN] 源表与目标表为同一张表（共用同一连接，" + tableName + " ↔ " + targetTable
                    + "），分页读取会在中途清空源表，改为先全量读入内存再写入");
            return null;
        }
        List<String> keyColumns;
        try {
            keyColumns = getPrimaryKeyColumns(source, tableName, srcConn);
        } catch (Exception ex) {
            // 主键元数据读取失败时无法判断能否安全分页，退回全量缓冲（宁可多占内存，不可静默丢行）
            log.accept("[WARN] 读取源表 [" + tableName + "] 主键信息失败，无法分页读取，将全量缓冲结果集: " + ex.getMessage());
            return null;
        }
        int pageLimit = Math.max(1, bufferMaxRows());
        String qualifiedTable = qualifiedTableName(source, tableName);
        // 筛选条件以字面量拼入：分页 SQL 的占位符只留给游标值，绑参顺序不受影响
        String whereFilter = filter == null ? "" : " WHERE (" + filter + ")";
        String andFilter = filter == null ? "" : " AND (" + filter + ")";
        if (!keyColumns.isEmpty()) {
            StringBuilder orderBy = new StringBuilder();
            for (String column : keyColumns) {
                if (!orderBy.isEmpty()) {
                    orderBy.append(", ");
                }
                orderBy.append(quoteIdentifier(column, source.getDbType()));
            }
            String pageSuffix = " ORDER BY " + orderBy + " LIMIT " + pageLimit;
            String firstPageSql = "SELECT * FROM " + qualifiedTable + whereFilter + pageSuffix;
            // 行比较（(a, b) > (?, ?)）让复合主键也能用 keyset 分页，与 ORDER BY 的列顺序保持一致
            String pagedSql = "SELECT * FROM " + qualifiedTable + " WHERE (" + orderBy + ") > ("
                    + String.join(", ", java.util.Collections.nCopies(keyColumns.size(), "?")) + ")" + andFilter + pageSuffix;
            log.accept("[INFO] 源/目标共用同一连接，改为按主键区间分页读取（主键: " + String.join(", ", keyColumns) + "，每页 " + pageLimit + " 行）");
            return new PagingPlan(PagingKind.KEYSET, keyColumns, pageLimit, firstPageSql, pagedSql, 0);
        }
        // 无主键：PostgreSQL 的 ctid 唯一且可比较，用它能做真正有序的 keyset 分页（无需排序、无需 OFFSET 重扫）
        boolean ctidUsable = source.isPostgresql() && hasPhysicalRowId(srcConn, qualifiedTable);
        if (ctidUsable && !isSinglePhysicalTable(srcConn, qualifiedTable)) {
            // 分区表 / 有继承子表的父表：ctid 只在单个分区内唯一（不同分区都可能有 (0,1)），跨分区既不唯一也不可比较，
            // 用它做游标会静默漏行（实测 1200 行只同步 1195 行），必须退回 OFFSET
            log.accept("[WARN] 源表 [" + tableName + "] 是分区表或有继承子表，ctid 仅在单个分区内唯一，无法作为跨页游标，改用 OFFSET 分页读取");
            ctidUsable = false;
        }
        if (ctidUsable) {
            // 按系统列 ctid 排序：业务列不可能叫 ctid（PG 禁止），不会像伪列别名那样出现“ORDER BY 不明确”
            String pageSuffix = " ORDER BY ctid LIMIT " + pageLimit;
            String firstPageSql = "SELECT *, ctid AS " + PagingPlan.CTID_ALIAS + " FROM " + qualifiedTable + whereFilter + pageSuffix;
            String pagedSql = "SELECT *, ctid AS " + PagingPlan.CTID_ALIAS + " FROM " + qualifiedTable + " WHERE ctid > ?::tid" + andFilter
                    + pageSuffix;
            log.accept("[INFO] 源表 [" + tableName + "] 无主键，改用物理行号 ctid 分页读取，每页 " + pageLimit
                    + " 行（同步期间请勿更新源表，行位置变动会导致漏读或重复）");
            return new PagingPlan(PagingKind.CTID, java.util.Collections.emptyList(), pageLimit, firstPageSql, pagedSql, 1);
        }
        // 兜底：既无主键也无物理行号（视图等）→ OFFSET 翻页。
        // 必须显式排序：不排序时各页的扫描顺序可能不同（并行扫描、计划差异），跨页会既漏行又重复，且两者互相抵消，行数校验也发现不了；
        // 按「全部列」排序后，值相同的并列行彼此等价，任意枚举顺序都不影响最终行集，从而保证多集一致
        int columnCount = probeColumnCount(srcConn, qualifiedTable);
        if (columnCount <= 0) {
            log.accept("[WARN] 无法读取源表 [" + tableName + "] 的列结构，分页不可用，将全量缓冲结果集");
            return null;
        }
        StringBuilder allColumnsOrder = new StringBuilder();
        for (int i = 1; i <= columnCount; i++) {
            if (i > 1) {
                allColumnsOrder.append(", ");
            }
            allColumnsOrder.append(i);
        }
        String orderByClause = " ORDER BY " + allColumnsOrder;
        if (!canSortByAllColumns(srcConn, qualifiedTable, orderByClause)) {
            log.accept("[WARN] 源表 [" + tableName + "] 存在不可排序的列类型，无法保证分页不丢行，将全量缓冲结果集");
            return null;
        }
        String firstPageSql = "SELECT * FROM " + qualifiedTable + whereFilter + orderByClause + " LIMIT " + pageLimit;
        String pagedSql = firstPageSql + " OFFSET ?";
        log.accept("[WARN] 源表 [" + tableName + "] 无主键且无物理行号可用，改用 OFFSET 分页读取，每页 " + pageLimit
                + " 行（按全部列排序以保证不丢行/不重复，大表排序代价较高；同步期间源表若有并发写入，偏移量会漂移导致漏行或重复，"
                + "建议为源表添加主键或改用独立连接同步）");
        return new PagingPlan(PagingKind.OFFSET, java.util.Collections.emptyList(), pageLimit, firstPageSql, pagedSql, 0);
    }
    
    /** 读取源表列数（OFFSET 兜底分页需按列序号构造 ORDER BY） */
    private int probeColumnCount(Connection conn, String qualifiedTable) {
        try (Statement probe = conn.createStatement();
                ResultSet probeRs = probe.executeQuery("SELECT * FROM " + qualifiedTable + " WHERE 1 = 0")) {
            return probeRs.getMetaData().getColumnCount();
        } catch (SQLException ex) {
            return -1;
        }
    }
    
    /** 校验按全部列排序是否可行：json 等无排序运算符的类型应在规划阶段退回全量缓冲，而不是让同步直接失败 */
    private boolean canSortByAllColumns(Connection conn, String qualifiedTable, String orderByClause) {
        try (Statement probe = conn.createStatement()) {
            probe.executeQuery("SELECT * FROM " + qualifiedTable + orderByClause + " LIMIT 1").close();
            return true;
        } catch (SQLException ex) {
            return false;
        }
    }
    
    /**
     * 判断 ctid 能否作为跨页全局游标：必须是单个物理表。
     * <p>
     * 分区表（relkind='p'）与有继承子表的父表会把多个物理表的行合并返回，而 ctid 只在单个分区内唯一，
     * 不同分区可能拥有相同的 ctid，既不可比较也不唯一，用作 keyset 游标会静默漏行。
     */
    private boolean isSinglePhysicalTable(Connection conn, String qualifiedTable) {
        String literal = "'" + qualifiedTable.replace("'", "''") + "'";
        String sql = "SELECT c.relkind, EXISTS (SELECT 1 FROM pg_inherits i WHERE i.inhparent = c.oid) FROM pg_class c"
                + " WHERE c.oid = to_regclass(" + literal + ")";
        try (Statement probe = conn.createStatement(); ResultSet probeRs = probe.executeQuery(sql)) {
            if (!probeRs.next()) {
                return false;
            }
            String relKind = probeRs.getString(1);
            boolean hasChildren = probeRs.getBoolean(2);
            // 'r' 普通表 / 'm' 物化视图才有独立且全局唯一的 ctid
            return !hasChildren && ("r".equals(relKind) || "m".equals(relKind));
        } catch (SQLException ex) {
            // 元数据探测失败时按“不可用”处理，退回 OFFSET（慢但不会丢行）
            return false;
        }
    }
    
    /** 探测表是否具有 PostgreSQL 物理行号 ctid（视图无此系统列；同名用户列会被类型检查排除） */
    private boolean hasPhysicalRowId(Connection conn, String qualifiedTable) {
        try (Statement probe = conn.createStatement();
                ResultSet probeRs = probe.executeQuery("SELECT ctid FROM " + qualifiedTable + " WHERE 1 = 0")) {
            // 表内若存在同名的普通用户列，PG 会优先解析为用户列（类型不是 tid），此时不能拿它当物理行号
            return "tid".equalsIgnoreCase(probeRs.getMetaData().getColumnTypeName(1));
        } catch (SQLException ex) {
            return false;
        }
    }
    
    /**
     * 判断源表与目标表是否落在同一张物理表上（仅在源/目标共用同一条连接时有意义）。
     * <p>
     * PostgreSQL 的 schema 可能为空（走 search_path），因此把两个限定表名解析成 OID 再比较：否则 “public” 与空 schema
     * 指向同一张表时会被误判为不同表，错误启用分页后在读取中途清空源表。
     */
    private boolean isSamePhysicalTable(DataSource source, String sourceTable, DataSource target, String targetTable, Connection srcConn) {
        if (source.getDbTypeEnum() != target.getDbTypeEnum()) {
            return false;
        }
        if (!sourceTable.equals(targetTable)) {
            // PostgreSQL 标识符区分大小写，表名不同必然不是同一张表
            return false;
        }
        if (!source.isPostgresql()) {
            // 只有 PostgreSQL 会进入分页规划；其余库类型保守按同一张表处理
            return true;
        }
        String srcLiteral = "'" + qualifiedTableName(source, sourceTable).replace("'", "''") + "'";
        String tgtLiteral = "'" + qualifiedTableName(target, targetTable).replace("'", "''") + "'";
        String sql = "SELECT to_regclass(" + srcLiteral + ") IS NOT DISTINCT FROM to_regclass(" + tgtLiteral + ")";
        try (Statement probe = srcConn.createStatement(); ResultSet probeRs = probe.executeQuery(sql)) {
            return probeRs.next() && probeRs.getBoolean(1);
        } catch (SQLException ex) {
            // 解析失败按“同一张表”处理：保守禁用分页
            return true;
        }
    }
    
    /**
     * 分页读取器（源/目标共用一条连接时使用）。
     * <p>
     * 每页读完立即关闭游标，堆内存只保留一页：页大小取行数阈值，页内累计估算字节超过内存阈值时提前截断， 剩余行由下一页从断点续读（主键值 / ctid / OFFSET）。
     */
    private final class PagedSourceReader {
        
        private final Connection conn;
        private final PagingPlan plan;
        private final int[] insertIndexes;
        private final long maxBytes;
        private final long rowBytes;
        private final Consumer<String> log;
        /** KEYSET 存上一页最后一行的主键值；CTID 存物理行号 */
        private final Object[] lastKey;
        /** KEYSET 主键列在结果集中的下标（1-based）：按位置取值，避开仅大小写不同的重名列歧义 */
        private int[] keyIndexes;
        /** OFFSET 模式已读出的行数（也是下一页的起始偏移） */
        private long consumed;
        private boolean exhausted;
        private PreparedStatement pstmt;
        private int readPages = 0;
        
        PagedSourceReader(Connection conn, PagingPlan plan, int[] insertIndexes, long maxBytes, long rowBytes, Consumer<String> log) {
            this.conn = conn;
            this.plan = plan;
            this.insertIndexes = insertIndexes;
            this.maxBytes = maxBytes;
            this.rowBytes = rowBytes;
            this.log = log;
            this.lastKey = new Object[plan.kind == PagingKind.KEYSET ? plan.keyColumns.size() : 1];
        }
        
        /** 读取首页（复用步骤 3 已打开的游标），调用方负责随后关闭该游标 */
        List<Object[]> readFirst(ResultSet rs) throws SQLException {
            List<Object[]> rows = new ArrayList<>();
            readInto(rs, rows);
            logPage(rows.size());
            return rows;
        }
        
        /** 从断点读取下一页；已无数据时返回空列表 */
        List<Object[]> nextPage() throws SQLException {
            if (exhausted) {
                return java.util.Collections.emptyList();
            }
            if (pstmt == null) {
                pstmt = conn.prepareStatement(plan.pagedSql);
            }
            if (plan.kind == PagingKind.OFFSET) {
                // 偏移量必须是已读出的行数：页内被字节阈值提前截断时不能按页大小递进，否则会漏行
                pstmt.setLong(1, consumed);
            } else {
                for (int i = 0; i < lastKey.length; i++) {
                    pstmt.setObject(i + 1, lastKey[i]);
                }
            }
            List<Object[]> rows = new ArrayList<>();
            // 记下请求前的游标：若页末游标没有前进，再取一次会拿到同一页，必须直接失败而不是反复重复写入
            Object[] previousKey = lastKey.clone();
            try (ResultSet pageRs = pstmt.executeQuery()) {
                readInto(pageRs, rows);
            }
            if (plan.kind != PagingKind.OFFSET && !exhausted && java.util.Arrays.equals(previousKey, lastKey)) {
                throw new SQLException("分页游标未推进（当前游标 " + java.util.Arrays.toString(lastKey) + "），已中止同步以避免重复写入或无限读取");
            }
            logPage(rows.size());
            return rows;
        }
        
        boolean isExhausted() {
            return exhausted;
        }
        
        void close() {
            closeStatement(pstmt);
            pstmt = null;
        }
        
        private void readInto(ResultSet pageRs, List<Object[]> rows) throws SQLException {
            long bytes = 0;
            int read = 0;
            boolean truncated = false;
            // ctid 伪列固定在结果集末尾，按序号取值可避开“同名列”歧义
            int keyIndex = plan.kind == PagingKind.CTID ? pageRs.getMetaData().getColumnCount() : 0;
            if (plan.kind == PagingKind.KEYSET && keyIndexes == null) {
                keyIndexes = resolveKeyIndexes(pageRs.getMetaData());
            }
            while (pageRs.next()) {
                rows.add(readRow(pageRs, insertIndexes));
                rememberKey(pageRs, keyIndex);
                read++;
                bytes += rowBytes;
                if (bytes >= maxBytes) {
                    // 达到内存阈值即提前结束本页，剩余行由下一页从断点续读
                    truncated = true;
                    break;
                }
            }
            consumed += read;
            // 结果集已读完且不足一页，说明后面没有数据（满页时还需再取一次确认）
            exhausted = !truncated && read < plan.pageLimit;
        }
        
        /**
         * 解析主键列在结果集中的下标。
         * <p>
         * 不能用 ResultSet.getObject(列名)：驱动按列名查找时会把 "ID" 匹配到同时存在的 "id"（实测取到错列），
         * 游标一旦取错列就会跳行或反复读同一页，因此先精确匹配列标签，再不区分大小写兼容一次，都找不到则直接报错。
         */
        private int[] resolveKeyIndexes(ResultSetMetaData meta) throws SQLException {
            int columnCount = meta.getColumnCount();
            int[] indexes = new int[plan.keyColumns.size()];
            for (int k = 0; k < indexes.length; k++) {
                String expected = plan.keyColumns.get(k);
                int found = 0;
                for (int col = 1; col <= columnCount && found == 0; col++) {
                    if (expected.equals(meta.getColumnLabel(col))) {
                        found = col;
                    }
                }
                for (int col = 1; col <= columnCount && found == 0; col++) {
                    if (expected.equalsIgnoreCase(meta.getColumnLabel(col))) {
                        found = col;
                    }
                }
                if (found == 0) {
                    throw new SQLException("结果集中找不到主键列 [" + expected + "]，无法继续分页读取");
                }
                indexes[k] = found;
            }
            return indexes;
        }
        
        /** 记住本页最后一行的游标位置：KEYSET 存主键值，CTID 存物理行号 */
        private void rememberKey(ResultSet pageRs, int keyIndex) throws SQLException {
            if (plan.kind == PagingKind.KEYSET) {
                // 主键列按位置取值：列名可能与其他列仅大小写不同
                for (int i = 0; i < lastKey.length; i++) {
                    lastKey[i] = pageRs.getObject(keyIndexes[i]);
                }
            } else if (plan.kind == PagingKind.CTID) {
                lastKey[0] = pageRs.getString(keyIndex);
            }
        }
        
        private void logPage(int rows) {
            readPages++;
            if (rows > 0) {
                log.accept("[INFO] 分页读取第 " + readPages + " 页，共 " + rows + " 条");
            }
        }
    }
    
    /** 全量缓冲的行数阈值（系统属性 omnikit.syncBufferMaxRows 可覆盖） */
    private int bufferMaxRows() {
        Integer value = Integer.getInteger("omnikit.syncBufferMaxRows");
        return value == null || value <= 0 ? DEFAULT_BUFFER_MAX_ROWS : value;
    }
    
    /** 全量缓冲的内存阈值（系统属性 omnikit.syncBufferMaxBytes 可覆盖） */
    private long bufferMaxBytes() {
        Long value = Long.getLong("omnikit.syncBufferMaxBytes");
        return value == null || value <= 0 ? DEFAULT_BUFFER_MAX_BYTES : value;
    }
    
    /**
     * 估算一行数据占用的堆内存：按列声明长度的 UTF-8 最坏情况（4 字节/字符）累加，单列上限 1 MB，避免 BLOB/大文本把估算值放大到失真。
     */
    private long estimateRowBytes(ResultSetMetaData meta, int[] insertIndexes) throws SQLException {
        long bytes = 64; // 行数组与对象头等固定开销
        for (int idx : insertIndexes) {
            int displaySize = meta.getColumnDisplaySize(idx + 1);
            if (displaySize <= 0) {
                displaySize = 32; // 驱动未提供列长度时的经验值
            }
            bytes += Math.min((long) displaySize * 4L, 1024L * 1024L) + 16L;
        }
        return bytes;
    }
    
    /**
     * 读取一行数据，只保留参与同步的列（顺序与 insertIndexes 一致）
     */
    private Object[] readRow(ResultSet rs, int[] insertIndexes) throws SQLException {
        Object[] row = new Object[insertIndexes.length];
        for (int i = 0; i < insertIndexes.length; i++) {
            row[i] = rs.getObject(insertIndexes[i] + 1);
        }
        return row;
    }
    
    /**
     * 批量插入器：按 BATCH_SIZE 分批执行并统计成功行数。
     * <p>
     * 分批读取模式下每读到一行就交给它，堆内存只保留不足一批的行；进度日志与原先逐批插入保持一致。
     */
    private final class BatchInserter {
        
        private final PreparedStatement pstmt;
        private final int[] columnTypes;
        private final int[] insertIndexes;
        private final String progressSuffix;
        private final Consumer<String> log;
        private int batchCount = 0;
        private int totalRows = 0;
        
        BatchInserter(PreparedStatement pstmt, int[] columnTypes, int[] insertIndexes, boolean conflictReachable, Consumer<String> log) {
            this.pstmt = pstmt;
            this.columnTypes = columnTypes;
            this.insertIndexes = insertIndexes;
            this.progressSuffix = conflictReachable ? "（含主键冲突自动更新）" : "";
            this.log = log;
        }
        
        void add(Object[] row) throws SQLException {
            for (int i = 0; i < row.length; i++) {
                if (row[i] == null) {
                    // TDengine 驱动的 setObject 不接受 null（内部调用 getClass()），需用 setNull
                    pstmt.setNull(i + 1, columnTypes[insertIndexes[i]]);
                } else {
                    pstmt.setObject(i + 1, row[i]);
                }
            }
            pstmt.addBatch();
            batchCount++;
            if (batchCount >= BATCH_SIZE) {
                flush();
            }
        }
        
        void flush() throws SQLException {
            if (batchCount == 0) {
                return;
            }
            try {
                totalRows += countAffected(pstmt.executeBatch());
            } finally {
                // 失败时调用方会整体回滚，这里只保证批次状态一致，不让残留批次影响计数
                batchCount = 0;
            }
            log.accept("[INFO] 已同步 " + totalRows + " 条" + progressSuffix + "...");
        }
        
        int getTotalRows() {
            return totalRows;
        }
    }
    
    /**
     * 导出指定表的 INSERT SQL 脚本（指定列）
     *
     * @param ds          数据源配置
     * @param tableName   表名
     * @param wrapper     已有连接（可为 null）
     * @param columnNames 要导出的列名列表，为 null 或空则导出所有列
     * @return INSERT SQL 脚本字符串，失败时返回空串
     */
    public String exportInsertScript(DataSource ds, String tableName, ConnectionWrapper wrapper, List<String> columnNames) {
        return exportInsertScript(ds, tableName, wrapper, columnNames, -1);
    }
    
    /**
     * 导出指定表的 INSERT SQL 脚本（指定列，可限制行数用于预览）
     *
     * @param ds          数据源配置
     * @param tableName   表名
     * @param wrapper     已有连接（可为 null）
     * @param columnNames 要导出的列名列表，为 null 或空则导出所有列
     * @param limit       最大导出行数，<= 0 表示不限制
     * @return INSERT SQL 脚本字符串，失败时返回空串
     */
    public String exportInsertScript(DataSource ds, String tableName, ConnectionWrapper wrapper, List<String> columnNames, int limit) {
        StringBuilder script = new StringBuilder();
        Connection conn = null;
        boolean selfCreated = false;
        Statement stmt = null;
        ResultSet rs = null;
        
        try {
            if (wrapper != null && wrapper.getConnection() != null) {
                conn = wrapper.getConnection();
            } else {
                conn = DbConnector.getConnection(ds);
                selfCreated = true;
            }
            
            String qualifiedTable = qualifiedTableName(ds, tableName);
            String dbType = ds.getDbType();
            
            boolean selectAllColumns = (columnNames == null || columnNames.isEmpty());
            
            // 表头注释
            script.append("-- ============================================\n");
            script.append("-- 表: ").append(qualifiedTable).append("\n");
            script.append("-- 数据库: ").append(ds.getDbType().toUpperCase()).append(" | ").append(ds.getHost()).append(":").append(ds.getPort())
                    .append("/").append(ds.getDbName()).append("\n");
            if (!selectAllColumns) {
                script.append("-- 导出列: ").append(String.join(", ", columnNames)).append("\n");
            }
            if (limit > 0) {
                script.append("-- 预览模式: 仅显示前 ").append(limit).append(" 条数据\n");
            }
            script.append("-- 导出时间: ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
            script.append("-- ============================================\n\n");
            
            // 构建 SELECT 语句
            String selectSql;
            if (selectAllColumns) {
                selectSql = "SELECT * FROM " + qualifiedTable;
            } else {
                String quotedCols = String.join(", ", columnNames.stream().map(c -> quoteIdentifier(c, dbType)).toArray(String[]::new));
                selectSql = "SELECT " + quotedCols + " FROM " + qualifiedTable;
            }
            
            stmt = conn.createStatement();
            rs = stmt.executeQuery(selectSql);
            
            ResultSetMetaData meta = rs.getMetaData();
            int columnCount = meta.getColumnCount();
            String[] actualColumnNames = new String[columnCount];
            for (int i = 0; i < columnCount; i++) {
                actualColumnNames[i] = meta.getColumnName(i + 1);
            }
            
            String cols = String.join(", ", java.util.Arrays.stream(actualColumnNames).map(c -> quoteIdentifier(c, dbType)).toArray(String[]::new));
            
            int rowCount = 0;
            while (rs.next()) {
                StringBuilder values = new StringBuilder();
                for (int i = 0; i < columnCount; i++) {
                    if (i > 0) {
                        values.append(", ");
                    }
                    values.append(formatSqlValue(rs, i + 1, meta.getColumnType(i + 1)));
                }
                script.append("INSERT INTO ").append(qualifiedTable).append(" (").append(cols).append(") VALUES (").append(values).append(");\n");
                rowCount++;
                if (limit > 0 && rowCount >= limit) {
                    break;
                }
            }
            
            script.append("\n-- 共导出 ").append(rowCount).append(" 条数据");
            if (limit > 0 && rowCount >= limit) {
                script.append("（预览截断）");
            }
            script.append("\n");
            return script.toString();
            
        } catch (Exception e) {
            script.append("-- [ERROR] 导出失败: ").append(e.getMessage()).append("\n");
            return script.toString();
        } finally {
            // 仅关闭自建连接；复用连接传 null 保持打开
            DbConnector.closeResources(selfCreated ? conn : null, stmt, rs);
        }
    }
    
    /**
     * 将 ResultSet 中的值格式化为 SQL 字面量
     */
    private String formatSqlValue(ResultSet rs, int columnIndex, int sqlType) throws SQLException {
        Object value = rs.getObject(columnIndex);
        if (value == null || rs.wasNull()) {
            return "NULL";
        }
        switch (sqlType) {
            case Types.TINYINT:
            case Types.SMALLINT:
            case Types.INTEGER:
            case Types.BIGINT:
            case Types.FLOAT:
            case Types.DOUBLE:
            case Types.DECIMAL:
            case Types.NUMERIC:
            case Types.REAL:
                return value.toString();
            case Types.BIT:
            case Types.BOOLEAN:
                return ((Boolean) value) ? "1" : "0";
            case Types.DATE:
            case Types.TIME:
            case Types.TIMESTAMP:
            case Types.TIMESTAMP_WITH_TIMEZONE:
                return "'" + escapeSqlString(value.toString()) + "'";
            default:
                return "'" + escapeSqlString(value.toString()) + "'";
        }
    }
    
    /**
     * 转义 SQL 字符串中的特殊字符
     */
    private String escapeSqlString(String str) {
        if (str == null) {
            return "";
        }
        return str.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r");
    }
    
    // ────────── 表结构比较 ──────────
    
    /**
     * 比较源表和目标表的列结构差异，返回结构化差异列表
     *
     * @param srcColumns 源表列详情
     * @param tgtColumns 目标表列详情
     * @param srcDs      源数据源配置（用于 SQL 生成）
     * @param tgtDs      目标数据源配置（用于 SQL 生成）
     * @return 差异列表
     */
    public List<ColumnDiff> compareTableStructure(List<DbConnector.ColumnDetail> srcColumns, List<DbConnector.ColumnDetail> tgtColumns,
            DataSource srcDs, DataSource tgtDs) {
        List<ColumnDiff> diffs = new ArrayList<>();
        String tgtDbType = tgtDs.getDbType();
        
        // 源表列名 -> 列详情映射
        java.util.Map<String, DbConnector.ColumnDetail> srcMap = new java.util.LinkedHashMap<>();
        for (DbConnector.ColumnDetail col : srcColumns) {
            srcMap.put(col.columnName.toLowerCase(), col);
        }
        // 目标表列名 -> 列详情映射
        java.util.Map<String, DbConnector.ColumnDetail> tgtMap = new java.util.LinkedHashMap<>();
        for (DbConnector.ColumnDetail col : tgtColumns) {
            tgtMap.put(col.columnName.toLowerCase(), col);
        }
        
        // 1. 目标表缺少的列（需 ADD）
        for (DbConnector.ColumnDetail srcCol : srcColumns) {
            if (!tgtMap.containsKey(srcCol.columnName.toLowerCase())) {
                ColumnDiff diff = new ColumnDiff();
                diff.type = DiffType.ADD_COLUMN;
                diff.columnName = srcCol.columnName;
                diff.srcColumn = srcCol;
                diff.alterSql = buildAddColumnSql(srcCol, tgtDbType);
                diffs.add(diff);
            }
        }
        
        // 2. 目标表多余的列（需 DROP）
        for (DbConnector.ColumnDetail tgtCol : tgtColumns) {
            if (!srcMap.containsKey(tgtCol.columnName.toLowerCase())) {
                ColumnDiff diff = new ColumnDiff();
                diff.type = DiffType.DROP_COLUMN;
                diff.columnName = tgtCol.columnName;
                diff.tgtColumn = tgtCol;
                diff.alterSql = buildDropColumnSql(tgtCol, tgtDbType);
                diffs.add(diff);
            }
        }
        
        // 3. 类型/约束不同的列（需 MODIFY）
        for (DbConnector.ColumnDetail srcCol : srcColumns) {
            DbConnector.ColumnDetail tgtCol = tgtMap.get(srcCol.columnName.toLowerCase());
            if (tgtCol != null && !columnsEqual(srcCol, tgtCol)) {
                ColumnDiff diff = new ColumnDiff();
                // 如果结构相同仅注释不同，标记为 COMMENT_DIFF
                if (columnsStructEqual(srcCol, tgtCol) && !commentsEqual(srcCol, tgtCol)) {
                    diff.type = DiffType.COMMENT_DIFF;
                } else {
                    diff.type = DiffType.MODIFY_COLUMN;
                }
                diff.columnName = srcCol.columnName;
                diff.srcColumn = srcCol;
                diff.tgtColumn = tgtCol;
                diff.alterSql = buildModifyColumnSql(srcCol, tgtCol, tgtDbType);
                diffs.add(diff);
            }
        }
        
        return diffs;
    }
    
    /**
     * 比较源表和目标表的索引差异，返回索引差异列表
     *
     * @param srcIndexes 源表索引详情
     * @param tgtIndexes 目标表索引详情
     * @param tgtDbType  目标库类型（用于 SQL 生成）
     * @param tgtSchema  目标库 schema（PostgreSQL 时为 schema 名，MySQL 时为 null）
     * @return 索引差异列表
     */
    public List<IndexDiff> compareIndexes(List<DbConnector.IndexDetail> srcIndexes, List<DbConnector.IndexDetail> tgtIndexes, String tgtDbType,
            String tgtSchema) {
        List<IndexDiff> diffs = new ArrayList<>();
        
        // 按索引名分组: 索引名 → 列名列表（保持顺序）
        java.util.Map<String, List<DbConnector.IndexDetail>> srcIdxMap = groupIndexesByName(srcIndexes);
        java.util.Map<String, List<DbConnector.IndexDetail>> tgtIdxMap = groupIndexesByName(tgtIndexes);
        
        // 1. 目标表缺少的索引（需 ADD）
        for (String idxName : srcIdxMap.keySet()) {
            if (!tgtIdxMap.containsKey(idxName)) {
                List<DbConnector.IndexDetail> idxCols = srcIdxMap.get(idxName);
                IndexDiff diff = new IndexDiff();
                diff.type = DiffType.ADD_INDEX;
                diff.indexName = idxName;
                diff.srcIndexColumns = idxCols;
                diff.alterSql = buildAddIndexSql(idxName, idxCols, tgtDbType);
                diffs.add(diff);
            }
        }
        
        // 2. 目标表多余的索引（需 DROP）
        for (String idxName : tgtIdxMap.keySet()) {
            if (!srcIdxMap.containsKey(idxName)) {
                IndexDiff diff = new IndexDiff();
                diff.type = DiffType.DROP_INDEX;
                diff.indexName = idxName;
                diff.tgtIndexColumns = tgtIdxMap.get(idxName);
                diff.alterSql = buildDropIndexSql(idxName, tgtDbType, tgtSchema);
                diffs.add(diff);
            }
        }
        
        // 3. 同名索引但定义不同（列或唯一性不同）
        for (String idxName : srcIdxMap.keySet()) {
            List<DbConnector.IndexDetail> srcCols = srcIdxMap.get(idxName);
            List<DbConnector.IndexDetail> tgtCols = tgtIdxMap.get(idxName);
            if (tgtCols != null && !indexesEqual(srcCols, tgtCols)) {
                IndexDiff diff = new IndexDiff();
                diff.type = DiffType.MODIFY_INDEX;
                diff.indexName = idxName;
                diff.srcIndexColumns = srcCols;
                diff.tgtIndexColumns = tgtCols;
                // 修改索引 = 先 DROP 再 ADD
                diff.alterSql = buildDropIndexSql(idxName, tgtDbType, tgtSchema) + ";\n" + buildAddIndexSql(idxName, srcCols, tgtDbType);
                diffs.add(diff);
            }
        }
        
        return diffs;
    }
    
    /**
     * 按索引名分组，同一索引的多列按 ordinalPosition 排序
     */
    private java.util.Map<String, List<DbConnector.IndexDetail>> groupIndexesByName(List<DbConnector.IndexDetail> indexes) {
        java.util.Map<String, List<DbConnector.IndexDetail>> map = new java.util.LinkedHashMap<>();
        for (DbConnector.IndexDetail idx : indexes) {
            map.computeIfAbsent(idx.indexName, k -> new ArrayList<>()).add(idx);
        }
        // 每组内按 ordinalPosition 排序
        for (List<DbConnector.IndexDetail> cols : map.values()) {
            cols.sort((a, b) -> Short.compare(a.ordinalPosition, b.ordinalPosition));
        }
        return map;
    }
    
    /**
     * 判断两个索引是否相同（比较列列表和唯一性）
     */
    private boolean indexesEqual(List<DbConnector.IndexDetail> a, List<DbConnector.IndexDetail> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            DbConnector.IndexDetail ia = a.get(i);
            DbConnector.IndexDetail ib = b.get(i);
            if (!ia.columnName.equalsIgnoreCase(ib.columnName)) {
                return false;
            }
            if (ia.nonUnique != ib.nonUnique) {
                return false;
            }
            // 比较排序方向（null 视为 "A"）
            String dirA = ia.ascOrDesc != null ? ia.ascOrDesc : "A";
            String dirB = ib.ascOrDesc != null ? ib.ascOrDesc : "A";
            if (!dirA.equals(dirB)) {
                return false;
            }
        }
        return true;
    }
    
    private static boolean isPostgresqlType(String dbType) {
        return "postgresql".equalsIgnoreCase(dbType);
    }
    
    /**
     * 构建 CREATE INDEX 语句
     */
    private String buildAddIndexSql(String indexName, List<DbConnector.IndexDetail> cols, String dbType) {
        StringBuilder sql = new StringBuilder();
        boolean isUnique = !cols.isEmpty() && !cols.get(0).nonUnique;
        
        sql.append("CREATE ");
        if (isUnique) {
            sql.append("UNIQUE ");
        }
        sql.append("INDEX ");
        if (isPostgresqlType(dbType)) {
            sql.append("\"").append(indexName).append("\"");
        } else {
            sql.append("`").append(indexName).append("`");
        }
        sql.append(" ON "); // 表名由 generateAlterScript 拼接
        
        // 列列表
        StringBuilder colList = new StringBuilder();
        for (DbConnector.IndexDetail col : cols) {
            if (!colList.isEmpty()) {
                colList.append(", ");
            }
            String quotedCol = isPostgresqlType(dbType) ? "\"" + col.columnName + "\"" : "`" + col.columnName + "`";
            colList.append(quotedCol);
            if ("D".equals(col.ascOrDesc)) {
                colList.append(" DESC");
            }
        }
        sql.append("(").append(colList).append(")");
        
        return sql.toString();
    }
    
    /**
     * 构建 DROP INDEX 语句
     */
    private String buildDropIndexSql(String indexName, String dbType, String schema) {
        if (isPostgresqlType(dbType)) {
            // PostgreSQL: DROP INDEX 需要带上 schema 前缀
            if (schema != null && !schema.isBlank()) {
                return "DROP INDEX IF EXISTS \"" + schema + "\".\"" + indexName + "\"";
            }
            return "DROP INDEX IF EXISTS \"" + indexName + "\"";
        }
        // MySQL: DROP INDEX ON table
        return "DROP INDEX `" + indexName + "`";
    }
    
    /**
     * 根据差异列表生成完整的 ALTER TABLE 脚本（含索引差异）
     *
     * @param tableName  表名（裸表名）
     * @param diffs      列差异列表
     * @param tgtDbType  目标库类型
     * @param schema     目标库 schema（MySQL 为 null，PostgreSQL 为 schema 名）
     * @param indexDiffs 索引差异列表（可为 null 或空）
     */
    public String generateAlterScript(String tableName, List<ColumnDiff> diffs, String tgtDbType, String schema, List<IndexDiff> indexDiffs) {
        StringBuilder script = new StringBuilder();
        String fullName = buildFullTableName(tableName, tgtDbType, schema);
        
        int totalDiffs = diffs.size() + (indexDiffs != null ? indexDiffs.size() : 0);
        if (totalDiffs == 0) {
            return "-- 表结构一致，无需修改\n";
        }
        
        script.append("-- ============================================\n");
        script.append("-- 表结构同步脚本: ").append(fullName).append("\n");
        script.append("-- 目标库类型: ").append(tgtDbType.toUpperCase()).append("\n");
        script.append("-- 差异数: ").append(totalDiffs).append("\n");
        script.append("-- ============================================\n\n");
        
        // 按类型排序：ADD 在前，MODIFY/COMMENT 在中，DROP 在后，索引在列之后
        java.util.List<ColumnDiff> sorted = new java.util.ArrayList<>(diffs);
        sorted.sort((a, b) -> {
            int orderA = a.type == DiffType.ADD_COLUMN ? 0 : a.type == DiffType.DROP_COLUMN ? 2 : 1;
            int orderB = b.type == DiffType.ADD_COLUMN ? 0 : b.type == DiffType.DROP_COLUMN ? 2 : 1;
            return Integer.compare(orderA, orderB);
        });
        
        for (ColumnDiff diff : sorted) {
            script.append("-- ").append(diff.type.getLabel()).append(": ").append(diff.columnName).append("\n");
            
            if (diff.type == DiffType.COMMENT_DIFF) {
                if (isPostgresqlType(tgtDbType)) {
                    String commentSql = buildPgCommentSql(diff.srcColumn, diff.tgtColumn, fullName);
                    if (commentSql != null) {
                        script.append(commentSql).append(";\n\n");
                    }
                } else {
                    script.append("ALTER TABLE ").append(fullName).append(" ").append(diff.alterSql).append(";\n\n");
                }
            } else if (diff.type == DiffType.MODIFY_COLUMN) {
                script.append("ALTER TABLE ").append(fullName).append(" ").append(diff.alterSql).append(";\n\n");
                if (isPostgresqlType(tgtDbType) && diff.srcColumn != null && diff.tgtColumn != null) {
                    String commentSql = buildPgCommentSql(diff.srcColumn, diff.tgtColumn, fullName);
                    if (commentSql != null) {
                        script.append(commentSql).append(";\n\n");
                    }
                }
            } else {
                script.append("ALTER TABLE ").append(fullName).append(" ").append(diff.alterSql).append(";\n\n");
                if (diff.type == DiffType.ADD_COLUMN && isPostgresqlType(tgtDbType) && diff.srcColumn != null && diff.srcColumn.comment != null
                        && !diff.srcColumn.comment.isBlank()) {
                    String quotedCol = quoteIdentifier(diff.srcColumn.columnName, tgtDbType);
                    script.append("COMMENT ON COLUMN ").append(fullName).append(".").append(quotedCol).append(" IS '")
                            .append(escapeSqlString(diff.srcColumn.comment.trim())).append("';\n\n");
                }
            }
        }
        
        // 索引差异 DDL
        if (indexDiffs != null && !indexDiffs.isEmpty()) {
            script.append("-- ============================================\n");
            script.append("-- 索引差异\n");
            script.append("-- ============================================\n\n");
            
            // 先 DROP 后 ADD/新建
            List<IndexDiff> sortedIdx = new java.util.ArrayList<>(indexDiffs);
            sortedIdx.sort((a, b) -> {
                int orderA = a.type == DiffType.DROP_INDEX ? 0 : a.type == DiffType.ADD_INDEX ? 2 : 1;
                int orderB = b.type == DiffType.DROP_INDEX ? 0 : b.type == DiffType.ADD_INDEX ? 2 : 1;
                return Integer.compare(orderA, orderB);
            });
            
            for (IndexDiff idxDiff : sortedIdx) {
                script.append("-- ").append(idxDiff.type.getLabel()).append(": ").append(idxDiff.indexName).append(" (")
                        .append(idxDiff.getColumnNames()).append(")");
                if (idxDiff.isUnique()) {
                    script.append(" UNIQUE");
                }
                script.append("\n");
                
                if (idxDiff.type == DiffType.MODIFY_INDEX) {
                    // 先 DROP 再 CREATE
                    String dropSql = buildDropIndexSql(idxDiff.indexName, tgtDbType, schema);
                    String addSql = buildAddIndexSql(idxDiff.indexName, idxDiff.srcIndexColumns, tgtDbType);
                    // DROP INDEX 对于 MySQL 需要表名
                    if (isPostgresqlType(tgtDbType)) {
                        script.append(dropSql).append(";\n");
                    } else {
                        script.append("ALTER TABLE ").append(fullName).append(" ").append(dropSql).append(";\n");
                    }
                    script.append(addSql.replace(" ON ", " ON " + fullName + " ")).append(";\n\n");
                } else if (idxDiff.type == DiffType.ADD_INDEX) {
                    String addSql = buildAddIndexSql(idxDiff.indexName, idxDiff.srcIndexColumns, tgtDbType);
                    script.append(addSql.replace(" ON ", " ON " + fullName + " ")).append(";\n\n");
                } else if (idxDiff.type == DiffType.DROP_INDEX) {
                    String dropSql = buildDropIndexSql(idxDiff.indexName, tgtDbType, schema);
                    if (isPostgresqlType(tgtDbType)) {
                        script.append(dropSql).append(";\n\n");
                    } else {
                        script.append("ALTER TABLE ").append(fullName).append(" ").append(dropSql).append(";\n\n");
                    }
                }
            }
        }
        
        script.append("-- 脚本生成完毕\n");
        return script.toString();
    }
    
    /**
     * 构建带 schema 前缀的完整表名
     */
    private String buildFullTableName(String tableName, String dbType, String schema) {
        if (schema != null && !schema.isBlank()) {
            return quoteIdentifier(schema, dbType) + "." + quoteIdentifier(tableName, dbType);
        }
        return quoteIdentifier(tableName, dbType);
    }
    
    /**
     * 构建 ADD COLUMN 子句
     */
    private String buildAddColumnSql(DbConnector.ColumnDetail col, String dbType) {
        return "ADD COLUMN " + buildColumnDefinition(col, dbType);
    }
    
    /**
     * 构建 DROP COLUMN 子句
     */
    private String buildDropColumnSql(DbConnector.ColumnDetail col, String dbType) {
        return "DROP COLUMN " + quoteIdentifier(col.columnName, dbType);
    }
    
    /**
     * 构建 MODIFY COLUMN 子句
     */
    private String buildModifyColumnSql(DbConnector.ColumnDetail srcCol, DbConnector.ColumnDetail tgtCol, String dbType) {
        if (isPostgresqlType(dbType)) {
            return buildPgModifyColumnSql(srcCol, tgtCol);
        }
        // MySQL: MODIFY COLUMN
        return "MODIFY COLUMN " + buildColumnDefinition(srcCol, dbType);
    }
    
    /**
     * PostgreSQL 修改列的 SQL（需要用 ALTER COLUMN ... TYPE / SET NOT NULL 等组合） 注意：COMMENT ON COLUMN 是独立语句，不放在 ALTER TABLE 中，由 generateAlterScript 单独处理
     */
    private String buildPgModifyColumnSql(DbConnector.ColumnDetail srcCol, DbConnector.ColumnDetail tgtCol) {
        StringBuilder sql = new StringBuilder();
        String quotedName = quoteIdentifier(srcCol.columnName, "postgresql");
        
        // 类型变更
        if (!srcCol.dataType.equalsIgnoreCase(tgtCol.dataType) || srcCol.columnSize != tgtCol.columnSize) {
            String typeDef = srcCol.dataType;
            if (srcCol.columnSize > 0 && needsSize(typeDef)) {
                typeDef += "(" + srcCol.columnSize + ")";
            }
            sql.append("ALTER COLUMN ").append(quotedName).append(" TYPE ").append(typeDef).append(";\n");
        }
        
        // NOT NULL 变更
        if (srcCol.nullable != tgtCol.nullable) {
            if (!srcCol.nullable) {
                sql.append("ALTER COLUMN ").append(quotedName).append(" SET NOT NULL;\n");
            } else {
                sql.append("ALTER COLUMN ").append(quotedName).append(" DROP NOT NULL;\n");
            }
        }
        
        // 默认值变更
        String srcDef = srcCol.defaultValue;
        String tgtDef = tgtCol.defaultValue;
        boolean srcHasDefault = srcDef != null && !srcDef.isBlank();
        boolean tgtHasDefault = tgtDef != null && !tgtDef.isBlank();
        if (srcHasDefault != tgtHasDefault || (srcHasDefault && !srcDef.equals(tgtDef))) {
            if (srcHasDefault) {
                sql.append("ALTER COLUMN ").append(quotedName).append(" SET DEFAULT ").append(srcDef).append(";\n");
            } else {
                sql.append("ALTER COLUMN ").append(quotedName).append(" DROP DEFAULT;\n");
            }
        }
        
        // 去掉末尾多余的 ;\n
        String result = sql.toString().trim();
        if (result.endsWith(";")) {
            result = result.substring(0, result.length() - 1);
        }
        return result.replace("\n", "\n    "); // 缩进后续 ALTER
    }
    
    /**
     * 构建 PostgreSQL COMMENT ON COLUMN 独立语句（含完整表名）
     *
     * @param srcCol   源列详情
     * @param tgtCol   目标列详情
     * @param fullName 完整表名（含 schema 前缀）
     * @return COMMENT ON COLUMN 语句，如果注释无变化则返回 null
     */
    private String buildPgCommentSql(DbConnector.ColumnDetail srcCol, DbConnector.ColumnDetail tgtCol, String fullName) {
        String srcComment = srcCol.comment != null ? srcCol.comment.trim() : "";
        String tgtComment = tgtCol.comment != null ? tgtCol.comment.trim() : "";
        if (srcComment.equals(tgtComment)) {
            return null;
        }
        String quotedCol = quoteIdentifier(srcCol.columnName, "postgresql");
        if (!srcComment.isEmpty()) {
            return "COMMENT ON COLUMN " + fullName + "." + quotedCol + " IS '" + escapeSqlString(srcComment) + "'";
        } else {
            return "COMMENT ON COLUMN " + fullName + "." + quotedCol + " IS NULL";
        }
    }
    
    /**
     * 构建列定义字符串
     */
    private String buildColumnDefinition(DbConnector.ColumnDetail col, String dbType) {
        StringBuilder def = new StringBuilder();
        def.append(quoteIdentifier(col.columnName, dbType)).append(" ");
        
        String type = col.dataType;
        if (col.columnSize > 0 && needsSize(type)) {
            type += "(" + col.columnSize + ")";
        }
        def.append(type);
        
        if (!col.nullable) {
            def.append(" NOT NULL");
        } else {
            def.append(" NULL");
        }
        
        if (col.defaultValue != null && !col.defaultValue.isBlank()) {
            def.append(" DEFAULT ").append(col.defaultValue);
        }
        
        if (col.isAutoIncrement) {
            if (isPostgresqlType(dbType)) {
                // PG 自增列已经通过 SERIAL 类型处理，不需要额外子句
            } else {
                def.append(" AUTO_INCREMENT");
            }
        }
        
        // MySQL: MODIFY/ADD COLUMN 支持 COMMENT 子句
        if (!isPostgresqlType(dbType)) {
            if (col.comment != null && !col.comment.isBlank()) {
                def.append(" COMMENT '").append(escapeSqlString(col.comment)).append("'");
            }
        }
        
        return def.toString();
    }
    
    /**
     * 判断两个列的属性是否完全相等（包含注释比较）
     */
    private boolean columnsEqual(DbConnector.ColumnDetail a, DbConnector.ColumnDetail b) {
        if (!a.dataType.equalsIgnoreCase(b.dataType)) {
            return false;
        }
        if (a.columnSize != b.columnSize) {
            return false;
        }
        if (a.nullable != b.nullable) {
            return false;
        }
        String defA = a.defaultValue != null ? a.defaultValue.trim() : null;
        String defB = b.defaultValue != null ? b.defaultValue.trim() : null;
        if (defA == null && defB == null) {
            // 继续检查注释
        } else if (defA == null || defB == null) {
            return false;
        } else if (!defA.equalsIgnoreCase(defB)) {
            return false;
        }
        // 比较注释
        String commentA = a.comment != null ? a.comment.trim() : "";
        String commentB = b.comment != null ? b.comment.trim() : "";
        return commentA.equals(commentB);
    }
    
    /**
     * 判断两个列的结构属性（不含注释）是否相等
     */
    private boolean columnsStructEqual(DbConnector.ColumnDetail a, DbConnector.ColumnDetail b) {
        if (!a.dataType.equalsIgnoreCase(b.dataType)) {
            return false;
        }
        if (a.columnSize != b.columnSize) {
            return false;
        }
        if (a.nullable != b.nullable) {
            return false;
        }
        String defA = a.defaultValue != null ? a.defaultValue.trim() : null;
        String defB = b.defaultValue != null ? b.defaultValue.trim() : null;
        if (defA == null && defB == null) {
            return true;
        }
        if (defA == null || defB == null) {
            return false;
        }
        return defA.equalsIgnoreCase(defB);
    }
    
    /**
     * 判断两个列的注释是否相等
     */
    private boolean commentsEqual(DbConnector.ColumnDetail a, DbConnector.ColumnDetail b) {
        String commentA = a.comment != null ? a.comment.trim() : "";
        String commentB = b.comment != null ? b.comment.trim() : "";
        return commentA.equals(commentB);
    }
    
    /**
     * 判断数据类型是否需要 SIZE 参数
     */
    private boolean needsSize(String dataType) {
        if (dataType == null) {
            return false;
        }
        String upper = dataType.toUpperCase();
        // 不需要 size 的类型
        return !upper.equals("TEXT") && !upper.equals("LONGTEXT") && !upper.equals("MEDIUMTEXT") && !upper.equals("TINYTEXT") && !upper.equals("DATE")
                && !upper.equals("DATETIME") && !upper.equals("TIMESTAMP") && !upper.equals("TIME") && !upper.equals("YEAR") && !upper.equals(
                "BOOLEAN") && !upper.equals("BOOL") && !upper.equals("JSON") && !upper.equals("JSONB") && !upper.equals("BLOB") && !upper.equals(
                "LONGBLOB") && !upper.equals("MEDIUMBLOB") && !upper.equals("TINYBLOB") && !upper.equals("SERIAL") && !upper.equals("BIGSERIAL")
                && !upper.equals("SMALLSERIAL") && !upper.equals("UUID") && !upper.equals("INT4") && !upper.equals("INT8") && !upper.equals("INT2")
                && !upper.equals("FLOAT4") && !upper.equals("FLOAT8");
    }
    
    /**
     * 差异类型（列 + 索引）
     */
    @Getter
    public enum DiffType {
        ADD_COLUMN("新增列"),
        DROP_COLUMN("删除多余列"),
        MODIFY_COLUMN("修改列"),
        COMMENT_DIFF("注释差异"),
        ADD_INDEX("新增索引"),
        DROP_INDEX("删除多余索引"),
        MODIFY_INDEX("修改索引");
        
        private final String label;
        
        DiffType(String label) {
            this.label = label;
        }
    }
    
    /**
     * 列差异详情
     */
    public static class ColumnDiff {
        
        public DiffType type;
        
        public String columnName;
        
        public DbConnector.ColumnDetail srcColumn;
        
        public DbConnector.ColumnDetail tgtColumn;
        
        public String alterSql;
        
        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("[").append(type.getLabel()).append("] ").append(columnName);
            if (type == DiffType.MODIFY_COLUMN && tgtColumn != null && srcColumn != null) {
                sb.append("\n  目标: ").append(tgtColumn.toString());
                sb.append("\n  源  : ").append(srcColumn.toString());
            }
            if (alterSql != null) {
                sb.append("\n  SQL: ").append(alterSql);
            }
            return sb.toString();
        }
    }
    
    // ────────── 导出 CREATE TABLE DDL ──────────
    
    /**
     * 生成单表的完整 CREATE TABLE DDL（含索引和注释）
     *
     * @param ds        数据源配置
     * @param tableName 表名
     * @param schema    schema 名（MySQL 为 null，PostgreSQL 为 schema 名）
     * @return 完整 CREATE TABLE 语句，失败时返回带错误注释的字符串
     */
    public String generateCreateTableDDL(DataSource ds, String tableName, String schema) {
        StringBuilder ddl = new StringBuilder();
        try {
            String dbType = ds.getDbType();
            boolean isPg = isPostgresqlType(dbType);
            String fullName = buildFullTableName(tableName, dbType, schema);
            
            List<DbConnector.ColumnDetail> columns = DbConnector.fetchColumnDetails(ds, tableName, schema);
            if (columns.isEmpty()) {
                return "-- 无法获取表 " + fullName + " 的列信息\n";
            }
            
            List<DbConnector.IndexDetail> indexes = DbConnector.fetchIndexes(ds, tableName, schema);
            
            // ── 表头注释 ──
            ddl.append("-- ============================================\n");
            ddl.append("-- 表结构: ").append(fullName).append("\n");
            ddl.append("-- 数据库: ").append(dbType.toUpperCase()).append(" | ").append(ds.getHost()).append(":").append(ds.getPort()).append("/")
                    .append(ds.getDbName()).append("\n");
            ddl.append("-- 导出时间: ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
            ddl.append("-- ============================================\n\n");
            
            ddl.append("DROP TABLE IF EXISTS ").append(fullName).append(";\n\n");
            ddl.append("CREATE TABLE ").append(fullName).append(" (\n");
            
            // ── 列定义 ──
            List<String> pkColumns = new ArrayList<>();
            for (int i = 0; i < columns.size(); i++) {
                DbConnector.ColumnDetail col = columns.get(i);
                String colDef = buildColumnDefForDDL(col, isPg);
                ddl.append("    ").append(colDef);
                if (i < columns.size() - 1 || !pkColumns.isEmpty()) {
                    ddl.append(",");
                }
                ddl.append("\n");
                if (col.isPrimaryKey) {
                    pkColumns.add(quoteIdentifier(col.columnName, dbType));
                }
            }
            
            // ── PRIMARY KEY ──
            if (!pkColumns.isEmpty()) {
                ddl.append("    PRIMARY KEY (").append(String.join(", ", pkColumns)).append(")\n");
            }
            
            // ── 表选项 ──
            if (isPg) {
                ddl.append(");\n");
            } else {
                ddl.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;\n");
            }
            
            // ── PostgreSQL 列注释 ──
            if (isPg) {
                ddl.append("\n");
                for (DbConnector.ColumnDetail col : columns) {
                    if (col.comment != null && !col.comment.isBlank()) {
                        ddl.append("COMMENT ON COLUMN ").append(fullName).append(".\"").append(col.columnName).append("\" IS '")
                                .append(escapeSqlString(col.comment.trim())).append("';\n");
                    }
                }
            }
            
            // ── 索引（独立 CREATE INDEX 语句）──
            if (!indexes.isEmpty()) {
                ddl.append("\n");
                java.util.Map<String, List<DbConnector.IndexDetail>> grouped = groupIndexesByName(indexes);
                for (java.util.Map.Entry<String, List<DbConnector.IndexDetail>> entry : grouped.entrySet()) {
                    String idxName = entry.getKey();
                    List<DbConnector.IndexDetail> idxCols = entry.getValue();
                    ddl.append(buildAddIndexSql(idxName, idxCols, dbType).replace(" ON ", " ON " + fullName + " ")).append(";\n");
                }
            }
            
            ddl.append("\n");
            return ddl.toString();
            
        } catch (Exception e) {
            return "-- [ERROR] 生成 DDL 失败: " + e.getMessage() + "\n";
        }
    }
    
    /**
     * 为 CREATE TABLE DDL 构建列定义（不同于 ALTER 场景，需区分 PG SERIAL 类型）
     */
    private String buildColumnDefForDDL(DbConnector.ColumnDetail col, boolean isPg) {
        StringBuilder def = new StringBuilder();
        String quotedName = isPg ? "\"" + col.columnName + "\"" : "`" + col.columnName + "`";
        def.append(quotedName).append(" ");
        
        // PostgreSQL: 自增列映射为 SERIAL 类型
        String typeStr = col.dataType;
        if (isPg && col.isAutoIncrement) {
            String upper = typeStr.toUpperCase();
            if ("INTEGER".equals(upper) || "INT".equals(upper) || "INT4".equals(upper)) {
                typeStr = "SERIAL";
            } else if ("BIGINT".equals(upper) || "INT8".equals(upper)) {
                typeStr = "BIGSERIAL";
            } else if ("SMALLINT".equals(upper) || "INT2".equals(upper)) {
                typeStr = "SMALLSERIAL";
            }
        }
        def.append(typeStr);
        
        if (col.columnSize > 0 && needsSizeForDDL(typeStr, isPg, col.isAutoIncrement)) {
            def.append("(").append(col.columnSize).append(")");
        }
        
        if (!col.nullable) {
            def.append(" NOT NULL");
        }
        
        if (col.defaultValue != null && !col.defaultValue.isBlank()) {
            def.append(" DEFAULT ").append(col.defaultValue);
        }
        
        if (!isPg && col.isAutoIncrement) {
            def.append(" AUTO_INCREMENT");
        }
        
        if (!isPg && col.comment != null && !col.comment.isBlank()) {
            def.append(" COMMENT '").append(escapeSqlString(col.comment.trim())).append("'");
        }
        
        return def.toString();
    }
    
    /**
     * 判断 DDL 中的类型是否需要 SIZE（SERIAL/BIGSERIAL 不需要，与 needsSize 略有不同）
     */
    private boolean needsSizeForDDL(String dataType, boolean isPg, boolean isAutoIncrement) {
        if (isPg && isAutoIncrement) {
            String upper = dataType.toUpperCase();
            if ("SERIAL".equals(upper) || "BIGSERIAL".equals(upper) || "SMALLSERIAL".equals(upper)) {
                return false;
            }
        }
        return needsSize(dataType);
    }
    
    /**
     * 索引差异详情
     */
    public static class IndexDiff {
        
        public DiffType type;
        
        public String indexName;
        
        public List<DbConnector.IndexDetail> srcIndexColumns;
        
        public List<DbConnector.IndexDetail> tgtIndexColumns;
        
        public String alterSql;
        
        /**
         * 获取索引包含的列名（逗号分隔）
         */
        public String getColumnNames() {
            List<DbConnector.IndexDetail> cols = srcIndexColumns != null ? srcIndexColumns : tgtIndexColumns;
            if (cols == null || cols.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (DbConnector.IndexDetail col : cols) {
                if (!sb.isEmpty()) {
                    sb.append(", ");
                }
                sb.append(col.columnName);
            }
            return sb.toString();
        }
        
        /**
         * 是否为唯一索引
         */
        public boolean isUnique() {
            List<DbConnector.IndexDetail> cols = srcIndexColumns != null ? srcIndexColumns : tgtIndexColumns;
            return cols != null && !cols.isEmpty() && !cols.get(0).nonUnique;
        }
        
        @Override
        public String toString() {
            return "[" + type.getLabel() + "] " + indexName + " (" + getColumnNames() + ")" + (isUnique() ? " UNIQUE" : "");
        }
    }
}
