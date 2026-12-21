package com.omnikit.ui.datasync;

import com.omnikit.components.ButtonFactory;
import com.omnikit.model.DbType;
import com.omnikit.model.FilterCondition;
import com.omnikit.model.SourceFilterPreview;
import com.omnikit.ui.UiConstants;
import com.omnikit.util.SourceFilterUtil;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableColumn;

/**
 * 源数据筛选编辑区：按源表逐条可视化构建筛选条件（列 / 运算符 / 值，AND / OR 连接），实时预览 WHERE 片段。
 * <p>
 * 条件值只按列类型转成 SQL 字面量，不直接拼用户输入的 SQL，因此不会把值当成语句执行；
 * 上一版保存的手写条件以“自定义SQL”行保留，仍可原样生效或删除。
 * 条件可在源库试运行（匹配行数 + 样例数据），同步前就能确认筛选范围。
 * <p>
 * 这是同步确认弹窗里的「源数据筛选」页签内容：条件随本次规则一起生效（勾选「源数据条件筛选」并点
 * 「确认同步」），要长期保留就整份保存成一份同步配置，不再单独弹窗、也不再按表独立存配置。
 *
 * @author liuweiping
 * @date 2026-12-14
 **/
public class SourceFilterPanel extends JPanel {
    
    /** 原始 SQL 片段运算符的界面文案（仅用于兼容上一版手写条件） */
    private static final String RAW_LABEL = "自定义SQL";
    
    /** 试运行时最多加载的样例行数：足够判断条件是否符合预期，又不会把大表拖进内存 */
    private static final int PREVIEW_ROW_LIMIT = 50;
    
    /**
     * 条件行各列的设计宽度（仅作比例基准）：窗口变宽变窄时所有列按同一比例缩放，
     * 既不会因控件首选宽变化而列错位，也不会出现横向滚动条
     */
    private static final int CONNECTOR_WIDTH = 80;
    
    private static final int COLUMN_WIDTH = 200;
    
    private static final int OPERATOR_WIDTH = 104;
    
    /** “值”列基准宽：BETWEEN 行与普通行都按此比例取宽，两行值框始终等宽 */
    private static final int VALUE_WIDTH = 262;
    
    /** 第二值槽（AND 标签 + 第二值输入框）：非 BETWEEN 行同样占位，保证值框不被拉宽 */
    private static final int SECOND_SLOT_WIDTH = 186;
    
    /** BETWEEN 行的“AND”标签宽度，保持两侧输入框留白均匀 */
    private static final int BETWEEN_WIDTH = 40;
    
    private static final int REMOVE_WIDTH = 44;
    
    /** 列间距 */
    private static final int COLUMN_GAP = 6;
    
    /** 列宽比例：连接 / 列 / 运算符 / 值 / 第二值槽 / 操作 */
    private static final int[] COLUMN_RATIOS = {CONNECTOR_WIDTH, COLUMN_WIDTH, OPERATOR_WIDTH, VALUE_WIDTH, SECOND_SLOT_WIDTH,
            REMOVE_WIDTH};
    
    /**
     * 各列可读性下限：窗口变窄时按比例压缩，触底后不再继续挤小
     * （运算符需完整显示 BETWEEN，第二值槽需容下 AND + 输入框）
     */
    private static final int[] COLUMN_MINIMUMS = {64, 130, OPERATOR_WIDTH, 120, 116, 32};
    
    /** “值”列在 COLUMN_RATIOS 中的下标：它按比例取最小宽，再吸收剩余宽度 */
    private static final int VALUE_COLUMN = 3;
    
    /** 行内控件统一高度，避免下拉与输入框上下错位 */
    private static final int ROW_HEIGHT = 26;
    
    /**
     * 条件区最多占内容高度的比例：条件行少时按内容自适应（结果区因此变高），
     * 行多时到此比例封顶，改在区内纵向滚动，不再挤占结果区
     */
    private static final float FILTER_MAX_RATIO = 0.42f;
    
    /** 条件区在空态时的高度：容得下一行居中提示，又不白占太多空间 */
    private static final int FILTER_EMPTY_HEIGHT = 96;
    
    /** 条件区两张卡片：空态提示 / 条件行 */
    private static final String EMPTY_CARD = "empty";
    
    private static final String ROWS_CARD = "rows";
    
    private final DbType dbType;
    
    /** 编辑中的条件（表名 → 条件列表）：与确认弹窗里的规则共用同一份条件 */
    private final Map<String, List<FilterCondition>> draft = new LinkedHashMap<>();
    
    /** 列元数据缓存（表名 → 列名 → 类型），只在切到该表时读取一次 */
    private final Map<String, Map<String, String>> columnCache = new LinkedHashMap<>();
    
    /** 正在后台读取列元数据的表，避免切表/加行时重复发起查询 */
    private final Set<String> columnLoading = new HashSet<>();
    
    private final Function<String, Map<String, String>> columnSupplier;
    
    /** 按「源表, WHERE 片段」执行试运行查询；为 null 时禁用试运行 */
    private final BiFunction<String, String, SourceFilterPreview> previewRunner;
    
    /** 条件变化回调：确认弹窗据此刷新筛选摘要与表清单 */
    private Runnable changeListener;
    
    private final JComboBox<String> tableCombo;
    
    private final JPanel rowsPanel;
    
    /** 条件区卡片容器：无任何条件时切到居中提示 */
    private final JPanel rowsCards;
    
    private final CardLayout rowsCardLayout = new CardLayout();
    
    /** 条件区外框：高度按条件行数自适应，封顶后不再扩张 */
    private JPanel filterBox;
    
    private JPanel centerPanel;
    
    /** 当前显式设置的条件区高度，避免重复触发重布局 */
    private int filterBoxHeight;
    
    private final JTextArea previewArea;
    
    private final JLabel tableSummaryLabel;
    
    private final JLabel totalSummaryLabel;
    
    private final JTabbedPane resultTabs;
    
    private final DefaultTableModel previewModel;
    
    private final JTable previewTable;
    
    private final JLabel previewScopeLabel;
    
    private final JLabel previewStatusLabel;
    
    private final JButton runBtn;
    
    private boolean updatingTable;
    
    private String currentTable;
    
    /**
     * @param dbType         源库类型，决定预览中的标识符引号与字符串转义方式
     * @param tables         需要配置的源表（当前勾选的表）
     * @param initial        当前已设置的条件（切换配置时用于回显），可为 null
     * @param columnSupplier 按表名读取列元数据（列名 → 类型）；读取失败返回空 Map，允许手工输入列名
     * @param previewRunner  按「源表, WHERE 片段」执行试运行查询；传 null 时试运行按钮不可用
     */
    public SourceFilterPanel(DbType dbType, List<String> tables, Map<String, List<FilterCondition>> initial,
            Function<String, Map<String, String>> columnSupplier, BiFunction<String, String, SourceFilterPreview> previewRunner) {
        super(new BorderLayout(10, 10));
        this.dbType = dbType == null ? DbType.MYSQL : dbType;
        this.columnSupplier = columnSupplier;
        this.previewRunner = previewRunner;
        List<String> tableList = tables == null ? new ArrayList<>() : new ArrayList<>(tables);
        for (String table : tableList) {
            draft.put(table, SourceFilterUtil.copyOf(initial == null ? null : initial.get(table)));
        }
        
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(10, 10, 10, 10));
        
        // ── 表选择行 ──
        JPanel tableRow = new JPanel(new BorderLayout(8, 0));
        JPanel tableSelector = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JLabel tableLabel = new JLabel("源表:");
        tableLabel.setFont(UiConstants.FONT_SANS_12);
        tableSelector.add(tableLabel);
        tableCombo = new JComboBox<>(tableList.toArray(new String[0]));
        tableCombo.setFont(UiConstants.FONT_MONO_12);
        tableCombo.setPreferredSize(new Dimension(200, ROW_HEIGHT));
        tableCombo.addActionListener(e -> {
            if (updatingTable) {
                return;
            }
            Object selected = tableCombo.getSelectedItem();
            showTable(selected == null ? null : selected.toString());
        });
        tableSelector.add(tableCombo);
        tableSummaryLabel = new JLabel(" ");
        tableSummaryLabel.setFont(UiConstants.FONT_SANS_12);
        tableSelector.add(tableSummaryLabel);
        tableRow.add(tableSelector, BorderLayout.WEST);
        
        totalSummaryLabel = new JLabel(" ");
        totalSummaryLabel.setFont(UiConstants.FONT_SANS_12);
        totalSummaryLabel.setHorizontalAlignment(SwingConstants.RIGHT);
        // 说明文字只悬浮显示：常驻多行会挤占条件编辑区，鼠标移上去才出现完整用法
        JLabel helpLabel = new JLabel("使用说明");
        helpLabel.setFont(UiConstants.FONT_SANS_12);
        helpLabel.setForeground(UiConstants.COLOR_LINK);
        helpLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        helpLabel.setToolTipText(buildHelpText());
        JPanel rightInfo = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        rightInfo.add(helpLabel);
        rightInfo.add(totalSummaryLabel);
        tableRow.add(rightInfo, BorderLayout.EAST);
        
        // ── 条件行区域：标题与“添加条件”固定在框内顶部，滚动只作用于条件行 ──
        rowsPanel = new RowsPanel();
        rowsPanel.setLayout(new BoxLayout(rowsPanel, BoxLayout.Y_AXIS));
        JScrollPane rowsScroll = new JScrollPane(rowsPanel);
        rowsScroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        // 宽度跟随视口，条件行按比例压缩，不需要也不允许横向滚动
        rowsScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        rowsScroll.setBorder(new EmptyBorder(2, 4, 4, 4));
        
        JButton addRowBtn = ButtonFactory.createSecondary("添加条件");
        addRowBtn.setToolTipText("为当前表新增一条条件");
        addRowBtn.addActionListener(e -> {
            if (currentTable == null) {
                return;
            }
            addRow(new FilterCondition());
        });
//         条件随本次规则生效：不需要额外保存，想长期保留就整份存成同步模板
//        JLabel inlineHint = new JLabel("条件改完直接点底部「确认同步」生效；想下次直接用就点「保存模板」");
//        inlineHint.setFont(UiConstants.FONT_SANS_11);
//        inlineHint.setForeground(UiConstants.COLOR_WARNING);
//        inlineHint.setBorder(new EmptyBorder(0, 4, 0, 0));
        
        // 操作按钮统一放在筛选条件框右上角：添加条件 / 运行查询 / 清空本表 / 全部清空
        JPanel filterActions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        filterActions.add(addRowBtn);
        // 运行查询跟在「添加条件」右边：条件改完就地试运行，不用再低头找底部按钮
        runBtn = ButtonFactory.createSuccess("运行查询");
        runBtn.setToolTipText("按当前条件在源库统计匹配行数，并加载前 " + PREVIEW_ROW_LIMIT + " 行样例数据");
        runBtn.setEnabled(previewRunner != null);
        runBtn.addActionListener(e -> runPreview());
        filterActions.add(runBtn);
        JButton clearTableBtn = ButtonFactory.createSecondary("清空本表");
        clearTableBtn.setToolTipText("清除当前表的全部条件，改为同步整表");
        clearTableBtn.addActionListener(e -> {
            if (currentTable == null) {
                return;
            }
            draft.put(currentTable, new ArrayList<>());
            // 先重建空条件行再通知外部：外部取条件时会从界面行回写草稿，顺序反了会把旧条件写回
            rebuildRows();
            fireChanged();
        });
        filterActions.add(clearTableBtn);
        // 只有多张表时才有「全部清空」的意义，单表时清空本表即全部清空，不显示该按钮
        if (draft.size() > 1) {
            JButton clearAllBtn = ButtonFactory.createSecondary("全部清空");
            clearAllBtn.setToolTipText("清除所有表的条件，全部按整表同步");
            clearAllBtn.addActionListener(e -> {
                for (Map.Entry<String, List<FilterCondition>> entry : draft.entrySet()) {
                    entry.setValue(new ArrayList<>());
                }
                rebuildRows();
                fireChanged();
            });
            filterActions.add(clearAllBtn);
        }
        // 提示文字放 CENTER（宽度不足时在自身边界内截断），按钮固定 EAST，窄窗口下不会互相重叠
        JPanel filterToolbar = new JPanel(new BorderLayout(8, 0));
//        filterToolbar.add(inlineHint, BorderLayout.CENTER);
        filterToolbar.add(filterActions, BorderLayout.EAST);
        
        // 空态：无任何条件时在框内居中提示，“添加条件”始终保留在框内右上角
        JLabel emptyHint = new JLabel("暂无筛选条件，点右上角「添加条件」新增一条");
        emptyHint.setFont(UiConstants.FONT_SANS_12);
        // 空态提示用中性灰色，不抢提醒类警示文字（淡黄）的注意力
        emptyHint.setForeground(UiConstants.COLOR_NEUTRAL);
        JPanel emptyPanel = new JPanel(new GridBagLayout());
        emptyPanel.add(emptyHint);
        rowsCards = new JPanel(rowsCardLayout);
        rowsCards.add(rowsScroll, ROWS_CARD);
        rowsCards.add(emptyPanel, EMPTY_CARD);
        
        JPanel filterBox = new JPanel(new BorderLayout());
        filterBox.setBorder(BorderFactory.createTitledBorder(null, "筛选条件", TitledBorder.LEFT, TitledBorder.TOP));
        filterBox.add(filterToolbar, BorderLayout.NORTH);
        filterBox.add(rowsCards, BorderLayout.CENTER);
        
        // ── WHERE 预览 ──
        previewArea = new JTextArea(3, 20);
        previewArea.setEditable(false);
        previewArea.setLineWrap(true);
        previewArea.setWrapStyleWord(false);
        previewArea.setFont(UiConstants.FONT_MONO_12);
        previewArea.setForeground(UiConstants.COLOR_WARNING);
        JPanel wherePanel = new JPanel(new BorderLayout());
        wherePanel.add(previewArea, BorderLayout.CENTER);
        
        // ── 试运行结果：上方显示本次执行范围，下方是样例数据表 ──
        previewModel = new DefaultTableModel(new Object[0][0], new String[0]) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        previewTable = new JTable(previewModel);
        previewTable.setFont(UiConstants.FONT_MONO_12);
        previewTable.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        previewTable.setRowHeight(22);
        previewTable.setFillsViewportHeight(true);
        previewTable.setShowGrid(true);
        previewTable.getTableHeader().setFont(UiConstants.FONT_SANS_12);
        
        previewScopeLabel = new JLabel(" ");
        previewScopeLabel.setFont(UiConstants.FONT_MONO_12);
        previewScopeLabel.setForeground(UiConstants.COLOR_WARNING);
        previewScopeLabel.setBorder(new EmptyBorder(4, 4, 2, 4));
        previewStatusLabel = new JLabel("尚未运行查询");
        previewStatusLabel.setFont(UiConstants.FONT_SANS_12);
        previewStatusLabel.setForeground(UiConstants.COLOR_WARNING);
        previewStatusLabel.setBorder(new EmptyBorder(0, 4, 4, 4));
        JPanel resultHeader = new JPanel();
        resultHeader.setLayout(new BoxLayout(resultHeader, BoxLayout.Y_AXIS));
        resultHeader.add(previewScopeLabel);
        resultHeader.add(previewStatusLabel);
        JPanel resultPanel = new JPanel(new BorderLayout());
        resultPanel.add(resultHeader, BorderLayout.NORTH);
        resultPanel.add(new JScrollPane(previewTable), BorderLayout.CENTER);
        
        resultTabs = new JTabbedPane();
        resultTabs.setFont(UiConstants.FONT_SANS_12);
        resultTabs.addTab("WHERE 预览", wherePanel);
        resultTabs.addTab("结果数据", resultPanel);
        
        // 条件区在上方按内容自适应高度，结果区吃掉其余全部空间（试运行结果是主要核对区）
        JPanel topPanel = new JPanel(new BorderLayout(0, 8));
        topPanel.add(tableRow, BorderLayout.NORTH);
        topPanel.add(filterBox, BorderLayout.CENTER);
        JPanel centerPanel = new JPanel(new BorderLayout(0, 8));
        centerPanel.add(topPanel, BorderLayout.NORTH);
        centerPanel.add(resultTabs, BorderLayout.CENTER);
        this.centerPanel = centerPanel;
        this.filterBox = filterBox;
        // 窗口高度变化（拉伸 / F11 全屏）时重算封顶值
        centerPanel.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                refreshFilterBoxHeight();
            }
        });
        mainPanel.add(centerPanel, BorderLayout.CENTER);
        
        add(mainPanel, BorderLayout.CENTER);
        showTable(tableList.isEmpty() ? null : tableList.get(0));
    }
    
    /**
     * 悬浮提示内容：HTML 表格定宽换行，避免一行提示过长超出屏幕
     */
    private static String buildHelpText() {
        return "<html><table width='430' cellpadding='2' cellspacing='0'><tr><td>"
                + "为每张源表按列添加条件，多个条件之间用 AND / OR 连接；值不需要加引号，按列类型自动转义。<br><br>"
                + "运算符选为“自定义SQL”时，输入框内容会原样拼进 WHERE，适合列与列比较等复杂条件。<br><br>"
                + "「运行查询」会按当前条件在源库统计匹配行数并加载前 " + PREVIEW_ROW_LIMIT + " 行样例数据，可先核对条件是否符合预期。<br><br>"
                + "没有条件的表同步整表；筛选只决定读取哪些行，不改变表结构（「同步前清空目标表」仍然清空整表）。<br><br>"
                + "条件随本次规则生效：还要在「规则与表」页签里勾选「源数据条件筛选」，再点「确认同步」才会按条件读取。"
                + "想下次直接复用，点底部「保存模板」把三项规则和条件整份存成一份同步模板。"
                + "</td></tr></table></html>";
    }
    
    /**
     * 注册条件变化回调：确认弹窗据此刷新筛选摘要与表清单
     */
    public void setChangeListener(Runnable listener) {
        this.changeListener = listener;
    }
    
    /**
     * 当前全部条件（表名 → 条件列表），只含有条件的表
     */
    public Map<String, List<FilterCondition>> getConditions() {
        commitRows();
        Map<String, List<FilterCondition>> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<FilterCondition>> entry : draft.entrySet()) {
            List<FilterCondition> conditions = SourceFilterUtil.copyOf(entry.getValue());
            if (!conditions.isEmpty()) {
                result.put(entry.getKey(), conditions);
            }
        }
        return result;
    }
    
    /**
     * 用外部条件整体回填（切换同步配置时用）：只覆盖本次涉及的表，并重建当前表
     */
    public void setConditions(Map<String, List<FilterCondition>> conditions) {
        commitRows();
        for (String table : draft.keySet()) {
            draft.put(table, SourceFilterUtil.copyOf(conditions == null ? null : conditions.get(table)));
        }
        rebuildRows();
        resetPreview();
        fireChanged();
    }
    
    /**
     * 校验全部表的条件：返回错误提示（已切到出错的那张表），全部合法返回 null
     */
    public String validateConditions() {
        commitRows();
        for (Map.Entry<String, List<FilterCondition>> entry : draft.entrySet()) {
            String error = SourceFilterUtil.validate(entry.getValue());
            if (error == null) {
                continue;
            }
            selectTable(entry.getKey());
            return "表 " + entry.getKey() + " 的条件不完整：" + error;
        }
        return null;
    }
    
    // ────────── 表切换与行维护 ──────────
    
    /**
     * 切换当前编辑的表：先把已填写的行写回草稿，再按新表条件重建行
     */
    private void showTable(String table) {
        commitRows();
        currentTable = table;
        rebuildRows();
        resetPreview();
    }
    
    private void rebuildRows() {
        rowsPanel.removeAll();
        if (currentTable != null) {
            Map<String, String> columns = columnsOf(currentTable);
            List<FilterCondition> conditions = draft.get(currentTable);
            if (conditions != null) {
                for (FilterCondition condition : conditions) {
                    rowsPanel.add(createRow(condition, columns));
                }
            }
        }
        rowsPanel.add(Box.createVerticalGlue());
        refreshRowStates();
        rowsPanel.revalidate();
        rowsPanel.repaint();
        updateSummary();
        updateEmptyState();
        refreshFilterBoxHeight();
    }
    
    private void addRow(FilterCondition condition) {
        Map<String, String> columns = columnsOf(currentTable);
        // 追加到滚动区末尾（最后一个组件是垂直占位）
        int insertAt = Math.max(0, rowsPanel.getComponentCount() - 1);
        rowsPanel.add(createRow(condition, columns), insertAt);
        refreshRowStates();
        rowsPanel.revalidate();
        rowsPanel.repaint();
        updateSummary();
        updateEmptyState();
        refreshFilterBoxHeight();
        // 先写回草稿再通知外部，确认弹窗里的摘要才是最新的
        fireChanged();
    }
    
    private void removeRow(ConditionRow row) {
        rowsPanel.remove(row);
        refreshRowStates();
        rowsPanel.revalidate();
        rowsPanel.repaint();
        updateSummary();
        updateEmptyState();
        refreshFilterBoxHeight();
        fireChanged();
    }
    
    /**
     * 无任何条件时切到空态提示（框内居中），有条目时切回条件行
     */
    private void updateEmptyState() {
        rowsCardLayout.show(rowsCards, conditionRowCount() == 0 ? EMPTY_CARD : ROWS_CARD);
    }
    
    private int conditionRowCount() {
        int count = 0;
        for (Component component : rowsPanel.getComponents()) {
            if (component instanceof ConditionRow) {
                count++;
            }
        }
        return count;
    }
    
    /**
     * 重算条件区高度：按条件行数取内容高，最多占内容高度的 {@link #FILTER_MAX_RATIO}，
     * 于是条件少时结果区自动变高，条件多时只在条件区内滚动
     */
    private void refreshFilterBoxHeight() {
        if (filterBox == null || centerPanel == null) {
            return;
        }
        // 用布局真实算出的首选高（标题 + 工具条 + 各行），不靠猜行高
        int height = conditionRowCount() == 0 ? FILTER_EMPTY_HEIGHT
                : Math.max(FILTER_EMPTY_HEIGHT, filterBox.getLayout().preferredLayoutSize(filterBox).height);
        int available = centerPanel.getHeight();
        if (available > 0) {
            height = Math.min(height, Math.max(FILTER_EMPTY_HEIGHT, (int) (available * FILTER_MAX_RATIO)));
        }
        if (filterBoxHeight != height) {
            filterBoxHeight = height;
            filterBox.setPreferredSize(new Dimension(0, height));
            filterBox.revalidate();
        }
    }
    
    /**
     * 条件行的列布局：按固定比例分配宽度，窗口缩放时整体等比压缩；
     * “值”列先按比例保底，再把剩余宽度全吃掉（它是主要输入区，宽窗口下应尽量宽）。
     * <p>
     * 不用 GridBagLayout 的 weight 偏移：固定列一旦给固定首选宽，窄窗口下就只能出横向滚动条；
     * 按比例分配则任意宽度都不会溢出，且所有行的列边界完全一致。
     */
    private static final class ColumnsLayout implements LayoutManager {
        
        private final int gap;
        
        private final int[] ratios;
        
        private final int[] minimums;
        
        ColumnsLayout(int gap, int[] ratios, int[] minimums) {
            this.gap = gap;
            this.ratios = ratios;
            this.minimums = minimums;
        }
        
        @Override
        public void addLayoutComponent(String name, Component comp) {
            // 子组件顺序即列顺序，无需额外约束
        }
        
        @Override
        public void removeLayoutComponent(Component comp) {
        }
        
        @Override
        public Dimension preferredLayoutSize(Container parent) {
            Insets insets = parent.getInsets();
            int width = insets.left + insets.right + gap * Math.max(0, ratios.length - 1);
            int height = 0;
            for (int ratio : ratios) {
                width += ratio;
            }
            for (Component component : parent.getComponents()) {
                height = Math.max(height, component.getPreferredSize().height);
            }
            return new Dimension(width, height + insets.top + insets.bottom);
        }
        
        @Override
        public Dimension minimumLayoutSize(Container parent) {
            Insets insets = parent.getInsets();
            int width = gap * Math.max(0, ratios.length - 1);
            int height = 0;
            for (int minimum : minimums) {
                width += minimum;
            }
            for (Component component : parent.getComponents()) {
                height = Math.max(height, component.getPreferredSize().height);
            }
            return new Dimension(width, height + insets.top + insets.bottom);
        }
        
        @Override
        public void layoutContainer(Container parent) {
            int columns = Math.min(ratios.length, parent.getComponentCount());
            if (columns <= 0) {
                return;
            }
            Insets insets = parent.getInsets();
            int total = 0;
            for (int i = 0; i < columns; i++) {
                total += ratios[i];
            }
            int available = parent.getWidth() - insets.left - insets.right - gap * (columns - 1);
            available = Math.max(available, columns);
            int flex = Math.min(VALUE_COLUMN, columns - 1);
            int[] widths = new int[columns];
            int used = 0;
            for (int i = 0; i < columns; i++) {
                if (i == flex) {
                    continue;
                }
                widths[i] = Math.max(minimums[i], (int) ((long) available * ratios[i] / total));
                used += widths[i];
            }
            // 值列先保底，再吃掉剩余宽度；极窄时守住下限（此时才可能轻微溢出）
            widths[flex] = Math.max(minimums[flex], available - used);
            acrossColumns(parent, widths, insets);
        }
        
        /**
         * 依次安置各列；最后一列吃掉舍入误差，右边界与容器严格对齐
         */
        private void acrossColumns(Container parent, int[] widths, Insets insets) {
            int height = Math.max(0, parent.getHeight() - insets.top - insets.bottom);
            Component[] components = parent.getComponents();
            int x = insets.left;
            for (int i = 0; i < widths.length; i++) {
                components[i].setBounds(x, insets.top, widths[i], height);
                x += widths[i] + gap;
            }
        }
    }
    
    /**
     * 条件行容器：宽度始终跟随滚动区视口（而不是按首选宽擑开），
     * 因此窗口变窄时条件行按比例压缩，而不是出现横向滚动条
     */
    private static final class RowsPanel extends JPanel implements Scrollable {
        
        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }
        
        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 16;
        }
        
        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return orientation == SwingConstants.VERTICAL ? visibleRect.height : visibleRect.width;
        }
        
        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }
        
        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
    
    /**
     * 首条条件的连接符无意义，置灰避免误解
     */
    private void refreshRowStates() {
        List<ConditionRow> rows = new ArrayList<>();
        for (Component component : rowsPanel.getComponents()) {
            if (component instanceof ConditionRow) {
                rows.add((ConditionRow) component);
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).setFirst(i == 0);
        }
    }
    
    /**
     * 读取当前表的行，空行（列与值都没填）直接忽略
     */
    private List<FilterCondition> collectRows() {
        List<FilterCondition> conditions = new ArrayList<>();
        for (Component component : rowsPanel.getComponents()) {
            if (!(component instanceof ConditionRow)) {
                continue;
            }
            FilterCondition condition = ((ConditionRow) component).toCondition();
            if (condition.isRaw()) {
                if (!condition.getValue().isEmpty()) {
                    conditions.add(condition);
                }
                continue;
            }
            if (condition.getColumn().isEmpty() && condition.getValue().isEmpty() && condition.getValue2().isEmpty()) {
                continue;
            }
            conditions.add(condition);
        }
        return conditions;
    }
    
    private void commitRows() {
        if (currentTable != null) {
            draft.put(currentTable, collectRows());
        }
    }
    
    /**
     * 读取列元数据：已缓存时直接返回；未缓存时先返回空 Map 并调度后台加载。
     * 读取列信息需要连接数据库，同步读取会阻塞 EDT 导致整个界面输入框无响应；
     * 加载完成后由 {@link #loadColumnsAsync(String)} 回填到当前表的条件行。
     */
    private Map<String, String> columnsOf(String table) {
        if (table == null) {
            return new LinkedHashMap<>();
        }
        Map<String, String> cached = columnCache.get(table);
        if (cached != null) {
            return cached;
        }
        loadColumnsAsync(table);
        return new LinkedHashMap<>();
    }
    
    /**
     * 后台加载指定表的列元数据，完成后回到界面线程回填当前表条件行的列下拉
     */
    private void loadColumnsAsync(String table) {
        if (!columnLoading.add(table)) {
            return;
        }
        if (columnSupplier == null) {
            columnLoading.remove(table);
            columnCache.put(table, new LinkedHashMap<>());
            return;
        }
        Thread worker = new Thread(() -> {
            Map<String, String> columns = new LinkedHashMap<>();
            try {
                Map<String, String> loaded = columnSupplier.apply(table);
                if (loaded != null) {
                    columns.putAll(loaded);
                }
            } catch (Exception e) {
                // 元数据读取失败不影响配置：列名可手工输入，类型按字符串处理
            }
            final Map<String, String> loadedColumns = columns;
            SwingUtilities.invokeLater(() -> {
                columnLoading.remove(table);
                columnCache.put(table, loadedColumns);
                applyColumnsToCurrentRows(table, loadedColumns);
            });
        }, "src-filter-columns-" + table);
        worker.setDaemon(true);
        worker.start();
    }
    
    /**
     * 列元数据到达后回填到当前表的所有条件行；用户已切表时丢弃，避免把 A 表的列填到 B 表下
     */
    private void applyColumnsToCurrentRows(String table, Map<String, String> loaded) {
        if (table == null || !table.equals(currentTable) || loaded == null || loaded.isEmpty()) {
            return;
        }
        for (Component component : rowsPanel.getComponents()) {
            if (component instanceof ConditionRow) {
                ((ConditionRow) component).updateColumns(loaded);
            }
        }
        updateSummary();
    }
    
    // ────────── 汇总与预览 ──────────
    
    private void updateSummary() {
        commitRows();
        List<FilterCondition> conditions = currentTable == null ? new ArrayList<>() : draft.get(currentTable);
        tableSummaryLabel.setText(conditions == null || conditions.isEmpty() ? "该表未设置条件（同步整表）" : "该表 " + conditions.size() + " 条条件");
        int configured = 0;
        for (List<FilterCondition> item : draft.values()) {
            if (item != null && !item.isEmpty()) {
                configured++;
            }
        }
        totalSummaryLabel.setText("已配置 " + configured + " / " + draft.size() + " 张表");
        String where = SourceFilterUtil.buildWhere(conditions, dbType);
        if (where == null) {
            previewArea.setForeground(UiConstants.COLOR_NEUTRAL);
            previewArea.setText("-- 无筛选条件：该表同步整表");
        } else {
            previewArea.setForeground(UiConstants.COLOR_LINK);
            previewArea.setText("WHERE " + where);
        }
    }
    
    /**
     * 条件被改动：立即通知外部刷新摘要与表清单
     */
    private void fireChanged() {
        if (changeListener != null) {
            changeListener.run();
        }
    }
    
    /**
     * 行内条件变化：立即写回草稿并刷新 WHERE 预览与汇总，不用等切表
     */
    private void onRowEdited() {
        // 先写回草稿，条件数才是最新的，外部摘要才跟着变
        updateSummary();
        fireChanged();
        markPreviewStale();
    }
    
    /**
     * 条件改过之后，上一次试运行的样例已不对应当前条件：保留数据但提示重新运行
     */
    private void markPreviewStale() {
        if (previewModel.getRowCount() == 0) {
            return;
        }
        setPreviewStatus("条件已修改，请重新运行查询", UiConstants.COLOR_WARNING);
    }
    
    private void selectTable(String table) {
        updatingTable = true;
        try {
            tableCombo.setSelectedItem(table);
        } finally {
            updatingTable = false;
        }
        showTable(table);
    }
    
    // ────────── 试运行查询 ──────────
    
    /**
     * 在当前源表上按当前条件试运行：统计匹配行数并取少量样例数据。
     * <p>
     * 查询要连源库，放到后台线程；结果回到界面线程渲染。查询期间禁用按钮，
     * 若用户已切到别的表则丢弃过期结果，避免把 A 表的数据显示在 B 表下。
     */
    private void runPreview() {
        if (currentTable == null) {
            return;
        }
        if (previewRunner == null) {
            setPreviewStatus("当前环境不支持试运行查询", UiConstants.COLOR_WARNING);
            return;
        }
        commitRows();
        final String table = currentTable;
        final String where = SourceFilterUtil.buildWhere(draft.get(table), dbType);
        runBtn.setEnabled(false);
        resultTabs.setSelectedIndex(1);
        previewScopeLabel.setText(previewScope(table, where));
        previewScopeLabel.setToolTipText(null);
        setPreviewStatus("正在查询源表...", UiConstants.COLOR_WARNING);
        Thread worker = new Thread(() -> {
            SourceFilterPreview result;
            try {
                result = previewRunner.apply(table, where);
            } catch (Exception e) {
                result = SourceFilterPreview.failure(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), "", 0);
            }
            final SourceFilterPreview preview = result == null ? SourceFilterPreview.failure("查询未返回结果", "", 0) : result;
            SwingUtilities.invokeLater(() -> {
                runBtn.setEnabled(true);
                if (!table.equals(currentTable)) {
                    // 用户已切表（或弹框已关闭）：丢弃过期结果
                    return;
                }
                renderPreview(table, where, preview);
            });
        }, "src-filter-preview");
        worker.setDaemon(true);
        worker.start();
    }
    
    /**
     * 把查询结果填进表格：列名来自结果集，null 值显示为 (NULL)
     */
    private void renderPreview(String table, String where, SourceFilterPreview preview) {
        previewModel.setRowCount(0);
        previewModel.setColumnCount(0);
        previewModel.setColumnIdentifiers(preview.getColumns().toArray(new String[0]));
        for (String[] row : preview.getRows()) {
            previewModel.addRow(row);
        }
        fitColumns();
        previewTable.clearSelection();
        previewScopeLabel.setText(previewScope(table, where));
        // 失败时把实际执行的 SQL 放到提示里，字段名拼错能直接对照
        previewScopeLabel.setToolTipText(preview.getSql());
        setPreviewStatus(preview.summary(), preview.isOk() ? UiConstants.COLOR_SUCCESS : UiConstants.COLOR_WARNING);
    }
    
    /**
     * 切换表后清空上一次的试运行结果，避免新表下看到旧表的数据
     */
    private void resetPreview() {
        previewModel.setRowCount(0);
        previewModel.setColumnCount(0);
        previewScopeLabel.setText(" ");
        previewScopeLabel.setToolTipText(null);
        setPreviewStatus("尚未运行查询", UiConstants.COLOR_WARNING);
    }
    
    private String previewScope(String table, String where) {
        return where == null ? "源表 " + table + "（未设置条件，查询整表）" : "源表 " + table + " · WHERE " + where;
    }
    
    private void setPreviewStatus(String text, Color color) {
        previewStatusLabel.setText(text);
        previewStatusLabel.setForeground(color);
    }
    
    /**
     * 按列头与内容长度给初始宽度，长文本列不至于占满整屏（宽度上限 260）
     */
    private void fitColumns() {
        TableCellRenderer headerRenderer = previewTable.getTableHeader().getDefaultRenderer();
        for (int i = 0; i < previewTable.getColumnCount(); i++) {
            TableColumn column = previewTable.getColumnModel().getColumn(i);
            int width = 90;
            Component header = headerRenderer.getTableCellRendererComponent(previewTable, column.getHeaderValue(), false, false, 0, i);
            width = Math.max(width, header.getPreferredSize().width + 18);
            column.setPreferredWidth(Math.min(width, 260));
        }
    }
    
    // ────────── 单条条件行 ──────────
    
    private ConditionRow createRow(FilterCondition condition, Map<String, String> columns) {
        return new ConditionRow(condition, columns);
    }
    
    /**
     * 一行条件：连接符 + 列 + 运算符 + 值（BETWEEN 为两个值）+ 删除
     */
    private class ConditionRow extends JPanel {
        
        private Map<String, String> columns;
        
        /** 回显时条件的列名与类型：列元数据未加载完时用于保持原有类型，避免类型丢失 */
        private String originalColumn;
        
        private String originalType;
        
        private final JComboBox<String> connectorCombo;
        
        private final JComboBox<String> columnCombo;
        
        private final JComboBox<String> operatorCombo;
        
        private final JTextField valueField;
        
        private final JLabel betweenLabel;
        
        private final JTextField value2Field;
        
        /** 第二值槽：始终占位，BETWEEN 时才放入 AND 标签与第二值输入框 */
        private final JPanel secondSlot;
        
        /** 程序化回填期间（加载条件、置灰首行连接符）不算编辑，避免刚打开就被标成“已修改” */
        private boolean adjusting;
        
        ConditionRow(FilterCondition condition, Map<String, String> columns) {
            super(new ColumnsLayout(COLUMN_GAP, COLUMN_RATIOS, COLUMN_MINIMUMS));
            this.columns = columns == null ? new LinkedHashMap<>() : columns;
            // 行间用细分隔线代替空白，多条条件不易串行
            setBorder(new CompoundBorder(new MatteBorder(0, 0, 1, 0, UiConstants.COLOR_NEUTRAL_LIGHT),
                    new EmptyBorder(4, 0, 4, 0)));
            setAlignmentX(Component.LEFT_ALIGNMENT);
            
            connectorCombo = new JComboBox<>(new String[] {"AND", "OR"});
            connectorCombo.setFont(UiConstants.FONT_MONO_12);
            
            columnCombo = new JComboBox<>(this.columns.keySet().toArray(new String[0]));
            columnCombo.setEditable(true);
            columnCombo.setFont(UiConstants.FONT_MONO_12);
            columnCombo.setToolTipText("源表列名；读取不到列信息时可直接输入");
            
            // 运算符下拉带“自定义SQL”：上一版手写条件以该形式保留，也作为复杂条件的退路
            List<String> operators = new ArrayList<>(SourceFilterUtil.OPERATORS);
            operators.add(RAW_LABEL);
            operatorCombo = new JComboBox<>(operators.toArray(new String[0]));
            operatorCombo.setFont(UiConstants.FONT_MONO_12);
            
            valueField = new JTextField();
            valueField.setFont(UiConstants.FONT_MONO_12);
            valueField.setToolTipText("值不需要加引号；IN 用英文逗号分隔多个值");
            valueField.setMinimumSize(new Dimension(140, ROW_HEIGHT));
            
            betweenLabel = new JLabel("AND", SwingConstants.CENTER);
            betweenLabel.setFont(UiConstants.FONT_SANS_11);
            betweenLabel.setForeground(UiConstants.COLOR_NEUTRAL);
            betweenLabel.setPreferredSize(new Dimension(BETWEEN_WIDTH, ROW_HEIGHT));
            value2Field = new JTextField();
            value2Field.setFont(UiConstants.FONT_MONO_12);
            secondSlot = new JPanel(new BorderLayout(COLUMN_GAP, 0));
            secondSlot.setPreferredSize(new Dimension(SECOND_SLOT_WIDTH, ROW_HEIGHT));
            
            JButton removeBtn = ButtonFactory.createLink("×");
            removeBtn.setToolTipText("删除这条条件");
            removeBtn.addActionListener(e -> removeRow(this));
            
            // 子组件顺序即列顺序（由 ColumnsLayout 按比例分配宽度）
            add(connectorCombo);
            add(columnCombo);
            add(operatorCombo);
            add(valueField);
            add(secondSlot);
            add(removeBtn);
            
            load(condition == null ? new FilterCondition() : condition);
            // 监听放在回显之后：构造时 setText / setSelectedItem 不应触发预览刷新
            bindEditListeners();
        }
        
        /**
         * 绑定编辑监听：任何改动立即反映到 WHERE 预览与汇总，不需要关窗口或切表
         */
        private void bindEditListeners() {
            connectorCombo.addActionListener(e -> fireEdited());
            // 可编辑下拉的列名是多输一段就变一次，监听编辑器文档才能实时
            ((JTextField) columnCombo.getEditor().getEditorComponent()).getDocument().addDocumentListener(editedListener());
            columnCombo.addActionListener(e -> {
                refreshColumnHint();
                fireEdited();
            });
            operatorCombo.addActionListener(e -> {
                refreshOperatorState();
                fireEdited();
            });
            valueField.getDocument().addDocumentListener(editedListener());
            value2Field.getDocument().addDocumentListener(editedListener());
        }
        
        /**
         * 用户改动入口：程序化回填引起的事件直接忽略
         */
        private void fireEdited() {
            if (adjusting) {
                return;
            }
            onRowEdited();
        }
        
        private DocumentListener editedListener() {
            return new DocumentListener() {
                @Override
                public void insertUpdate(DocumentEvent e) {
                    fireEdited();
                }
                
                @Override
                public void removeUpdate(DocumentEvent e) {
                    fireEdited();
                }
                
                @Override
                public void changedUpdate(DocumentEvent e) {
                    fireEdited();
                }
            };
        }
        
        void setFirst(boolean first) {
            adjusting = true;
            try {
                connectorCombo.setEnabled(!first);
                if (first) {
                    connectorCombo.setSelectedItem("AND");
                }
            } finally {
                adjusting = false;
            }
        }
        
        /**
         * 列元数据加载完成后更新列候选：保留用户当前输入的文本，程序化回填不算编辑
         */
        void updateColumns(Map<String, String> loaded) {
            if (loaded == null || loaded.isEmpty()) {
                return;
            }
            String current = selectedColumn();
            adjusting = true;
            try {
                columns = loaded;
                columnCombo.removeAllItems();
                for (String name : loaded.keySet()) {
                    columnCombo.addItem(name);
                }
                columnCombo.setSelectedItem(current);
                columnCombo.getEditor().setItem(current);
            } finally {
                adjusting = false;
            }
            refreshColumnHint();
        }
        
        private void load(FilterCondition condition) {
            if (condition.isRaw()) {
                operatorCombo.setSelectedItem(RAW_LABEL);
                valueField.setText(condition.getValue() == null ? "" : condition.getValue());
            } else {
                String operator = condition.getOperator() == null ? "=" : condition.getOperator();
                operatorCombo.setSelectedItem(SourceFilterUtil.OPERATORS.contains(operator) ? operator : "=");
                originalColumn = condition.getColumn() == null ? "" : condition.getColumn();
                originalType = condition.getDataType();
                columnCombo.setSelectedItem(originalColumn);
                valueField.setText(condition.getValue() == null ? "" : condition.getValue());
                value2Field.setText(condition.getValue2() == null ? "" : condition.getValue2());
            }
            connectorCombo.setSelectedItem("OR".equalsIgnoreCase(condition.getConnector()) ? "OR" : "AND");
            refreshOperatorState();
        }
        
        /**
         * 按运算符调整可编辑字段：IS NULL 类不需要值，BETWEEN 需要上下限，自定义 SQL 只填片段
         */
        private void refreshOperatorState() {
            String operator = selectedOperator();
            boolean raw = RAW_LABEL.equals(operator);
            boolean needsValue = !raw && SourceFilterUtil.needsValue(operator);
            boolean needsSecond = !raw && SourceFilterUtil.needsSecondValue(operator);
            columnCombo.setEnabled(!raw);
            valueField.setEnabled(needsValue);
            valueField.setToolTipText(raw ? "原样拼进 WHERE 的 SQL 片段；上一版手写条件会以这种方式保留" : "值不需要加引号；IN 用英文逗号分隔多个值");
            // 第二值槽始终占位：普通行与 BETWEEN 行的“值”列宽度因此完全一致
            secondSlot.removeAll();
            if (needsSecond) {
                secondSlot.add(betweenLabel, BorderLayout.WEST);
                secondSlot.add(value2Field, BorderLayout.CENTER);
            }
            secondSlot.revalidate();
            secondSlot.repaint();
            refreshColumnHint();
            revalidate();
            repaint();
        }
        
        /**
         * 列提示带上类型：值是否需要引号由类型决定，手输列名时也能对照
         */
        private void refreshColumnHint() {
            String column = selectedColumn();
            String type = resolveDataType(column);
            columnCombo.setToolTipText(column.isEmpty() ? "源表列名；读取不到列信息时可直接输入"
                    : "列：" + column + (type.isEmpty() ? "" : "（" + type + "）"));
        }
        
        private String selectedOperator() {
            Object selected = operatorCombo.getSelectedItem();
            return selected == null ? "=" : selected.toString();
        }
        
        /**
         * 转成条件对象；空行返回 null
         */
        FilterCondition toCondition() {
            FilterCondition condition = new FilterCondition();
            Object connector = connectorCombo.getSelectedItem();
            condition.setConnector("OR".equalsIgnoreCase(connector == null ? "" : connector.toString()) ? "OR" : "AND");
            String operator = selectedOperator();
            if (RAW_LABEL.equals(operator)) {
                condition.setRaw(true);
                condition.setOperator(SourceFilterUtil.OP_RAW);
                condition.setValue(valueField.getText().trim());
                return condition;
            }
            String column = selectedColumn();
            condition.setColumn(column);
            String dataType = resolveDataType(column);
            // 列元数据尚未加载完成时沿用原条件类型，避免列类型被清空改变值的引号处理
            if (dataType.isEmpty() && Objects.equals(column, originalColumn) && originalType != null) {
                dataType = originalType;
            }
            condition.setDataType(dataType);
            condition.setOperator(operator);
            condition.setValue(valueField.getText().trim());
            // 非 BETWEEN 时不带第二值，避免切换运算符后残留旧值被写进配置
            condition.setValue2(SourceFilterUtil.needsSecondValue(operator) ? value2Field.getText().trim() : "");
            return condition;
        }
        
        private String selectedColumn() {
            Object editorItem = columnCombo.isEditable() ? columnCombo.getEditor().getItem() : columnCombo.getSelectedItem();
            String text = editorItem == null ? "" : editorItem.toString();
            return text.trim();
        }
        
        /**
         * 列类型：下拉自带元数据时按名匹配，手工输入的列回退为空（按字符串处理）
         */
        private String resolveDataType(String column) {
            if (column.isEmpty()) {
                return "";
            }
            String type = columns.get(column);
            if (type != null) {
                return type;
            }
            for (Map.Entry<String, String> entry : columns.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(column)) {
                    return entry.getValue() == null ? "" : entry.getValue();
                }
            }
            return "";
        }
    }
}
