package com.omnikit.model;

import com.omnikit.components.combobox.IconItem;
import com.omnikit.util.IconUtil;
import lombok.Getter;

/**
 * 数据库类型枚举，替代魔法字符串 "mysql"/"postgresql"/"taos"
 */
@Getter
public enum DbType {
    MYSQL("mysql", "com.mysql.cj.jdbc.Driver", 3306, "MySQL"),
    POSTGRESQL("postgresql", "org.postgresql.Driver", 5432, "PostgreSQL"),
    /**
     * TDengine（涛思时序库）：使用 WebSocket 纯 Java 驱动，无需安装本地客户端库，默认端口 6041
     */
    TAOS("taos", "com.taosdata.jdbc.ws.WebSocketDriver", 6041, "Taos");
    
    private final String key;
    
    private final String driverClass;
    
    private final int defaultPort;
    
    private final String displayName;
    
    DbType(String key, String driverClass, int defaultPort, String displayName) {
        this.key = key;
        this.driverClass = driverClass;
        this.defaultPort = defaultPort;
        this.displayName = displayName;
    }
    
    public static final IconItem POSTGRESQL_ITEM = new IconItem(IconUtil.getDbTypeIcon(DbType.POSTGRESQL), DbType.POSTGRESQL.getDisplayName());
    
    public static final IconItem MYSQL_ITEM = new IconItem(IconUtil.getDbTypeIcon(DbType.MYSQL), DbType.MYSQL.getDisplayName());
    
    public static final IconItem TAOS_ITEM = new IconItem(IconUtil.getDbTypeIcon(DbType.TAOS), DbType.TAOS.getDisplayName());
    
    /**
     * 从字符串解析数据库类型，不区分大小写；支持 key（mysql/postgresql/taos）、枚举名（MYSQL/Taos）与显示名（MySQL/Taos）。默认返回 MYSQL。
     */
    public static DbType fromString(String s) {
        if (s == null) {
            return MYSQL;
        }
        final String value = s.trim();
        if ("tdengine".equalsIgnoreCase(value)) {
            return TAOS;
        }
        for (DbType dbType : values()) {
            if (dbType.key.equalsIgnoreCase(value) || dbType.name().equalsIgnoreCase(value) || dbType.displayName.equalsIgnoreCase(value)) {
                return dbType;
            }
        }
        return MYSQL;
    }
    
    public static IconItem getIconItem(String s) {
        final DbType dbType = fromString(s);
        return switch (dbType) {
            case POSTGRESQL -> POSTGRESQL_ITEM;
            case TAOS -> TAOS_ITEM;
            default -> MYSQL_ITEM;
        };
    }
}
