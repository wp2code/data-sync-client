package com.omnikit.util;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.omnikit.model.AiEnvConfig;
import com.omnikit.model.DataSource;
import com.omnikit.model.DbType;
import com.omnikit.model.FilterCondition;
import com.omnikit.model.GitLabAuthConfig;
import com.omnikit.model.KafkaConnection;
import com.omnikit.model.KafkaTopic;
import com.omnikit.model.ProgramConfig;
import com.omnikit.model.Script;
import com.omnikit.model.SyncTemplate;
import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteException;

/**
 * SQLite 本地持久化工具类（单例模式） 负责数据库与数据表的自动初始化，以及数据源配置的增删改查
 */
public class SQLiteConfigUtil {
    
    private static final Logger logger = LoggerFactory.getLogger(SQLiteConfigUtil.class);
    
    private static final String DB_FILE;
    
    private static final String DB_URL;
    
    private static final String GITHUB_PAT_PREFIX = "github_pat_";
    
    /** 同步配置（源数据筛选）读写等待锁的超时时间（毫秒）：并发保存时先让 SQLite 等待，而不是立即抛 SQLITE_BUSY */
    private static final int LOCAL_DB_BUSY_TIMEOUT_MS = 5000;
    
    /** 同步配置读写的最大尝试次数（含首次），仅在锁冲突时重试 */
    private static final int LOCAL_DB_MAX_ATTEMPTS = 3;
    
    /** 锁冲突重试的退避基数（毫秒），按已尝试次数线性放大 */
    private static final long LOCAL_DB_RETRY_BACKOFF_MS = 80L;
    
    static {
        File dataDir = getDataDir();
        DB_FILE = new File(dataDir, "datasource_config.db").getAbsolutePath();
        DB_URL = "jdbc:sqlite:" + DB_FILE;
    }
    
    /**
     * 获取应用数据目录：启动程序同目录的 data 子目录（JAR 运行取 JAR 所在目录，
     * IDE 开发或无法定位时回退 user.dir），不存在时自动创建。
     * 供 SQLite 数据库与程序容器日志等持久化文件统一使用，避免各自重复定位逻辑
     */
    public static File getDataDir() {
        String appDir;
        try {
            File codeFile = new File(SQLiteConfigUtil.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (codeFile.isFile()) {
                // 打包为 JAR 运行，使用 JAR 所在目录
                appDir = codeFile.getParent();
            } else {
                // IDE 开发环境，使用当前工作目录
                appDir = System.getProperty("user.dir");
            }
        } catch (Exception e) {
            appDir = System.getProperty("user.dir");
        }
        File dataDir = new File(appDir, "data");
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        return dataDir;
    }
    
    // ────────── 建表 DDL ──────────
    private static final String CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS data_source_config (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                source_name VARCHAR(64)  NOT NULL UNIQUE,
                db_type     VARCHAR(16)  NOT NULL,
                host        VARCHAR(128) NOT NULL,
                port        VARCHAR(16)  NOT NULL,
                db_name     VARCHAR(64)  NOT NULL,
                schema_name VARCHAR(64)  DEFAULT 'public',
                username    VARCHAR(64)  NOT NULL,
                password    VARCHAR(128) NOT NULL,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """;
    
    private static final String CREATE_SCRIPT_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS script_config (
                id                INTEGER PRIMARY KEY AUTOINCREMENT,
                script_name       VARCHAR(128) NOT NULL UNIQUE,
                group_name        VARCHAR(64)  DEFAULT NULL,
                script_type       VARCHAR(16)  NOT NULL DEFAULT 'sql',
                db_type           VARCHAR(16)  NOT NULL DEFAULT 'mysql',
                content           TEXT         DEFAULT NULL,
                remark            TEXT         DEFAULT NULL,
                git_lab_config_id INTEGER      DEFAULT NULL,
                project_or_id     VARCHAR(128) DEFAULT NULL,
                branch            VARCHAR(64)  DEFAULT NULL,
                file_path         VARCHAR(256) DEFAULT NULL,
                create_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time       TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """;
    
    private static final String CREATE_GITLAB_CONFIG_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS gitlab_config (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                name        VARCHAR(64)  DEFAULT NULL,
                url         VARCHAR(256) NOT NULL,
                username    VARCHAR(64)  NOT NULL,
                password    VARCHAR(128) NOT NULL,
                remark      TEXT         DEFAULT NULL,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """;
    
    private static final String CREATE_AI_ENV_CONFIG_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS ai_env_config (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                env_name    VARCHAR(64)  NOT NULL UNIQUE,
                host        VARCHAR(256) NOT NULL,
                save_api    VARCHAR(256) DEFAULT '/pilot/training/knowledge/batch-save',
                update_api  VARCHAR(256) DEFAULT '/pilot/training/knowledge/update',
                delete_api  VARCHAR(256) DEFAULT '/pilot/training/knowledge/delete',
                list_api    VARCHAR(256) DEFAULT '/pilot/training/knowledge/all-list',
                train_api   VARCHAR(256) DEFAULT '/pilot/training/knowledge/runBatchTraining',
                stop_train_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/stopBatchTraining',
                training_cast_time_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/training-cast-time',
                update_user_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/batch-update',
                answer_info_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/answer/info',
                answer_list_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/answer/list',
                answer_update_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/answer/update',
                answer_delete_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/answer/delete',
                answer_source_info_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/info',
                user_list_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/user/list',
                project_list_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/project/list',
                ai_meta_config_api VARCHAR(256) DEFAULT '/pilot/training/knowledge/ai-meta/config',
                headers     TEXT         DEFAULT NULL,
                selected    INTEGER      DEFAULT 0,
                remark      TEXT         DEFAULT NULL,
                create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """;
    
    // 程序容器配置表
    private static final String CREATE_PROGRAM_CONFIG_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS program_config (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                name         VARCHAR(64)  NOT NULL UNIQUE,
                group_name   VARCHAR(64)  DEFAULT NULL,
                program_path VARCHAR(512) NOT NULL,
                program_type VARCHAR(16)  DEFAULT NULL,
                arguments    TEXT         DEFAULT NULL,
                jvm_args     TEXT         DEFAULT NULL,
                env_vars     TEXT         DEFAULT NULL,
                work_dir     VARCHAR(512) DEFAULT NULL,
                jre_path     VARCHAR(512) DEFAULT NULL,
                python_path  VARCHAR(512) DEFAULT NULL,
                stop_command VARCHAR(512) DEFAULT NULL,
                last_pid     INTEGER      DEFAULT NULL,
                remark       TEXT         DEFAULT NULL,
                create_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """;

    // Kafka 连接配置表（消息队列数据推送）
    private static final String CREATE_KAFKA_CONNECTION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS kafka_connection_config (
                id               INTEGER PRIMARY KEY AUTOINCREMENT,
                name             VARCHAR(64)  NOT NULL UNIQUE,
                bootstrap_servers VARCHAR(256) NOT NULL,
                extra_config     TEXT         DEFAULT NULL,
                remark           TEXT         DEFAULT NULL,
                create_time      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                update_time      TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            );
            """;
    
    // Kafka Topic 表：每个连接下单独维护（connection_id + topic_name 唯一）
    private static final String CREATE_KAFKA_TOPIC_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS kafka_topic_config (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                connection_id INTEGER      NOT NULL,
                topic_name    VARCHAR(256) NOT NULL,
                remark        TEXT         DEFAULT NULL,
                create_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                UNIQUE(connection_id, topic_name)
            );
            """;

    // 同步源数据筛选表：只需源侧作用域（筛选只决定读取哪些行），同样跨会话保留
    // filter_json 存可视化条件的 JSON（当前写入口）；filter_sql 仅为兼容上一版手写条件保留，新写入置空
    // config_name 是该表配置的名称（开箱默认为表名，可由用户改名；空值读取时回落为表名）
    private static final String CREATE_SYNC_TABLE_FILTER_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS sync_table_filter (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                source_name   VARCHAR(64)  NOT NULL,
                source_db     VARCHAR(64)  NOT NULL DEFAULT '',
                source_schema VARCHAR(64)  NOT NULL DEFAULT '',
                source_table  VARCHAR(128) NOT NULL,
                filter_sql    TEXT         NOT NULL DEFAULT '',
                filter_json   TEXT         NOT NULL DEFAULT '',
                config_name   VARCHAR(128) NOT NULL DEFAULT '',
                update_time   TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                UNIQUE(source_name, source_db, source_schema, source_table)
            );
            """;
    
    // 同步模板表：一份命名模板 = 备注 + 源/目标数据源与库、模式 + 表清单 + 三项规则（清空目标表 / 忽略自增ID / 源数据条件筛选）
    // tables_json 存表名数组；filter_json 存“表名 → 条件列表”的 JSON（即使当时未勾选筛选也保存，便于下次直接启用）
    private static final String CREATE_SYNC_TEMPLATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS sync_template (
                id               INTEGER PRIMARY KEY AUTOINCREMENT,
                template_name    VARCHAR(128) NOT NULL,
                remark           VARCHAR(256) NOT NULL DEFAULT '',
                source_name      VARCHAR(64)  NOT NULL,
                source_db        VARCHAR(64)  NOT NULL DEFAULT '',
                source_schema    VARCHAR(64)  NOT NULL DEFAULT '',
                target_name      VARCHAR(64)  NOT NULL,
                target_db        VARCHAR(64)  NOT NULL DEFAULT '',
                target_schema    VARCHAR(64)  NOT NULL DEFAULT '',
                tables_json      TEXT         NOT NULL DEFAULT '[]',
                truncate_flag    INTEGER      NOT NULL DEFAULT 0,
                ignore_auto_flag INTEGER      NOT NULL DEFAULT 0,
                filter_flag      INTEGER      NOT NULL DEFAULT 0,
                filter_json      TEXT         NOT NULL DEFAULT '{}',
                update_time      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                UNIQUE(template_name)
            );
            """;
    
    // 通用键值配置表（如更新检查间隔、上次检查时间等）
    private static final String CREATE_APP_CONFIG_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS app_config (
                key   VARCHAR(64) PRIMARY KEY,
                value TEXT        DEFAULT NULL
            );
            """;
    
    // ────────── 单例 ──────────
    private static final SQLiteConfigUtil INSTANCE = new SQLiteConfigUtil();
    
    private SQLiteConfigUtil() {
    }
    
    public static SQLiteConfigUtil getInstance() {
        return INSTANCE;
    }
    
    // ────────── 初始化 ──────────
    
    /**
     * 检测并创建本地 SQLite 数据库与数据表（工具启动时调用一次）
     */
    public void initialize() {
        try {
            Class.forName("org.sqlite.JDBC");
            try (Connection conn = getConnection();
                    Statement stmt = conn.createStatement()) {
                stmt.execute(CREATE_TABLE_SQL);
                stmt.execute(CREATE_SCRIPT_TABLE_SQL);
                stmt.execute(CREATE_GITLAB_CONFIG_TABLE_SQL);
                stmt.execute(CREATE_AI_ENV_CONFIG_TABLE_SQL);
                stmt.execute(CREATE_PROGRAM_CONFIG_TABLE_SQL);
                stmt.execute(CREATE_APP_CONFIG_TABLE_SQL);
                stmt.execute(CREATE_KAFKA_CONNECTION_TABLE_SQL);
                stmt.execute(CREATE_KAFKA_TOPIC_TABLE_SQL);
                stmt.execute(CREATE_SYNC_TABLE_FILTER_TABLE_SQL);
                stmt.execute(CREATE_SYNC_TEMPLATE_TABLE_SQL);
                ensureSyncTableFilterColumns(stmt);
                ensureSyncTemplateColumns(stmt);
                ensureAiEnvConfigColumns(stmt);
                ensureScriptConfigColumns(stmt);
                ensureProgramConfigColumns(stmt);
                ensureProgramNameUniqueIndex(stmt);
                seedDefaultAiEnv(stmt);
                seedDefaultAppConfig(stmt);
            }
        } catch (Exception e) {
            logger.error("[SQLite] 初始化失败", e);
        }
    }
    
    // ────────── CRUD ──────────
    
    // ────────── 通用键值配置（app_config） ──────────
    
    /**
     * 读取字符串配置，不存在或读取失败时返回默认值
     */
    public String getAppConfig(String key, String defaultValue) {
        String sql = "SELECT value FROM app_config WHERE key = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String value = rs.getString("value");
                    return value != null ? value : defaultValue;
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 读取配置失败: {}", key, e);
        }
        return defaultValue;
    }
    
    /**
     * 读取整型配置，不存在或非法时返回默认值
     */
    public int getIntAppConfig(String key, int defaultValue) {
        try {
            return Integer.parseInt(getAppConfig(key, String.valueOf(defaultValue)).trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
    
    /**
     * 写入配置（不存在则插入，存在则更新）
     */
    public boolean setAppConfig(String key, String value) {
        String sql = "INSERT INTO app_config (key, value) VALUES (?, ?) " + "ON CONFLICT(key) DO UPDATE SET value = excluded.value";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 写入配置失败: {}", key, e);
            return false;
        }
    }
    
    /**
     * 保存数据源配置
     */
    public boolean saveDataSource(DataSource ds) {
        String sql = "INSERT INTO data_source_config (source_name, db_type, host, port, db_name, schema_name, username, password) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ds.getSourceName());
            ps.setString(2, ds.getDbType());
            ps.setString(3, ds.getHost());
            ps.setString(4, ds.getPort());
            ps.setString(5, ds.getDbName());
            ps.setString(6, ds.getSchema());
            ps.setString(7, ds.getUsername());
            ps.setString(8, ds.getPassword());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 保存数据源失败", e);
            return false;
        }
    }
    
    /**
     * 加载所有已保存的数据源名称
     */
    public List<String> loadAllSourceNames() {
        List<String> names = new ArrayList<>();
        String sql = "SELECT source_name FROM data_source_config ORDER BY update_time DESC";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                String name = rs.getString("source_name");
                if (name != null) {
                    names.add(name);
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 查询数据源名称列表失败", e);
        }
        return names;
    }
    
    /**
     * 根据名称加载完整数据源配置
     */
    public DataSource loadDataSourceByName(String sourceName) {
        String sql = "SELECT * FROM data_source_config WHERE source_name = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sourceName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapRowToDataSource(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载数据源配置失败", e);
        }
        return null;
    }
    
    /**
     * 更新数据源配置（以 source_name 为条件）
     */
    public boolean updateDataSource(DataSource ds) {
        String sql = "UPDATE data_source_config SET db_type = ?, host = ?, port = ?, db_name = ?, schema_name = ?, "
                + "username = ?, password = ?, source_name = ?, update_time = CURRENT_TIMESTAMP " + "WHERE source_name = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ds.getDbType());
            ps.setString(2, ds.getHost());
            ps.setString(3, ds.getPort());
            ps.setString(4, ds.getDbName());
            ps.setString(5, ds.getSchema());
            ps.setString(6, ds.getUsername());
            ps.setString(7, ds.getPassword());
            ps.setString(8, ds.getSourceName());
            ps.setString(9, ds.getSourceName());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新数据源失败", e);
            return false;
        }
    }
    
    /**
     * 删除指定名称的数据源配置
     */
    public boolean deleteDataSource(String sourceName) {
        String sql = "DELETE FROM data_source_config WHERE source_name = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sourceName);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 删除数据源失败", e);
            return false;
        }
    }
    
    // ────────── 脚本配置 CRUD ──────────
    
    /**
     * 保存脚本配置
     */
    public boolean saveScript(Script script) {
        String sql = "INSERT INTO script_config (script_name, group_name, script_type, db_type, content, remark, git_lab_config_id, project_or_id, branch, file_path) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, script.getScriptName());
            ps.setString(2, script.getGroupName());
            ps.setString(3, script.resolveScriptType());
            ps.setString(4, script.getDbType() != null ? script.getDbType().getKey() : null);
            ps.setString(5, script.getContent());
            ps.setString(6, script.getRemark());
            if (script.getGitLabConfigId() != null) {
                ps.setLong(7, script.getGitLabConfigId());
            } else {
                ps.setNull(7, java.sql.Types.BIGINT);
            }
            ps.setString(8, script.getProjectOrId());
            ps.setString(9, script.getBranch());
            ps.setString(10, script.getFilePath());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 保存脚本失败", e);
            return false;
        }
    }
    
    /**
     * 加载所有脚本配置
     */
    public List<Script> loadAllScripts() {
        List<Script> scripts = new ArrayList<>();
        String sql = "SELECT * FROM script_config ORDER BY update_time DESC";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                scripts.add(mapRowToScript(rs));
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载脚本列表失败", e);
        }
        return scripts;
    }
    
    /**
     * 根据名称加载脚本配置
     */
    public Script loadScriptByName(String scriptName) {
        String sql = "SELECT * FROM script_config WHERE script_name = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scriptName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapRowToScript(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载脚本失败", e);
        }
        return null;
    }
    
    /**
     * 更新脚本配置（以 id 为条件）
     */
    public boolean updateScript(Script script) {
        String sql = "UPDATE script_config SET script_name = ?, group_name = ?, script_type = ?, db_type = ?, content = ?, remark = ?, git_lab_config_id = ?, project_or_id = ?, branch = ?, file_path = ?, update_time = CURRENT_TIMESTAMP WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, script.getScriptName());
            ps.setString(2, script.getGroupName());
            ps.setString(3, script.resolveScriptType());
            ps.setString(4, script.getDbType() != null ? script.getDbType().getKey() : null);
            ps.setString(5, script.getContent());
            ps.setString(6, script.getRemark());
            if (script.getGitLabConfigId() != null) {
                ps.setLong(7, script.getGitLabConfigId());
            } else {
                ps.setNull(7, java.sql.Types.BIGINT);
            }
            ps.setString(8, script.getProjectOrId());
            ps.setString(9, script.getBranch());
            ps.setString(10, script.getFilePath());
            ps.setLong(11, script.getId());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新脚本失败", e);
            return false;
        }
    }
    
    /**
     * 仅更新脚本所属分组（拖拽分组使用）：不刷新 update_time，避免列表按更新时间重排
     */
    public boolean updateScriptGroupName(Long id, String groupName) {
        String sql = "UPDATE script_config SET group_name = ? WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, groupName);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新脚本分组失败", e);
            return false;
        }
    }
    
    /**
     * 删除指定 id 的脚本配置
     */
    public boolean deleteScript(Long id) {
        String sql = "DELETE FROM script_config WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 删除脚本失败", e);
            return false;
        }
    }
    
    /**
     * 仅更新程序所属分组（拖拽分组使用）：不刷新 update_time，避免列表按更新时间重排
     */
    public boolean updateProgramGroupName(Long id, String groupName) {
        String sql = "UPDATE program_config SET group_name = ? WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, groupName);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新程序分组失败", e);
            return false;
        }
    }
    
    // ────────── 程序容器配置 CRUD ──────────
    
    /**
     * 保存新的程序容器配置，成功后回填自增主键到 config.id
     */
    public boolean saveProgramConfig(ProgramConfig config) {
        String sql = "INSERT INTO program_config (name, group_name, program_path, program_type, arguments, jvm_args, env_vars, work_dir, jre_path, python_path, stop_command, last_pid, remark) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, config.getName());
            ps.setString(2, config.getGroupName());
            ps.setString(3, config.getProgramPath());
            ps.setString(4, config.getProgramType());
            ps.setString(5, config.getArguments());
            ps.setString(6, config.getJvmArgs());
            ps.setString(7, config.getEnvVars());
            ps.setString(8, config.getWorkDir());
            ps.setString(9, config.getJrePath());
            ps.setString(10, config.getPythonPath());
            ps.setString(11, config.getStopCommand());
            if (config.getLastPid() == null) {
                ps.setNull(12, java.sql.Types.INTEGER);
            } else {
                ps.setLong(12, config.getLastPid());
            }
            ps.setString(13, config.getRemark());
            boolean saved = ps.executeUpdate() > 0;
            if (saved) {
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    if (rs.next()) {
                        config.setId(rs.getLong(1));
                    }
                }
            }
            return saved;
        } catch (SQLException e) {
            logger.error("[SQLite] 保存程序配置失败", e);
            return false;
        }
    }
    
    /**
     * 加载所有程序容器配置
     */
    public List<ProgramConfig> loadProgramConfigs() {
        List<ProgramConfig> configs = new ArrayList<>();
        String sql = "SELECT * FROM program_config ORDER BY update_time DESC";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                configs.add(mapRowToProgramConfig(rs));
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载程序配置列表失败", e);
        }
        return configs;
    }
    
    /**
     * 按名称查找程序配置（忽略大小写）：名称全局唯一校验的唯一入口，修改场景需自行排除自身
     */
    public ProgramConfig loadProgramConfigByNameIgnoreCase(String name) {
        String sql = "SELECT * FROM program_config WHERE name = ? COLLATE NOCASE";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapRowToProgramConfig(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载程序配置失败", e);
        }
        return null;
    }
    
    /**
     * 更新已有的程序容器配置（以 id 为条件）
     */
    public boolean updateProgramConfig(ProgramConfig config) {
        String sql = "UPDATE program_config SET name = ?, group_name = ?, program_path = ?, program_type = ?, arguments = ?, jvm_args = ?, env_vars = ?, work_dir = ?, jre_path = ?, python_path = ?, stop_command = ?, remark = ?, update_time = CURRENT_TIMESTAMP WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, config.getName());
            ps.setString(2, config.getGroupName());
            ps.setString(3, config.getProgramPath());
            ps.setString(4, config.getProgramType());
            ps.setString(5, config.getArguments());
            ps.setString(6, config.getJvmArgs());
            ps.setString(7, config.getEnvVars());
            ps.setString(8, config.getWorkDir());
            ps.setString(9, config.getJrePath());
            ps.setString(10, config.getPythonPath());
            ps.setString(11, config.getStopCommand());
            ps.setString(12, config.getRemark());
            ps.setLong(13, config.getId());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新程序配置失败", e);
            return false;
        }
    }
    
    /**
     * 删除指定 id 的程序容器配置
     */
    public boolean deleteProgramConfig(Long id) {
        String sql = "DELETE FROM program_config WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 删除程序配置失败", e);
            return false;
        }
    }
    
    /**
     * 单独更新程序最近一次启动的进程号（不随表单保存覆盖）：启动成功后写入 pid，进程退出后置 null。
     * pid 传 null 时清空记录
     */
    public boolean updateProgramPid(long id, Long pid) {
        String sql = "UPDATE program_config SET last_pid = ? WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            if (pid == null) {
                ps.setNull(1, java.sql.Types.INTEGER);
            } else {
                ps.setLong(1, pid);
            }
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新程序进程号失败: id={}", id, e);
            return false;
        }
    }
    
    // ────────── GitLab 配置 CRUD ──────────
    
    /**
     * 保存 GitLab 登录配置（全局仅保留一条，存在则更新）
     */
    public boolean saveGitLabAuthConfig(GitLabAuthConfig config) {
        Long existingId = findGitLabConfigId();
        if (existingId == null) {
            String sql = "INSERT INTO gitlab_config (name, url, username, password, remark) VALUES (?, ?, ?, ?, ?)";
            try (Connection conn = getConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, config.getName());
                ps.setString(2, config.getUrl());
                ps.setString(3, config.getUsername());
                ps.setString(4, config.getPassword());
                ps.setString(5, config.getRemark());
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                logger.error("[SQLite] 保存 GitLab 配置失败", e);
                return false;
            }
        } else {
            String sql = "UPDATE gitlab_config SET name = ?, url = ?, username = ?, password = ?, remark = ?, update_time = CURRENT_TIMESTAMP WHERE id = ?";
            try (Connection conn = getConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, config.getName());
                ps.setString(2, config.getUrl());
                ps.setString(3, config.getUsername());
                ps.setString(4, config.getPassword());
                ps.setString(5, config.getRemark());
                ps.setLong(6, existingId);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                logger.error("[SQLite] 更新 GitLab 配置失败", e);
                return false;
            }
        }
    }
    
    /**
     * 加载已保存的 GitLab 登录配置
     */
    public GitLabAuthConfig loadGitLabAuthConfig() {
        String sql = "SELECT * FROM gitlab_config LIMIT 1";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) {
                return mapRowToGitLabAuthConfig(rs);
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载 GitLab 配置失败", e);
        }
        return null;
    }
    
    /**
     * 加载所有 GitLab 登录配置
     */
    public List<GitLabAuthConfig> loadAllGitLabAuthConfigs() {
        List<GitLabAuthConfig> configs = new ArrayList<>();
        String sql = "SELECT * FROM gitlab_config ORDER BY update_time DESC";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                configs.add(mapRowToGitLabAuthConfig(rs));
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载 GitLab 配置列表失败", e);
        }
        return configs;
    }
    
    /**
     * 根据 ID 加载 GitLab 登录配置
     */
    public GitLabAuthConfig loadGitLabAuthConfigById(Long id) {
        String sql = "SELECT * FROM gitlab_config WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapRowToGitLabAuthConfig(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 根据 ID 加载 GitLab 配置失败", e);
        }
        return null;
    }
    
    private GitLabAuthConfig mapRowToGitLabAuthConfig(ResultSet rs) throws SQLException {
        GitLabAuthConfig config = new GitLabAuthConfig();
        config.setId(rs.getLong("id"));
        config.setName(rs.getString("name"));
        config.setUrl(rs.getString("url"));
        config.setUsername(rs.getString("username"));
        config.setPassword(rs.getString("password"));
        config.setRemark(rs.getString("remark"));
        return config;
    }
    
    private Long findGitLabConfigId() {
        String sql = "SELECT id FROM gitlab_config LIMIT 1";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getLong("id");
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 查询 GitLab 配置 ID 失败", e);
        }
        return null;
    }
    
    // ────────── AI 问题环境 CRUD ──────────
    
    /**
     * 加载全部 AI 问题保存环境配置（保证全局选中环境有效）
     */
    public List<AiEnvConfig> loadAiEnvConfigs() {
        List<AiEnvConfig> configs = new ArrayList<>();
        String sql = "SELECT * FROM ai_env_config ORDER BY id ASC";
        try (Connection conn = getConnection()) {
            ensureSelectedAiEnv(conn);
            try (Statement stmt = conn.createStatement();
                    ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    configs.add(mapRowToAiEnvConfig(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载 AI 问题环境列表失败", e);
        }
        return configs;
    }
    
    /**
     * 切换全局选中的环境（其余环境取消选中）
     */
    public boolean updateSelectedAiEnv(Long id) {
        String sql = "UPDATE ai_env_config SET selected = CASE WHEN id = ? THEN 1 ELSE 0 END";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 切换全局选中环境失败", e);
            return false;
        }
    }
    
    /**
     * 新增 AI 问题保存环境配置（env_name 唯一）
     */
    public boolean saveAiEnvConfig(AiEnvConfig config) {
        String sql = "INSERT INTO ai_env_config (env_name, host, save_api, update_api, delete_api, list_api, train_api, stop_train_api, training_cast_time_api, update_user_api, answer_info_api, answer_list_api, answer_update_api, answer_delete_api, answer_source_info_api, user_list_api, project_list_api, ai_meta_config_api, headers, remark) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, config.getEnvName());
            ps.setString(2, config.getHost());
            ps.setString(3, valueOrDefault(config.getSaveApi(), AiEnvConfig.DEFAULT_SAVE_API));
            ps.setString(4, valueOrDefault(config.getUpdateApi(), AiEnvConfig.DEFAULT_UPDATE_API));
            ps.setString(5, valueOrDefault(config.getDeleteApi(), AiEnvConfig.DEFAULT_DELETE_API));
            ps.setString(6, valueOrDefault(config.getListApi(), AiEnvConfig.DEFAULT_LIST_API));
            ps.setString(7, valueOrDefault(config.getTrainApi(), AiEnvConfig.DEFAULT_TRAIN_API));
            ps.setString(8, valueOrDefault(config.getStopTrainApi(), AiEnvConfig.DEFAULT_STOP_TRAIN_API));
            ps.setString(9, valueOrDefault(config.getTrainingCastTimeApi(), AiEnvConfig.DEFAULT_TRAINING_CAST_TIME_API));
            ps.setString(10, valueOrDefault(config.getUpdateUserApi(), AiEnvConfig.DEFAULT_UPDATE_USER_API));
            ps.setString(11, valueOrDefault(config.getAnswerInfoApi(), AiEnvConfig.DEFAULT_ANSWER_INFO_API));
            ps.setString(12, valueOrDefault(config.getAnswerListApi(), AiEnvConfig.DEFAULT_ANSWER_LIST_API));
            ps.setString(13, valueOrDefault(config.getAnswerUpdateApi(), AiEnvConfig.DEFAULT_ANSWER_UPDATE_API));
            ps.setString(14, valueOrDefault(config.getAnswerDeleteApi(), AiEnvConfig.DEFAULT_ANSWER_DELETE_API));
            ps.setString(15, valueOrDefault(config.getAnswerSourceInfoApi(), AiEnvConfig.DEFAULT_ANSWER_SOURCE_INFO_API));
            ps.setString(16, valueOrDefault(config.getUserListApi(), AiEnvConfig.DEFAULT_USER_LIST_API));
            ps.setString(17, valueOrDefault(config.getProjectListApi(), AiEnvConfig.DEFAULT_PROJECT_LIST_API));
            ps.setString(18, valueOrDefault(config.getAiMetaConfigApi(), AiEnvConfig.DEFAULT_AI_META_CONFIG_API));
            ps.setString(19, config.getHeaders());
            ps.setString(20, config.getRemark());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 保存 AI 问题环境失败", e);
            return false;
        }
    }
    
    /**
     * 更新 AI 问题保存环境配置
     */
    public boolean updateAiEnvConfig(AiEnvConfig config) {
        String sql =
                "UPDATE ai_env_config SET env_name = ?, host = ?, save_api = ?, update_api = ?, delete_api = ?, list_api = ?, train_api = ?, stop_train_api = ?, training_cast_time_api = ?, update_user_api = ?, "
                        + "answer_info_api = ?, answer_list_api = ?, answer_update_api = ?, answer_delete_api = ?, answer_source_info_api = ?, user_list_api = ?, project_list_api = ?, ai_meta_config_api = ?, headers = ?, remark = ?, update_time = CURRENT_TIMESTAMP WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, config.getEnvName());
            ps.setString(2, config.getHost());
            ps.setString(3, valueOrDefault(config.getSaveApi(), AiEnvConfig.DEFAULT_SAVE_API));
            ps.setString(4, valueOrDefault(config.getUpdateApi(), AiEnvConfig.DEFAULT_UPDATE_API));
            ps.setString(5, valueOrDefault(config.getDeleteApi(), AiEnvConfig.DEFAULT_DELETE_API));
            ps.setString(6, valueOrDefault(config.getListApi(), AiEnvConfig.DEFAULT_LIST_API));
            ps.setString(7, valueOrDefault(config.getTrainApi(), AiEnvConfig.DEFAULT_TRAIN_API));
            ps.setString(8, valueOrDefault(config.getStopTrainApi(), AiEnvConfig.DEFAULT_STOP_TRAIN_API));
            ps.setString(9, valueOrDefault(config.getTrainingCastTimeApi(), AiEnvConfig.DEFAULT_TRAINING_CAST_TIME_API));
            ps.setString(10, valueOrDefault(config.getUpdateUserApi(), AiEnvConfig.DEFAULT_UPDATE_USER_API));
            ps.setString(11, valueOrDefault(config.getAnswerInfoApi(), AiEnvConfig.DEFAULT_ANSWER_INFO_API));
            ps.setString(12, valueOrDefault(config.getAnswerListApi(), AiEnvConfig.DEFAULT_ANSWER_LIST_API));
            ps.setString(13, valueOrDefault(config.getAnswerUpdateApi(), AiEnvConfig.DEFAULT_ANSWER_UPDATE_API));
            ps.setString(14, valueOrDefault(config.getAnswerDeleteApi(), AiEnvConfig.DEFAULT_ANSWER_DELETE_API));
            ps.setString(15, valueOrDefault(config.getAnswerSourceInfoApi(), AiEnvConfig.DEFAULT_ANSWER_SOURCE_INFO_API));
            ps.setString(16, valueOrDefault(config.getUserListApi(), AiEnvConfig.DEFAULT_USER_LIST_API));
            ps.setString(17, valueOrDefault(config.getProjectListApi(), AiEnvConfig.DEFAULT_PROJECT_LIST_API));
            ps.setString(18, valueOrDefault(config.getAiMetaConfigApi(), AiEnvConfig.DEFAULT_AI_META_CONFIG_API));
            ps.setString(19, config.getHeaders());
            ps.setString(20, config.getRemark());
            ps.setLong(21, config.getId());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新 AI 问题环境失败", e);
            return false;
        }
    }
    
    /**
     * 删除 AI 问题保存环境配置
     */
    public boolean deleteAiEnvConfig(Long id) {
        String sql = "DELETE FROM ai_env_config WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 删除 AI 问题环境失败", e);
            return false;
        }
    }
    
    // ────────── Kafka 连接 / Topic CRUD ──────────
    
    /**
     * 加载全部 Kafka 连接配置
     */
    public List<KafkaConnection> loadKafkaConnections() {
        List<KafkaConnection> configs = new ArrayList<>();
        String sql = "SELECT * FROM kafka_connection_config ORDER BY id ASC";
        try (Connection conn = getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                configs.add(mapRowToKafkaConnection(rs));
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载 Kafka 连接列表失败", e);
        }
        return configs;
    }
    
    /**
     * 新增 Kafka 连接配置（name 唯一），返回生成的自增 ID（失败返回 -1）
     */
    public long saveKafkaConnection(KafkaConnection config) {
        String sql = "INSERT INTO kafka_connection_config (name, bootstrap_servers, extra_config, remark) VALUES (?, ?, ?, ?)";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, config.getName());
            ps.setString(2, config.getBootstrapServers());
            ps.setString(3, config.getExtraConfig());
            ps.setString(4, config.getRemark());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 保存 Kafka 连接失败", e);
        }
        return -1;
    }
    
    /**
     * 更新 Kafka 连接配置
     */
    public boolean updateKafkaConnection(KafkaConnection config) {
        String sql = "UPDATE kafka_connection_config SET name = ?, bootstrap_servers = ?, extra_config = ?, remark = ?, update_time = CURRENT_TIMESTAMP WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, config.getName());
            ps.setString(2, config.getBootstrapServers());
            ps.setString(3, config.getExtraConfig());
            ps.setString(4, config.getRemark());
            ps.setLong(5, config.getId());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 更新 Kafka 连接失败", e);
            return false;
        }
    }
    
    /**
     * 删除 Kafka 连接配置（同时删除该连接下的全部 Topic）
     */
    public boolean deleteKafkaConnection(Long id) {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement delTopics = conn.prepareStatement("DELETE FROM kafka_topic_config WHERE connection_id = ?");
                    PreparedStatement delConn = conn.prepareStatement("DELETE FROM kafka_connection_config WHERE id = ?")) {
                delTopics.setLong(1, id);
                delTopics.executeUpdate();
                delConn.setLong(1, id);
                int rows = delConn.executeUpdate();
                conn.commit();
                return rows > 0;
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 删除 Kafka 连接失败", e);
            return false;
        }
    }
    
    /**
     * 加载指定连接下的全部 Topic
     */
    public List<KafkaTopic> loadKafkaTopics(Long connectionId) {
        List<KafkaTopic> topics = new ArrayList<>();
        String sql = "SELECT * FROM kafka_topic_config WHERE connection_id = ? ORDER BY topic_name ASC";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, connectionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    topics.add(mapRowToKafkaTopic(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 加载 Kafka Topic 列表失败", e);
        }
        return topics;
    }
    
    /**
     * 新增 Kafka Topic（同连接下 topic_name 唯一，重复插入静默忽略）
     */
    public boolean saveKafkaTopic(Long connectionId, String topicName, String remark) {
        String sql = "INSERT OR IGNORE INTO kafka_topic_config (connection_id, topic_name, remark) VALUES (?, ?, ?)";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, connectionId);
            ps.setString(2, topicName);
            ps.setString(3, remark);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 保存 Kafka Topic 失败", e);
            return false;
        }
    }
    
    /**
     * 删除 Kafka Topic
     */
    public boolean deleteKafkaTopic(Long id) {
        String sql = "DELETE FROM kafka_topic_config WHERE id = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("[SQLite] 删除 Kafka Topic 失败", e);
            return false;
        }
    }
    
    /**
     * 按 Topic 名称查找记录 ID（同连接下唯一，找不到返回 null）
     */
    public Long findKafkaTopicId(Long connectionId, String topicName) {
        String sql = "SELECT id FROM kafka_topic_config WHERE connection_id = ? AND topic_name = ?";
        try (Connection conn = getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, connectionId);
            ps.setString(2, topicName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        } catch (SQLException e) {
            logger.error("[SQLite] 查询 Kafka Topic ID 失败", e);
        }
        return null;
    }
    
    // ────────── 本地库锁冲突重试（源数据筛选读写使用） ──────────
    
    /**
     * 是否为可重试的 SQLite 锁冲突：BUSY / LOCKED 系列错误码；驱动未给出错误码时按消息兼容判断
     */
    private static boolean isSqliteBusyError(SQLException e) {
        if (e instanceof SQLiteException sqliteError) {
            String code = sqliteError.getResultCode().name();
            return code.startsWith("SQLITE_BUSY") || code.startsWith("SQLITE_LOCKED");
        }
        String message = e.getMessage();
        return message != null
                && (message.contains("SQLITE_BUSY") || message.contains("SQLITE_LOCKED") || message.contains("database is locked"));
    }
    
    /**
     * 锁冲突重试前的短暂退避，返回 false 表示线程被中断、不再重试
     */
    private static boolean sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(LOCAL_DB_RETRY_BACKOFF_MS * attempt);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("[SQLite] 同步配置重试等待被中断，停止重试");
            return false;
        }
    }
    
    /**
     * 作用域字段归一化：null / 空白统一为空串，保证 MySQL（无 schema）与界面未选中的键一致
     */
    private static String normalizeScopeValue(String value) {
        return value == null ? "" : value.trim();
    }
    
    // ────────── 同步源数据筛选 CRUD ──────────
    
    /**
     * 加载指定作用域（源数据源 / 库 / schema）下全部表的筛选条件，键为表名。
     * 优先解析 filter_json；上一版只写了手写条件的旧行包装为一条原始条件，保证升级后不丢配置。
     * 遇到锁冲突时先按 busy_timeout 等待，超时后再短退避重试。
     * 读取失败返回 null（而非空 Map），调用方应阻止本次同步，避免把“读取失败”当成“无筛选”而同步全量数据
     */
    public Map<String, List<FilterCondition>> loadTableFilters(String sourceName, String sourceDb, String sourceSchema) {
        if (sourceName == null) {
            logger.warn("[SQLite] 加载源数据筛选缺少作用域数据源");
            return null;
        }
        String sql = "SELECT source_table, filter_sql, filter_json FROM sync_table_filter"
                + " WHERE source_name = ? AND source_db = ? AND source_schema = ? ORDER BY source_table ASC";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                Map<String, List<FilterCondition>> filters = new LinkedHashMap<>();
                ps.setString(1, sourceName);
                ps.setString(2, normalizeScopeValue(sourceDb));
                ps.setString(3, normalizeScopeValue(sourceSchema));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String table = rs.getString("source_table");
                        List<FilterCondition> conditions = SourceFilterUtil.fromJson(rs.getString("filter_json"));
                        if (conditions == null) {
                            logger.warn("[SQLite] 表 {} 的筛选条件 JSON 解析失败，尝试使用旧的手写条件", table);
                        }
                        if (conditions == null || conditions.isEmpty()) {
                            String legacySql = rs.getString("filter_sql");
                            if (legacySql != null && !legacySql.isBlank()) {
                                conditions = new ArrayList<>();
                                conditions.add(FilterCondition.rawOf(legacySql));
                            }
                        }
                        if (conditions != null && !conditions.isEmpty()) {
                            filters.put(table, conditions);
                        }
                    }
                }
                return filters;
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 加载源数据筛选遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 加载源数据筛选失败", e);
                return null;
            }
        }
        return null;
    }
    
    /**
     * 读取单张表已保存的筛选条件（配置下拉里选中的那一份）：无配置返回空列表，读取失败返回 null。
     * 与全量加载一致，优先解析 filter_json，旧的手写条件包装为一条原始条件
     */
    public List<FilterCondition> loadTableFilter(String sourceName, String sourceDb, String sourceSchema, String table) {
        if (sourceName == null || table == null) {
            return new ArrayList<>();
        }
        String sql = "SELECT filter_sql, filter_json FROM sync_table_filter WHERE source_name = ? AND source_db = ?"
                + " AND source_schema = ? AND source_table = ?";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sourceName);
                ps.setString(2, normalizeScopeValue(sourceDb));
                ps.setString(3, normalizeScopeValue(sourceSchema));
                ps.setString(4, table);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new ArrayList<>();
                    }
                    List<FilterCondition> conditions = SourceFilterUtil.fromJson(rs.getString("filter_json"));
                    if (conditions == null || conditions.isEmpty()) {
                        String legacySql = rs.getString("filter_sql");
                        if (legacySql != null && !legacySql.isBlank()) {
                            conditions = new ArrayList<>();
                            conditions.add(FilterCondition.rawOf(legacySql));
                        }
                    }
                    return conditions == null ? new ArrayList<>() : conditions;
                }
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 读取单表筛选遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 读取单表筛选失败: {}", table, e);
                return null;
            }
        }
        return null;
    }
    
    /**
     * 覆盖保存指定作用域下的表筛选条件（表名 → 可视化条件）：先清空该作用域旧记录再写入，同一事务内完成。
     * 条件序列化为 JSON 存入 filter_json；filter_sql 仅为兼容旧表结构保留，新写入置空
     */
    public boolean saveTableFilters(String sourceName, String sourceDb, String sourceSchema, Map<String, List<FilterCondition>> filters) {
        if (sourceName == null) {
            logger.warn("[SQLite] 保存源数据筛选缺少作用域数据源");
            return false;
        }
        String deleteSql = "DELETE FROM sync_table_filter WHERE source_name = ? AND source_db = ? AND source_schema = ?";
        String insertSql = "INSERT INTO sync_table_filter (source_name, source_db, source_schema, source_table, filter_sql, filter_json)"
                + " VALUES (?, ?, ?, ?, '', ?)";
        String db = normalizeScopeValue(sourceDb);
        String schema = normalizeScopeValue(sourceSchema);
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection()) {
                conn.setAutoCommit(false);
                try (PreparedStatement del = conn.prepareStatement(deleteSql)) {
                    del.setString(1, sourceName);
                    del.setString(2, db);
                    del.setString(3, schema);
                    del.executeUpdate();
                    if (filters != null && !filters.isEmpty()) {
                        try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                            for (Map.Entry<String, List<FilterCondition>> entry : filters.entrySet()) {
                                // 空条件不落库：无条件的表本来就不该占据一行
                                if (entry.getValue() == null || entry.getValue().isEmpty()) {
                                    continue;
                                }
                                ins.setString(1, sourceName);
                                ins.setString(2, db);
                                ins.setString(3, schema);
                                ins.setString(4, entry.getKey());
                                ins.setString(5, SourceFilterUtil.toJson(entry.getValue()));
                                ins.addBatch();
                            }
                            ins.executeBatch();
                        }
                    }
                    conn.commit();
                    return true;
                } catch (SQLException e) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackError) {
                        logger.warn("[SQLite] 源数据筛选事务回滚失败", rollbackError);
                    }
                    throw e;
                }
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 保存源数据筛选遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 保存源数据筛选失败", e);
                return false;
            }
        }
        return false;
    }
    
    /**
     * 读取指定作用域下每张表已保存配置的名称（表名 → 配置名）；名称为空的历史数据回落为表名。
     * 配置名只影响界面显示，读取失败返回已读到的部分（不阻断同步）
     */
    public Map<String, String> loadTableFilterNames(String sourceName, String sourceDb, String sourceSchema) {
        Map<String, String> names = new LinkedHashMap<>();
        if (sourceName == null) {
            return names;
        }
        String sql = "SELECT source_table, config_name FROM sync_table_filter"
                + " WHERE source_name = ? AND source_db = ? AND source_schema = ? ORDER BY source_table ASC";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sourceName);
                ps.setString(2, normalizeScopeValue(sourceDb));
                ps.setString(3, normalizeScopeValue(sourceSchema));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String table = rs.getString("source_table");
                        String name = rs.getString("config_name");
                        names.put(table, name == null || name.isBlank() ? table : name.trim());
                    }
                }
                return names;
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 读取筛选配置名遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 读取筛选配置名失败", e);
                return names;
            }
        }
        return names;
    }
    
    /**
     * 保存单张表的筛选配置（覆盖该表旧配置）：同一事务内删除该表旧行再写入。
     * 配置名留空时默认用表名；条件为空等同于删除该表配置
     */
    public boolean saveTableFilter(String sourceName, String sourceDb, String sourceSchema, String table, String configName,
            List<FilterCondition> conditions) {
        if (sourceName == null || table == null) {
            logger.warn("[SQLite] 保存源数据筛选缺少作用域数据源或表名");
            return false;
        }
        if (conditions == null || conditions.isEmpty()) {
            return deleteTableFilter(sourceName, sourceDb, sourceSchema, table);
        }
        String name = configName == null ? "" : configName.trim();
        if (name.isEmpty()) {
            name = table;
        }
        String deleteSql = "DELETE FROM sync_table_filter WHERE source_name = ? AND source_db = ? AND source_schema = ?"
                + " AND source_table = ?";
        String insertSql = "INSERT INTO sync_table_filter (source_name, source_db, source_schema, source_table, filter_sql, filter_json,"
                + " config_name, update_time) VALUES (?, ?, ?, ?, '', ?, ?, CURRENT_TIMESTAMP)";
        String db = normalizeScopeValue(sourceDb);
        String schema = normalizeScopeValue(sourceSchema);
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection()) {
                conn.setAutoCommit(false);
                try (PreparedStatement del = conn.prepareStatement(deleteSql)) {
                    del.setString(1, sourceName);
                    del.setString(2, db);
                    del.setString(3, schema);
                    del.setString(4, table);
                    del.executeUpdate();
                    try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                        ins.setString(1, sourceName);
                        ins.setString(2, db);
                        ins.setString(3, schema);
                        ins.setString(4, table);
                        ins.setString(5, SourceFilterUtil.toJson(conditions));
                        ins.setString(6, name);
                        ins.executeUpdate();
                    }
                    conn.commit();
                    return true;
                } catch (SQLException e) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackError) {
                        logger.warn("[SQLite] 源数据筛选事务回滚失败", rollbackError);
                    }
                    throw e;
                }
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 保存单表筛选遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 保存单表筛选失败: {}", table, e);
                return false;
            }
        }
        return false;
    }
    
    /**
     * 删除单张表的筛选配置（没有该表配置时视为成功）
     */
    public boolean deleteTableFilter(String sourceName, String sourceDb, String sourceSchema, String table) {
        if (sourceName == null || table == null) {
            return false;
        }
        String sql = "DELETE FROM sync_table_filter WHERE source_name = ? AND source_db = ? AND source_schema = ?"
                + " AND source_table = ?";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sourceName);
                ps.setString(2, normalizeScopeValue(sourceDb));
                ps.setString(3, normalizeScopeValue(sourceSchema));
                ps.setString(4, table);
                ps.executeUpdate();
                return true;
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 删除筛选配置遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 删除筛选配置失败: {}", table, e);
                return false;
            }
        }
        return false;
    }
    
    // ────────── 同步模板 ──────────
    
    /** 模板表名 / 筛选条件 JSON 的序列化器 */
    private static final ObjectMapper TEMPLATE_MAPPER = new ObjectMapper();
    
    /**
     * 读取全部已保存的同步模板（名称 → 模板，按更新时间倒序）；读取失败返回已读到的部分，不阻断同步
     */
    public Map<String, SyncTemplate> loadSyncTemplates() {
        Map<String, SyncTemplate> templates = new LinkedHashMap<>();
        String sql = "SELECT template_name, remark, source_name, source_db, source_schema, target_name, target_db, target_schema,"
                + " tables_json, truncate_flag, ignore_auto_flag, filter_flag, filter_json FROM sync_template"
                + " ORDER BY update_time DESC, template_name ASC";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection();
                    PreparedStatement ps = conn.prepareStatement(sql);
                    ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString("template_name");
                    if (name == null || name.isBlank()) {
                        continue;
                    }
                    SyncTemplate template = new SyncTemplate(name.trim(), rs.getString("remark"), rs.getString("source_name"),
                            rs.getString("source_db"), rs.getString("source_schema"), rs.getString("target_name"), rs.getString("target_db"),
                            rs.getString("target_schema"), parseTemplateTables(rs.getString("tables_json")),
                            rs.getInt("truncate_flag") != 0, rs.getInt("ignore_auto_flag") != 0, rs.getInt("filter_flag") != 0,
                            SourceFilterUtil.fromJsonMap(rs.getString("filter_json")));
                    templates.put(template.getName(), template);
                }
                return templates;
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 读取同步模板遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 读取同步模板失败", e);
                return templates;
            }
        }
        return templates;
    }
    
    /**
     * 保存（覆盖）一份同步模板：同一事务内先删同名旧行再写入；名称 / 源数据源 / 目标数据源缺失时不保存
     */
    public boolean saveSyncTemplate(SyncTemplate template) {
        if (template == null) {
            logger.warn("[SQLite] 保存同步模板缺少模板内容");
            return false;
        }
        String name = template.getName() == null ? "" : template.getName().trim();
        if (name.isEmpty()) {
            logger.warn("[SQLite] 保存同步模板缺少模板名称");
            return false;
        }
        String sourceName = normalizeScopeValue(template.getSourceName());
        String targetName = normalizeScopeValue(template.getTargetName());
        if (sourceName.isEmpty() || targetName.isEmpty()) {
            logger.warn("[SQLite] 保存同步模板缺少源数据源或目标数据源: {}", name);
            return false;
        }
        String deleteSql = "DELETE FROM sync_template WHERE template_name = ?";
        String insertSql = "INSERT INTO sync_template (template_name, remark, source_name, source_db, source_schema, target_name,"
                + " target_db, target_schema, tables_json, truncate_flag, ignore_auto_flag, filter_flag, filter_json, update_time)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection()) {
                conn.setAutoCommit(false);
                try (PreparedStatement del = conn.prepareStatement(deleteSql)) {
                    del.setString(1, name);
                    del.executeUpdate();
                    try (PreparedStatement ins = conn.prepareStatement(insertSql)) {
                        ins.setString(1, name);
                        ins.setString(2, normalizeScopeValue(template.getRemark()));
                        ins.setString(3, sourceName);
                        ins.setString(4, normalizeScopeValue(template.getSourceDb()));
                        ins.setString(5, normalizeScopeValue(template.getSourceSchema()));
                        ins.setString(6, targetName);
                        ins.setString(7, normalizeScopeValue(template.getTargetDb()));
                        ins.setString(8, normalizeScopeValue(template.getTargetSchema()));
                        ins.setString(9, writeTemplateTables(template.getTables()));
                        ins.setInt(10, template.isTruncateBeforeSync() ? 1 : 0);
                        ins.setInt(11, template.isIgnoreAutoIncrement() ? 1 : 0);
                        ins.setInt(12, template.isFilterEnabled() ? 1 : 0);
                        ins.setString(13, SourceFilterUtil.toJsonMap(template.getFilters()));
                        ins.executeUpdate();
                    }
                    conn.commit();
                    return true;
                } catch (SQLException e) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackError) {
                        logger.warn("[SQLite] 同步模板事务回滚失败", rollbackError);
                    }
                    throw e;
                }
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 保存同步模板遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 保存同步模板失败: {}", name, e);
                return false;
            }
        }
        return false;
    }
    
    /**
     * 删除一份同步模板（没有该模板时视为成功）
     */
    public boolean deleteSyncTemplate(String templateName) {
        if (templateName == null || templateName.isBlank()) {
            return false;
        }
        String sql = "DELETE FROM sync_template WHERE template_name = ?";
        for (int attempt = 1; attempt <= LOCAL_DB_MAX_ATTEMPTS; attempt++) {
            try (Connection conn = getBusyTimeoutConnection();
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, templateName.trim());
                ps.executeUpdate();
                return true;
            } catch (SQLException e) {
                if (attempt < LOCAL_DB_MAX_ATTEMPTS && isSqliteBusyError(e) && sleepBeforeRetry(attempt)) {
                    logger.warn("[SQLite] 删除同步模板遇到锁冲突，第 {}/{} 次重试", attempt, LOCAL_DB_MAX_ATTEMPTS);
                    continue;
                }
                logger.error("[SQLite] 删除同步模板失败: {}", templateName, e);
                return false;
            }
        }
        return false;
    }
    
    /**
     * 序列化模板表清单；失败时退化为空数组
     */
    private static String writeTemplateTables(List<String> tables) {
        try {
            return TEMPLATE_MAPPER.writeValueAsString(tables == null ? List.of() : tables);
        } catch (Exception e) {
            return "[]";
        }
    }
    
    /**
     * 反序列化模板表清单；空值或损坏时返回空列表
     */
    private static List<String> parseTemplateTables(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> tables = TEMPLATE_MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
            return tables == null ? new ArrayList<>() : tables;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
    
    // ────────── 私有方法 ──────────
    
    private Connection getConnection() throws SQLException {
        return DriverManager.getConnection(DB_URL);
    }
    
    /**
     * 同步配置（源数据筛选）专用连接：连接级 busy_timeout，让并发读写先等待锁而不是立即抛 SQLITE_BUSY
     */
    private Connection getBusyTimeoutConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(DB_URL);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout = " + LOCAL_DB_BUSY_TIMEOUT_MS);
        } catch (SQLException e) {
            conn.close();
            throw e;
        }
        return conn;
    }
    
    /**
     * 兼容旧库：sync_table_filter 缺少 filter_json / config_name 列时补齐（上一版只存手写 SQL，也没有配置名）
     */
    private void ensureSyncTableFilterColumns(Statement stmt) throws SQLException {
        addColumnIfAbsent(stmt, "sync_table_filter", "filter_json", "TEXT NOT NULL DEFAULT ''");
        addColumnIfAbsent(stmt, "sync_table_filter", "config_name", "VARCHAR(128) NOT NULL DEFAULT ''");
    }
    
    /**
     * 兼容旧库：sync_template 缺少备注列时补齐（旧库模板备注默认为空串）
     */
    private void ensureSyncTemplateColumns(Statement stmt) throws SQLException {
        addColumnIfAbsent(stmt, "sync_template", "remark", "VARCHAR(256) NOT NULL DEFAULT ''");
    }
    
    /**
     * 兼容旧库：ai_env_config 缺少接口路径 / 请求头列时自动补齐（SQLite ALTER TABLE ADD COLUMN）
     */
    private void ensureAiEnvConfigColumns(Statement stmt) throws SQLException {
        addColumnIfAbsent(stmt, "ai_env_config", "save_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_SAVE_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "update_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_UPDATE_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "delete_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_DELETE_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "list_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_LIST_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "train_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_TRAIN_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "stop_train_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_STOP_TRAIN_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "training_cast_time_api",
                "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_TRAINING_CAST_TIME_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "update_user_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_UPDATE_USER_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "answer_info_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_ANSWER_INFO_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "answer_list_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_ANSWER_LIST_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "answer_update_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_ANSWER_UPDATE_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "answer_delete_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_ANSWER_DELETE_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "answer_source_info_api",
                "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_ANSWER_SOURCE_INFO_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "user_list_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_USER_LIST_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "project_list_api", "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_PROJECT_LIST_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "ai_meta_config_api",
                "VARCHAR(256) DEFAULT '" + AiEnvConfig.DEFAULT_AI_META_CONFIG_API + "'");
        addColumnIfAbsent(stmt, "ai_env_config", "headers", "TEXT DEFAULT NULL");
        addColumnIfAbsent(stmt, "ai_env_config", "selected", "INTEGER DEFAULT 0");
    }
    
    /**
     * 兼容旧库：script_config 缺少 group_name / script_type 列时自动补齐（SQLite ALTER TABLE ADD COLUMN）
     */
    private void ensureScriptConfigColumns(Statement stmt) throws SQLException {
        addColumnIfAbsent(stmt, "script_config", "group_name", "VARCHAR(64) DEFAULT NULL");
        addColumnIfAbsent(stmt, "script_config", "script_type", "VARCHAR(16) NOT NULL DEFAULT 'sql'");
    }
    
    /**
     * 兼容旧库：program_config 缺少 group_name / jre_path / python_path / last_pid / jvm_args / env_vars 列时自动补齐（SQLite ALTER TABLE ADD COLUMN）。
     * output_charset 列已废弃（输出编码改为始终自动探测），老库残留列无害，不再读写
     */
    private void ensureProgramConfigColumns(Statement stmt) throws SQLException {
        addColumnIfAbsent(stmt, "program_config", "group_name", "VARCHAR(64) DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "program_type", "VARCHAR(16) DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "jre_path", "VARCHAR(512) DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "python_path", "VARCHAR(512) DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "stop_command", "VARCHAR(512) DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "last_pid", "INTEGER DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "jvm_args", "TEXT DEFAULT NULL");
        addColumnIfAbsent(stmt, "program_config", "env_vars", "TEXT DEFAULT NULL");
    }
    
    /**
     * 程序名称全局唯一（忽略大小写）：库级唯一索引兜底，避免绕过界面校验写入仅大小写不同的名称。
     * 历史数据已存在仅大小写不同的重复名称时创建失败，仅记录告警，仍由界面层校验
     */
    private void ensureProgramNameUniqueIndex(Statement stmt) {
        try {
            stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_program_config_name_nocase ON program_config (name COLLATE NOCASE)");
        } catch (SQLException e) {
            logger.warn("[SQLite] 程序名称忽略大小写唯一索引创建失败（可能存在历史重复名称），改为仅界面校验", e);
        }
    }
    
    /**
     * 列不存在时执行 ALTER TABLE ADD COLUMN
     */
    private void addColumnIfAbsent(Statement stmt, String table, String column, String definition) throws SQLException {
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        stmt.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        logger.info("[SQLite] 表 {} 自动补充列 {} {}", table, column, definition);
    }
    
    /**
     * 环境表为空时播种默认环境，保证问题录入始终有可选保存环境
     */
    private void seedDefaultAiEnv(Statement stmt) throws SQLException {
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM ai_env_config")) {
            if (rs.next() && rs.getInt(1) == 0) {
                stmt.executeUpdate("INSERT INTO ai_env_config (env_name, host, remark, selected) "
                        + "VALUES ('默认环境', 'http://localhost', '系统自动创建', 1)");
            }
        }
    }
    
    
    /**
     * 保证全局选中环境有效：无选中环境时自动选中第一个（旧库迁移 / 选中环境被删除后兜底）
     */
    private void ensureSelectedAiEnv(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM ai_env_config WHERE selected = 1")) {
                if (rs.next() && rs.getInt(1) == 0) {
                    stmt.executeUpdate(
                            "UPDATE ai_env_config SET selected = 1 " + "WHERE id = (SELECT id FROM ai_env_config ORDER BY id ASC LIMIT 1)");
                }
            }
        }
    }
    
    /**
     * 为 app_config 写入系统默认配置（仅当对应 key 尚不存在时插入，不会覆盖用户已设置的值）。 key 需与 {@link com.omnikit.core.UpdateService#CONFIG_KEY_GITHUB_TOKEN} 保持一致。
     */
    private void seedDefaultAppConfig(Statement stmt) throws SQLException {
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM app_config WHERE key = 'update.github.token'")) {
            if (rs.next() && rs.getInt(1) == 0) {
                String value = GITHUB_PAT_PREFIX + "11ADBRNVI0LQE0DTmVUrRT_vSUEgbmCV7FtoivZcp5Qn0ROV2FQiHgrlsHL78snleUX6C5PYLC67TxMBFg";
                String sql = "INSERT INTO app_config (key, value) VALUES ('update.github.token', '%s')".formatted(value);
                stmt.executeUpdate(sql);
            }
        }
    }
    
    /**
     * 空值兜底：为空时返回默认值
     */
    private static String valueOrDefault(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }
    
    /**
     * 将 ResultSet 当前行映射为 DataSource 实体
     */
    private DataSource mapRowToDataSource(ResultSet rs) throws SQLException {
        DataSource ds = new DataSource();
        ds.setId(rs.getLong("id"));
        ds.setSourceName(rs.getString("source_name"));
        ds.setDbTypeEnum(DbType.fromString(rs.getString("db_type")));
        ds.setHost(rs.getString("host"));
        ds.setPort(rs.getString("port"));
        ds.setDbName(rs.getString("db_name"));
        ds.setSchema(rs.getString("schema_name"));
        ds.setUsername(rs.getString("username"));
        ds.setPassword(rs.getString("password"));
        
        Timestamp ct = rs.getTimestamp("create_time");
        if (ct != null) {
            ds.setCreateTime(ct.toLocalDateTime());
        }
        
        Timestamp ut = rs.getTimestamp("update_time");
        if (ut != null) {
            ds.setUpdateTime(ut.toLocalDateTime());
        }
        
        return ds;
    }
    
    /**
     * 将 ResultSet 当前行映射为 Script 实体
     */
    private Script mapRowToScript(ResultSet rs) throws SQLException {
        Script script = new Script();
        script.setId(rs.getLong("id"));
        script.setScriptName(rs.getString("script_name"));
        script.setGroupName(rs.getString("group_name"));
        script.setScriptType(valueOrDefault(rs.getString("script_type"), Script.TYPE_SQL));
        script.setDbType(DbType.fromString(rs.getString("db_type")));
        script.setContent(rs.getString("content"));
        script.setRemark(rs.getString("remark"));
        long gitLabConfigId = rs.getLong("git_lab_config_id");
        if (!rs.wasNull()) {
            script.setGitLabConfigId(gitLabConfigId);
        }
        script.setProjectOrId(rs.getString("project_or_id"));
        script.setBranch(rs.getString("branch"));
        script.setFilePath(rs.getString("file_path"));
        
        Timestamp ct = rs.getTimestamp("create_time");
        if (ct != null) {
            script.setCreateTime(ct.toLocalDateTime());
        }
        
        Timestamp ut = rs.getTimestamp("update_time");
        if (ut != null) {
            script.setUpdateTime(ut.toLocalDateTime());
        }
        
        return script;
    }
    
    /**
     * 将 ResultSet 当前行映射为 ProgramConfig 实体
     */
    private ProgramConfig mapRowToProgramConfig(ResultSet rs) throws SQLException {
        ProgramConfig config = new ProgramConfig();
        config.setId(rs.getLong("id"));
        config.setName(rs.getString("name"));
        config.setGroupName(rs.getString("group_name"));
        config.setProgramPath(rs.getString("program_path"));
        config.setProgramType(rs.getString("program_type"));
        config.setArguments(rs.getString("arguments"));
        config.setJvmArgs(rs.getString("jvm_args"));
        config.setEnvVars(rs.getString("env_vars"));
        config.setWorkDir(rs.getString("work_dir"));
        config.setJrePath(rs.getString("jre_path"));
        config.setPythonPath(rs.getString("python_path"));
        config.setStopCommand(rs.getString("stop_command"));
        long lastPid = rs.getLong("last_pid");
        if (!rs.wasNull()) {
            config.setLastPid(lastPid);
        }
        config.setRemark(rs.getString("remark"));
        
        Timestamp ct = rs.getTimestamp("create_time");
        if (ct != null) {
            config.setCreateTime(ct.toLocalDateTime());
        }
        
        Timestamp ut = rs.getTimestamp("update_time");
        if (ut != null) {
            config.setUpdateTime(ut.toLocalDateTime());
        }
        
        return config;
    }
    
    /**
     * 将 ResultSet 当前行映射为 AiEnvConfig 实体
     */
    private KafkaConnection mapRowToKafkaConnection(ResultSet rs) throws SQLException {
        KafkaConnection config = new KafkaConnection();
        config.setId(rs.getLong("id"));
        config.setName(rs.getString("name"));
        config.setBootstrapServers(rs.getString("bootstrap_servers"));
        config.setExtraConfig(rs.getString("extra_config"));
        config.setRemark(rs.getString("remark"));
        
        Timestamp ct = rs.getTimestamp("create_time");
        if (ct != null) {
            config.setCreateTime(ct.toLocalDateTime());
        }
        
        Timestamp ut = rs.getTimestamp("update_time");
        if (ut != null) {
            config.setUpdateTime(ut.toLocalDateTime());
        }
        return config;
    }
    
    private KafkaTopic mapRowToKafkaTopic(ResultSet rs) throws SQLException {
        KafkaTopic topic = new KafkaTopic();
        topic.setId(rs.getLong("id"));
        topic.setConnectionId(rs.getLong("connection_id"));
        topic.setTopicName(rs.getString("topic_name"));
        topic.setRemark(rs.getString("remark"));
        
        Timestamp ct = rs.getTimestamp("create_time");
        if (ct != null) {
            topic.setCreateTime(ct.toLocalDateTime());
        }
        return topic;
    }
    
    private AiEnvConfig mapRowToAiEnvConfig(ResultSet rs) throws SQLException {
        AiEnvConfig config = new AiEnvConfig();
        config.setId(rs.getLong("id"));
        config.setEnvName(rs.getString("env_name"));
        config.setHost(rs.getString("host"));
        config.setSaveApi(valueOrDefault(rs.getString("save_api"), AiEnvConfig.DEFAULT_SAVE_API));
        config.setUpdateApi(valueOrDefault(rs.getString("update_api"), AiEnvConfig.DEFAULT_UPDATE_API));
        config.setDeleteApi(valueOrDefault(rs.getString("delete_api"), AiEnvConfig.DEFAULT_DELETE_API));
        config.setListApi(valueOrDefault(rs.getString("list_api"), AiEnvConfig.DEFAULT_LIST_API));
        config.setTrainApi(valueOrDefault(rs.getString("train_api"), AiEnvConfig.DEFAULT_TRAIN_API));
        config.setStopTrainApi(valueOrDefault(rs.getString("stop_train_api"), AiEnvConfig.DEFAULT_STOP_TRAIN_API));
        config.setTrainingCastTimeApi(valueOrDefault(rs.getString("training_cast_time_api"), AiEnvConfig.DEFAULT_TRAINING_CAST_TIME_API));
        config.setUpdateUserApi(valueOrDefault(rs.getString("update_user_api"), AiEnvConfig.DEFAULT_UPDATE_USER_API));
        config.setAnswerInfoApi(valueOrDefault(rs.getString("answer_info_api"), AiEnvConfig.DEFAULT_ANSWER_INFO_API));
        config.setAnswerListApi(valueOrDefault(rs.getString("answer_list_api"), AiEnvConfig.DEFAULT_ANSWER_LIST_API));
        config.setAnswerUpdateApi(valueOrDefault(rs.getString("answer_update_api"), AiEnvConfig.DEFAULT_ANSWER_UPDATE_API));
        config.setAnswerDeleteApi(valueOrDefault(rs.getString("answer_delete_api"), AiEnvConfig.DEFAULT_ANSWER_DELETE_API));
        config.setAnswerSourceInfoApi(valueOrDefault(rs.getString("answer_source_info_api"), AiEnvConfig.DEFAULT_ANSWER_SOURCE_INFO_API));
        config.setUserListApi(valueOrDefault(rs.getString("user_list_api"), AiEnvConfig.DEFAULT_USER_LIST_API));
        config.setProjectListApi(valueOrDefault(rs.getString("project_list_api"), AiEnvConfig.DEFAULT_PROJECT_LIST_API));
        config.setAiMetaConfigApi(valueOrDefault(rs.getString("ai_meta_config_api"), AiEnvConfig.DEFAULT_AI_META_CONFIG_API));
        config.setHeaders(rs.getString("headers"));
        config.setSelected(rs.getInt("selected") == 1);
        config.setRemark(rs.getString("remark"));
        
        Timestamp ct = rs.getTimestamp("create_time");
        if (ct != null) {
            config.setCreateTime(ct.toLocalDateTime());
        }
        
        Timestamp ut = rs.getTimestamp("update_time");
        if (ut != null) {
            config.setUpdateTime(ut.toLocalDateTime());
        }
        
        return config;
    }
}
