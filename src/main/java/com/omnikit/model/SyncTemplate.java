package com.omnikit.model;

import com.omnikit.util.SourceFilterUtil;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步模板：一份命名的完整同步任务快照 —— 源/目标数据源、库、模式，勾选同步的表，
 * 以及三项规则（同步前先清空目标表 / 忽略自增ID / 源数据条件筛选）与整份筛选条件。
 * <p>
 * 模板全局唯一命名，独立于主界面当前选择：选中模板即可直接按模板记录的源/目标、表与规则同步，
 * 不需要再在主界面选择源数据库和目标数据库。
 *
 * @author liuweiping
 * @date 2026-12-14
 **/
public class SyncTemplate {
    
    /** 模板名称：全局唯一，同名保存即覆盖 */
    private String name;
    
    /** 模板备注（可空，仅用于说明模板用途） */
    private String remark;
    
    /** 源数据源名称 */
    private String sourceName;
    
    /** 源数据库名（MySQL 库名 / PostgreSQL 连接库名） */
    private String sourceDb;
    
    /** 源模式（PostgreSQL schema / TDengine 超级表），非 PostgreSQL 时为空串 */
    private String sourceSchema;
    
    /** 目标数据源名称 */
    private String targetName;
    
    /** 目标数据库名 */
    private String targetDb;
    
    /** 目标模式，非 PostgreSQL 时为空串 */
    private String targetSchema;
    
    /** 本次要同步的表（源表名） */
    private List<String> tables = new ArrayList<>();
    
    /** 同步前是否先清空目标表 */
    private boolean truncateBeforeSync;
    
    /** 是否忽略自增ID（自增列由目标库生成） */
    private boolean ignoreAutoIncrement;
    
    /** 是否启用源数据条件筛选 */
    private boolean filterEnabled;
    
    /** 筛选条件快照（表名 → 条件列表），只存有条件的表 */
    private Map<String, List<FilterCondition>> filters = new LinkedHashMap<>();
    
    public SyncTemplate() {
    }
    
    public SyncTemplate(String name, String remark, String sourceName, String sourceDb, String sourceSchema, String targetName,
            String targetDb, String targetSchema, List<String> tables, boolean truncateBeforeSync, boolean ignoreAutoIncrement,
            boolean filterEnabled, Map<String, List<FilterCondition>> filters) {
        this.name = name;
        this.remark = normalize(remark);
        this.sourceName = normalize(sourceName);
        this.sourceDb = normalize(sourceDb);
        this.sourceSchema = normalize(sourceSchema);
        this.targetName = normalize(targetName);
        this.targetDb = normalize(targetDb);
        this.targetSchema = normalize(targetSchema);
        setTables(tables);
        this.truncateBeforeSync = truncateBeforeSync;
        this.ignoreAutoIncrement = ignoreAutoIncrement;
        this.filterEnabled = filterEnabled;
        setFilters(filters);
    }
    
    public String getName() {
        return name;
    }
    
    public void setName(String name) {
        this.name = name;
    }
    
    public String getRemark() {
        return remark;
    }
    
    public void setRemark(String remark) {
        this.remark = normalize(remark);
    }
    
    public String getSourceName() {
        return sourceName;
    }
    
    public void setSourceName(String sourceName) {
        this.sourceName = normalize(sourceName);
    }
    
    public String getSourceDb() {
        return sourceDb;
    }
    
    public void setSourceDb(String sourceDb) {
        this.sourceDb = normalize(sourceDb);
    }
    
    public String getSourceSchema() {
        return sourceSchema;
    }
    
    public void setSourceSchema(String sourceSchema) {
        this.sourceSchema = normalize(sourceSchema);
    }
    
    public String getTargetName() {
        return targetName;
    }
    
    public void setTargetName(String targetName) {
        this.targetName = normalize(targetName);
    }
    
    public String getTargetDb() {
        return targetDb;
    }
    
    public void setTargetDb(String targetDb) {
        this.targetDb = normalize(targetDb);
    }
    
    public String getTargetSchema() {
        return targetSchema;
    }
    
    public void setTargetSchema(String targetSchema) {
        this.targetSchema = normalize(targetSchema);
    }
    
    public List<String> getTables() {
        return tables;
    }
    
    /**
     * 表清单按拷贝保存：去掉空项并保持勾选顺序，后续修改列表不影响模板对象
     */
    public void setTables(List<String> tables) {
        List<String> copy = new ArrayList<>();
        if (tables != null) {
            for (String table : tables) {
                if (table != null && !table.isBlank()) {
                    copy.add(table.trim());
                }
            }
        }
        this.tables = copy;
    }
    
    public boolean isTruncateBeforeSync() {
        return truncateBeforeSync;
    }
    
    public void setTruncateBeforeSync(boolean truncateBeforeSync) {
        this.truncateBeforeSync = truncateBeforeSync;
    }
    
    public boolean isIgnoreAutoIncrement() {
        return ignoreAutoIncrement;
    }
    
    public void setIgnoreAutoIncrement(boolean ignoreAutoIncrement) {
        this.ignoreAutoIncrement = ignoreAutoIncrement;
    }
    
    public boolean isFilterEnabled() {
        return filterEnabled;
    }
    
    public void setFilterEnabled(boolean filterEnabled) {
        this.filterEnabled = filterEnabled;
    }
    
    public Map<String, List<FilterCondition>> getFilters() {
        return filters;
    }
    
    /**
     * 条件快照按深拷贝保存：弹窗继续编辑时不会改到已保存的模板对象
     */
    public void setFilters(Map<String, List<FilterCondition>> filters) {
        Map<String, List<FilterCondition>> copy = new LinkedHashMap<>();
        if (filters != null) {
            for (Map.Entry<String, List<FilterCondition>> entry : filters.entrySet()) {
                List<FilterCondition> conditions = SourceFilterUtil.copyOf(entry.getValue());
                if (!conditions.isEmpty()) {
                    copy.put(entry.getKey(), conditions);
                }
            }
        }
        this.filters = copy;
    }
    
    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
