package com.omnikit.util;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.omnikit.model.DbType;
import com.omnikit.model.FilterCondition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 源数据筛选条件的构建与校验：把可视化条件（列 / 运算符 / 值）拼成 WHERE 片段，并负责 JSON 持久化。
 * <p>
 * 所有值都按列类型转成 SQL 字面量（数值不加引号、字符串加引号并转义），因此界面输入的文本不会被当作 SQL 片段执行。
 */
public final class SourceFilterUtil {

    /** 原始 SQL 片段条件（兼容上一版手写条件） */
    public static final String OP_RAW = "RAW";

    /** 支持的运算符，顺序即界面下拉顺序 */
    public static final List<String> OPERATORS = List.of("=", "<>", ">", ">=", "<", "<=", "LIKE", "NOT LIKE", "IN", "NOT IN", "BETWEEN",
            "IS NULL", "IS NOT NULL");

    /** 数值类型（JDBC TYPE_NAME，小写比较） */
    private static final Set<String> NUMERIC_TYPES = Set.of("int2", "int4", "int8", "smallint", "integer", "int", "bigint", "serial",
            "bigserial", "float4", "float8", "real", "double", "double precision", "numeric", "decimal", "number", "tinyint", "mediumint",
            "money", "float");

    /** 布尔类型 */
    private static final Set<String> BOOLEAN_TYPES = Set.of("bool", "boolean", "bit");

    private static final Pattern NUMBER_PATTERN = Pattern.compile("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SourceFilterUtil() {
        // 工具类，禁止实例化
    }

    /**
     * 归一化 WHERE 片段：null / 空白返回 null（等于不筛选）。
     * <p>
     * 条件会被原样拼进源库 SELECT，因此只允许单条布尔表达式：出现分号或注释符时拒绝，
     * 防止误写成分号分隔的多条语句（PostgreSQL 驱动会执行多语句）；行注释符会把后续附上的 LIMIT 注释掉，同样拒绝。
     * 检查会跳过字符串字面量：条件值转成字面量后可能包含分号 / 注释符，那不属于 SQL 结构
     *
     * @param filter WHERE 片段（可省略结尾分号）
     * @return 可直接拼接的条件；无需筛选时为 null
     * @throws IllegalArgumentException 条件包含分号或注释符，或引号未闭合
     */
    public static String normalizeExpression(String filter) {
        if (filter == null) {
            return null;
        }
        String trimmed = filter.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        String structure = stripStringLiterals(trimmed);
        if (structure.indexOf(';') >= 0 || structure.contains("--") || structure.contains("/*")) {
            throw new IllegalArgumentException("只能填写单条 WHERE 条件，不能包含分号或注释符");
        }
        return trimmed;
    }
    
    /**
     * 去掉单引号字符串字面量，只保留 SQL 结构部分（字面量内的成对单引号按转义处理）。
     * <p>
     * 未闭合的引号直接拒绝：否则后续检查会把字面量里的分号 / 注释符当成结构符，或把真正的多语句当成字面量放过
     */
    private static String stripStringLiterals(String sql) {
        StringBuilder structure = new StringBuilder(sql.length());
        boolean inQuote = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                if (!inQuote) {
                    inQuote = true;
                    continue;
                }
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                inQuote = false;
                continue;
            }
            if (!inQuote) {
                structure.append(c);
            }
        }
        if (inQuote) {
            throw new IllegalArgumentException("条件中的引号未闭合");
        }
        return structure.toString();
    }
    
    /**
     * 限定表名：PostgreSQL 带 schema 前缀，MySQL / TDengine 直接引用表名（连接已指向目标库）
     */
    public static String qualifiedTableName(String schema, String table, DbType dbType) {
        DbType type = dbType == null ? DbType.MYSQL : dbType;
        if (type == DbType.POSTGRESQL && schema != null && !schema.isBlank()) {
            return quoteIdentifier(schema, type) + "." + quoteIdentifier(table, type);
        }
        return quoteIdentifier(table, type);
    }
    
    /**
     * 拼接 WHERE 片段（不含 WHERE 关键字）；没有完整条件时返回 null。
     * <p>
     * 每条条件单独加括号，混用 AND / OR 时语义与 SQL 默认优先级一致（AND 先结合），也便于阅读预览。
     *
     * @param conditions 条件列表，raw 条件原样拼入
     * @param dbType     源库类型，决定标识符引号与字符串转义方式
     */
    public static String buildWhere(List<FilterCondition> conditions, DbType dbType) {
        if (conditions == null || conditions.isEmpty()) {
            return null;
        }
        StringBuilder sql = new StringBuilder();
        for (FilterCondition condition : conditions) {
            String body = buildCondition(condition, dbType);
            if (body == null) {
                continue;
            }
            if (sql.length() > 0) {
                sql.append(' ').append(connectorOf(condition)).append(' ');
            }
            sql.append(body);
        }
        return sql.length() == 0 ? null : sql.toString();
    }

    /**
     * 拼接单条条件；raw 条件原样返回，普通条件缺少列或值（IS NULL 除外）时返回 null（视为未填完）
     */
    private static String buildCondition(FilterCondition condition, DbType dbType) {
        if (condition == null) {
            return null;
        }
        if (condition.isRaw()) {
            String raw = condition.getValue() == null ? "" : condition.getValue().trim();
            return raw.isEmpty() ? null : "(" + raw + ")";
        }
        String column = condition.getColumn() == null ? "" : condition.getColumn().trim();
        String operator = operatorOf(condition);
        if (column.isEmpty()) {
            return null;
        }
        String columnSql = quoteIdentifier(column, dbType);
        switch (operator) {
            case "IS NULL":
            case "IS NOT NULL":
                return "(" + columnSql + " " + operator + ")";
            case "IN":
            case "NOT IN": {
                List<String> literals = splitInValues(condition.getValue(), condition.getDataType(), dbType);
                if (literals.isEmpty()) {
                    return null;
                }
                return "(" + columnSql + " " + operator + " (" + String.join(", ", literals) + "))";
            }
            case "BETWEEN": {
                String low = formatLiteral(condition.getValue(), condition.getDataType(), dbType);
                String high = formatLiteral(condition.getValue2(), condition.getDataType(), dbType);
                if (low == null || high == null) {
                    return null;
                }
                return "(" + columnSql + " BETWEEN " + low + " AND " + high + ")";
            }
            default: {
                String literal = formatLiteral(condition.getValue(), condition.getDataType(), dbType);
                if (literal == null) {
                    return null;
                }
                return "(" + columnSql + " " + operator + " " + literal + ")";
            }
        }
    }

    /**
     * 校验当前表的条件是否可执行，返回第一条错误说明；全部合法返回 null
     */
    public static String validate(List<FilterCondition> conditions) {
        if (conditions == null) {
            return null;
        }
        for (int i = 0; i < conditions.size(); i++) {
            FilterCondition condition = conditions.get(i);
            if (condition == null) {
                continue;
            }
            String prefix = "第 " + (i + 1) + " 条条件";
            if (condition.isRaw()) {
                if (condition.getValue() == null || condition.getValue().isBlank()) {
                    return prefix + "的原始条件为空";
                }
                continue;
            }
            String column = condition.getColumn() == null ? "" : condition.getColumn().trim();
            if (column.isEmpty()) {
                return prefix + "未选择列";
            }
            if (column.indexOf('"') >= 0 || column.indexOf('\'') >= 0 || column.indexOf('`') >= 0 || column.indexOf(';') >= 0) {
                return prefix + "的列名包含非法字符：" + column;
            }
            String operator = operatorOf(condition);
            if (!OPERATORS.contains(operator)) {
                return prefix + "的运算符不受支持：" + operator;
            }
            if ("IS NULL".equals(operator) || "IS NOT NULL".equals(operator)) {
                continue;
            }
            if (condition.getValue() == null || condition.getValue().trim().isEmpty()) {
                return prefix + "（列 " + column + "）缺少值";
            }
            if (("IN".equals(operator) || "NOT IN".equals(operator))
                    && splitInValues(condition.getValue(), condition.getDataType(), DbType.MYSQL).isEmpty()) {
                return prefix + "（列 " + column + "）缺少 IN 列表值";
            }
            if ("BETWEEN".equals(operator) && (condition.getValue2() == null || condition.getValue2().trim().isEmpty())) {
                return prefix + "（列 " + column + "）的 BETWEEN 缺少上限值";
            }
            String typeName = normalizeTypeName(condition.getDataType());
            if (NUMERIC_TYPES.contains(typeName)) {
                if (!NUMBER_PATTERN.matcher(condition.getValue().trim()).matches()) {
                    return prefix + "（列 " + column + "）是数值类型，值必须是数字：" + condition.getValue().trim();
                }
                if ("BETWEEN".equals(operator) && !NUMBER_PATTERN.matcher(condition.getValue2().trim()).matches()) {
                    return prefix + "（列 " + column + "）是数值类型，BETWEEN 上限必须是数字：" + condition.getValue2().trim();
                }
            }
        }
        return null;
    }

    /**
     * 生成人类可读的条件描述（用于悬浮提示与日志，不加引号）
     */
    public static String describe(List<FilterCondition> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (FilterCondition condition : conditions) {
            if (condition == null) {
                continue;
            }
            String single = describeOne(condition);
            if (single.isEmpty()) {
                continue;
            }
            if (text.length() > 0) {
                text.append(' ').append(connectorOf(condition)).append(' ');
            }
            text.append(single);
        }
        return text.toString();
    }

    private static String describeOne(FilterCondition condition) {
        if (condition.isRaw()) {
            String raw = condition.getValue() == null ? "" : condition.getValue().trim();
            return raw;
        }
        String column = condition.getColumn() == null ? "" : condition.getColumn().trim();
        String operator = operatorOf(condition);
        if (column.isEmpty()) {
            return "";
        }
        if ("IS NULL".equals(operator) || "IS NOT NULL".equals(operator)) {
            return column + " " + operator;
        }
        String value = condition.getValue() == null ? "" : condition.getValue().trim();
        if ("BETWEEN".equals(operator)) {
            String high = condition.getValue2() == null ? "" : condition.getValue2().trim();
            return column + " BETWEEN " + value + " AND " + high;
        }
        return column + " " + operator + " " + value;
    }

    /**
     * 把值转成 SQL 字面量：数值类型不加引号，其余按字符串加引号并转义。
     * 数值列填入非数字时按字符串处理（交给数据库报错），避免拼出非法 SQL
     *
     * @return 字面量；值为空时返回 null
     */
    public static String formatLiteral(String value, String dataType, DbType dbType) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            return null;
        }
        String typeName = normalizeTypeName(dataType);
        if (NUMERIC_TYPES.contains(typeName) && NUMBER_PATTERN.matcher(text).matches()) {
            return text;
        }
        if (BOOLEAN_TYPES.contains(typeName)) {
            String lower = text.toLowerCase(Locale.ROOT);
            if ("1".equals(lower) || "true".equals(lower) || "yes".equals(lower) || "y".equals(lower)) {
                return "TRUE";
            }
            if ("0".equals(lower) || "false".equals(lower) || "no".equals(lower) || "n".equals(lower)) {
                return "FALSE";
            }
        }
        return quote(text, dbType);
    }

    /**
     * 按数据库类型给标识符加引号
     */
    public static String quoteIdentifier(String name, DbType dbType) {
        String trimmed = name == null ? "" : name.trim();
        if (dbType == DbType.POSTGRESQL) {
            return "\"" + trimmed + "\"";
        }
        return "`" + trimmed + "`";
    }

    /**
     * 字符串字面量：单引号成对转义；MySQL / TDengine 额外转义反斜杠（默认把反斜杠当转义符）
     */
    private static String quote(String text, DbType dbType) {
        String escaped = dbType == DbType.POSTGRESQL ? text : text.replace("\\", "\\\\");
        return "'" + escaped.replace("'", "''") + "'";
    }

    /**
     * 拆分 IN / NOT IN 的多个值
     */
    private static List<String> splitInValues(String value, String dataType, DbType dbType) {
        List<String> literals = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return literals;
        }
        for (String token : value.split(",")) {
            String literal = formatLiteral(token, dataType, dbType);
            if (literal != null) {
                literals.add(literal);
            }
        }
        return literals;
    }

    private static String connectorOf(FilterCondition condition) {
        String connector = condition.getConnector() == null ? "AND" : condition.getConnector().trim().toUpperCase(Locale.ROOT);
        return "OR".equals(connector) ? "OR" : "AND";
    }

    private static String operatorOf(FilterCondition condition) {
        String operator = condition.getOperator() == null ? "" : condition.getOperator().trim().toUpperCase(Locale.ROOT);
        return operator.isEmpty() ? "=" : operator;
    }

    /**
     * 归一化类型名：小写并去掉长度/精度后缀与多余空白
     */
    private static String normalizeTypeName(String dataType) {
        if (dataType == null) {
            return "";
        }
        String name = dataType.trim().toLowerCase(Locale.ROOT);
        int bracket = name.indexOf('(');
        if (bracket >= 0) {
            name = name.substring(0, bracket).trim();
        }
        return name;
    }

    /**
     * 序列化为 JSON（持久化用）
     */
    public static String toJson(List<FilterCondition> conditions) {
        try {
            return MAPPER.writeValueAsString(conditions == null ? List.of() : conditions);
        } catch (Exception e) {
            return "[]";
        }
    }

    /**
     * 从 JSON 反序列化；解析失败返回 null（调用方据此回退旧列或告警）
     */
    public static List<FilterCondition> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<FilterCondition> conditions = MAPPER.readValue(json, new TypeReference<List<FilterCondition>>() {
            });
            return conditions == null ? List.of() : conditions;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 序列化“表名 → 条件列表”的整份筛选快照（同步规则配置用）
     */
    public static String toJsonMap(Map<String, List<FilterCondition>> filters) {
        try {
            return MAPPER.writeValueAsString(filters == null ? Map.of() : filters);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * 反序列化整份筛选快照；解析失败返回 null（调用方据此当作“没有条件”）
     */
    public static Map<String, List<FilterCondition>> fromJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, List<FilterCondition>> filters = MAPPER.readValue(json,
                    new TypeReference<LinkedHashMap<String, List<FilterCondition>>>() {
                    });
            return filters == null ? new LinkedHashMap<>() : filters;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 深拷贝条件列表（弹窗编辑草稿与缓存互不影响）
     */
    public static List<FilterCondition> copyOf(List<FilterCondition> conditions) {
        List<FilterCondition> copy = new ArrayList<>();
        if (conditions == null) {
            return copy;
        }
        for (FilterCondition condition : conditions) {
            if (condition == null) {
                continue;
            }
            FilterCondition item = new FilterCondition();
            item.setConnector(condition.getConnector());
            item.setColumn(condition.getColumn());
            item.setDataType(condition.getDataType());
            item.setOperator(condition.getOperator());
            item.setValue(condition.getValue());
            item.setValue2(condition.getValue2());
            item.setRaw(condition.isRaw());
            copy.add(item);
        }
        return copy;
    }

    /**
     * 是否运算符需要填写值
     */
    public static boolean needsValue(String operator) {
        String normalized = operator == null ? "" : operator.trim().toUpperCase(Locale.ROOT);
        return !"IS NULL".equals(normalized) && !"IS NOT NULL".equals(normalized) && !OP_RAW.equals(normalized);
    }

    /**
     * 是否运算符需要第二个值（BETWEEN 上限）
     */
    public static boolean needsSecondValue(String operator) {
        return "BETWEEN".equals(operator == null ? "" : operator.trim().toUpperCase(Locale.ROOT));
    }
}
