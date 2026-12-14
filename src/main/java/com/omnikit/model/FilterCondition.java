package com.omnikit.model;

import lombok.Data;

/**
 * 源数据筛选的单个可视化条件（列 / 运算符 / 值），多条之间用 AND / OR 连接。
 * <p>
 * 该对象直接序列化为 JSON 持久化到本地配置库，因此必须自包含：{@code dataType} 记录列在源库的类型名，
 * 用于执行时把值转成正确的 SQL 字面量（数值不加引号、字符串加引号），不依赖当次会话是否打开过列元数据。
 *
 * @author liuweiping
 * @date 2026-12-14
 **/
@Data
public class FilterCondition {

    /** 与前一条条件的连接符：AND / OR；首条忽略 */
    private String connector = "AND";

    /** 列名（raw 模式下为空） */
    private String column = "";

    /** 源库列类型名（如 int4 / varchar / timestamp），决定值是否需要加引号 */
    private String dataType = "";

    /** 运算符：= / <> / > / >= / < / <= / LIKE / NOT LIKE / IN / NOT IN / BETWEEN / IS NULL / IS NOT NULL / RAW */
    private String operator = "=";

    /** 值；IN / NOT IN 用英文逗号分隔多个值，BETWEEN 时为下限 */
    private String value = "";

    /** BETWEEN 的上限 */
    private String value2 = "";

    /** 是否为原始 SQL 片段（兼容上一版手写条件，原样拼入 WHERE） */
    private boolean raw;

    public FilterCondition() {
    }

    /**
     * 新建一个普通条件行
     */
    public static FilterCondition of(String column, String dataType, String operator, String value) {
        FilterCondition condition = new FilterCondition();
        condition.setColumn(column == null ? "" : column);
        condition.setDataType(dataType == null ? "" : dataType);
        condition.setOperator(operator == null ? "=" : operator);
        condition.setValue(value == null ? "" : value);
        return condition;
    }

    /**
     * 把上一版手写条件包装成原始条件行
     */
    public static FilterCondition rawOf(String sql) {
        FilterCondition condition = new FilterCondition();
        condition.setRaw(true);
        condition.setOperator("RAW");
        condition.setValue(sql == null ? "" : sql);
        return condition;
    }

    @Override
    public String toString() {
        return raw ? value : column + " " + operator + " " + value;
    }
}
