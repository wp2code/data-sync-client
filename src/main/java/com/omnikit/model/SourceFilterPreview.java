package com.omnikit.model;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;

/**
 * 源数据筛选的试运行结果：按当前条件在源库统计匹配行数并取少量样例数据，用于确认条件是否符合预期。
 * <p>
 * 该对象只承载查询结果，不持有连接；{@code error} 非空表示条件无法执行（列不存在、类型不匹配等），
 * 此时 {@code columns} / {@code rows} 为空，{@code count} 为 -1。
 *
 * @author liuweiping
 * @date 2026-12-14
 **/
@Data
public class SourceFilterPreview {

    /** 执行失败的说明；为空表示成功 */
    private String error = "";

    /** 统计到的匹配行数；无法统计时为 -1 */
    private long matchCount = -1;

    /** 本次最多返回的样例行数 */
    private int limit;

    /** 样例列名 */
    private List<String> columns = new ArrayList<>();

    /** 样例数据（每行按列顺序；null 值显示为 {@link #NULL_TEXT}） */
    private List<String[]> rows = new ArrayList<>();

    /** 实际执行的样例查询 SQL（字段名不存在的报错定位需要） */
    private String sql = "";

    /** 查询耗时（毫秒） */
    private long elapsedMs;

    /** 结果集中 null 值的展示文本 */
    public static final String NULL_TEXT = "(NULL)";

    public static SourceFilterPreview success(long matchCount, int limit, List<String> columns, List<String[]> rows, String sql,
            long elapsedMs) {
        SourceFilterPreview preview = new SourceFilterPreview();
        preview.setMatchCount(matchCount);
        preview.setLimit(limit);
        preview.setColumns(columns == null ? new ArrayList<>() : columns);
        preview.setRows(rows == null ? new ArrayList<>() : rows);
        preview.setSql(sql == null ? "" : sql);
        preview.setElapsedMs(elapsedMs);
        return preview;
    }

    public static SourceFilterPreview failure(String error, String sql, long elapsedMs) {
        SourceFilterPreview preview = new SourceFilterPreview();
        preview.setError(error == null ? "" : error);
        preview.setSql(sql == null ? "" : sql);
        preview.setElapsedMs(elapsedMs);
        return preview;
    }

    /**
     * 是否查询成功
     */
    public boolean isOk() {
        return error == null || error.isEmpty();
    }

    /**
     * 生成状态栏文案：匹配行数 / 显示条数 / 耗时
     */
    public String summary() {
        if (!isOk()) {
            return "查询失败：" + error;
        }
        String countText = matchCount < 0 ? "匹配行数未知" : "匹配 " + matchCount + " 行";
        return countText + "，显示前 " + rows.size() + " 行（最多 " + limit + " 行）· " + elapsedMs + " ms";
    }
}
