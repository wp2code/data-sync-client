package com.omnikit.ui.datasync;

import com.omnikit.components.ButtonFactory;
import com.omnikit.components.FullscreenJDialog;
import com.omnikit.model.DbType;
import com.omnikit.model.FilterCondition;
import com.omnikit.model.SourceFilterPreview;
import com.omnikit.ui.UiConstants;
import com.omnikit.util.SourceFilterUtil;
import java.awt.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.table.DefaultTableModel;
import lombok.Getter;
import lombok.Setter;

/**
 * 同步确认弹窗：点「开始同步」或按模板同步后只弹这一次窗，分两步确认，点「确认同步」才真正开始。
 * <p>
 * 第 1 步「配置规则」：优先展示三项规则——同步前先清空目标表、忽略自增ID、源数据条件筛选； 筛选条件直接在该步内逐表配置，不切到其它页签；「保存模板」把本次同步任务（可填备注）整份存成一个命名模板。 第 2
 * 步「本次同步的表」：点「下一步」后展示本次要同步的表及每张表的读取范围，再点「确认同步」。 模板在主界面「按模板同步」中选择与删除，按模板同步时不需要再在主界面选择源数据库和目标数据库。
 *
 * @author liuweiping
 * @date 2026-12-14
 **/
public class SyncConfirmDialog extends FullscreenJDialog {
    
    /**
     * 表清单两列：表名 / 该表读取条件
     */
    private static final String[] TABLE_COLUMNS = {"表名", "筛选条件（WHERE）"};
    
    /**
     * 向导第 1 步：配置规则（含筛选条件编辑）
     */
    private static final String STEP_RULE = "rule";
    
    /**
     * 向导第 2 步：本次同步的表信息
     */
    private static final String STEP_TABLES = "tables";
    
    /**
     * 第 1 步筛选区两张卡片：筛选编辑区 / 未勾选时的占位提示
     */
    private static final String FILTER_CARD = "filter";
    
    private static final String FILTER_HINT_CARD = "filterHint";
    
    private final DbType dbType;
    
    private final List<String> tables;
    
    /**
     * 保存模板回调；为 null 时保存不可用
     */
    private final TemplateStore templateStore;
    
    /**
     * 内嵌的筛选条件编辑区：条件随本次规则一起生效，不再单独弹窗
     */
    private final SourceFilterPanel filterPanel;
    
    /**
     * 目标数据库描述（数据源 / 库 / 模式），第 2 步表信息页展示给用户核对写入目标
     */
    private final String targetInfo;
    
    /**
     * 保存模板时的默认名称（源数据源名 / 当前模板名）
     */
    private final String defaultTemplateName;
    
    /**
     * 保存模板时的默认备注（手工同步为空 / 按模板同步沿用原模板备注）
     */
    private final String defaultTemplateRemark;
    
    /**
     * 正在编辑的原模板名称（按模板同步进入时非 null）：保留原名保存属于更新自己，不算重名
     */
    private final String editingTemplateName;
    
    /**
     * 判断模板名称是否已存在；为 null 时不做重名校验
     */
    private final Predicate<String> templateNameExists;
    
    /**
     * 最近一次保存模板的失败原因（null 表示成功或未调用）：失败只弹窗提示，不写入底部状态栏
     */
    private String templateSaveError;
    
    /**
     * 当前编辑中的筛选条件（表名 → 条件列表）
     */
    private Map<String, List<FilterCondition>> filters;
    
    private final JCheckBox truncateCheck;
    
    private final JCheckBox ignoreAutoCheck;
    
    private final JCheckBox filterCheck;
    
    private final JLabel filterSummaryLabel;
    
    private final JLabel ruleStateLabel;
    
    private final JLabel warnLabel;
    
    private final JLabel totalLabel;
    
    /**
     * 第 2 步顶部：本次规则摘要 + 表数量
     */
    private final JLabel stepSummaryLabel;
    
    /**
     * 第 2 步顶部：目标数据库信息（数据源 / 库 / 模式）
     */
    private final JLabel targetInfoLabel;
    
    private final DefaultTableModel tableModel;
    
    /**
     * 两次步骤卡片：第 1 步规则、第 2 步表信息
     */
    private final CardLayout stepLayout = new CardLayout();
    
    private final JPanel stepCards = new JPanel(stepLayout);
    
    private final JButton nextBtn;
    
    private final JButton prevBtn;
    
    private final JButton confirmBtn;
    
    private final JButton saveTemplateBtn;
    
    /**
     * 第 1 步规则下方的筛选区：勾选「源数据条件筛选」才展开筛选编辑，未勾选只显示提示
     */
    private final CardLayout filterAreaLayout = new CardLayout();
    
    private final JPanel filterArea = new JPanel(filterAreaLayout);
    
    /**
     * 当前处于第几步（1 或 2）
     */
    private int currentStep = 1;
    
    @Getter
    @Setter
    private boolean confirmed;
    
    /**
     * @param owner                 宿主窗口
     * @param dbType                源库类型（只用于把条件拍成 WHERE 预览）
     * @param tables                本次要同步的源表（已在主面板勾选或模板保存的表）
     * @param initial               打开时的规则（上次确认的规则 / 模板回显的规则）
     * @param targetInfo            目标数据库描述（数据源 / 库 / 模式），可为 null
     * @param defaultTemplateName   保存模板时的默认名称
     * @param defaultTemplateRemark 保存模板时的默认备注，可为 null
     * @param editingTemplateName   正在编辑的原模板名称（新增模板时传 null）
     * @param templateNameExists    判断模板名称是否已存在（为 null 时不做重名校验）
     * @param templateStore         保存模板的回调，可为 null
     * @param columnSupplier        按表名读取列元数据（列名 → 类型），供内嵌筛选区使用
     * @param previewRunner         按「源表, WHERE 片段」试运行查询，可为 null
     */
    public SyncConfirmDialog(Frame owner, DbType dbType, List<String> tables, RuleDraft initial, String targetInfo, String defaultTemplateName,
            String defaultTemplateRemark, String editingTemplateName, Predicate<String> templateNameExists, TemplateStore templateStore,
            Function<String, Map<String, String>> columnSupplier, BiFunction<String, String, SourceFilterPreview> previewRunner) {
        super("SYNC_CONFIRM", owner, "确认同步", true, 1040, 760);
        this.dbType = dbType == null ? DbType.MYSQL : dbType;
        this.tables = tables == null ? new ArrayList<>() : new ArrayList<>(tables);
        this.templateStore = templateStore;
        this.targetInfo = targetInfo == null ? "" : targetInfo.trim();
        this.defaultTemplateName = defaultTemplateName;
        this.defaultTemplateRemark = defaultTemplateRemark == null ? "" : defaultTemplateRemark.trim();
        this.editingTemplateName = editingTemplateName == null ? null : editingTemplateName.trim();
        this.templateNameExists = templateNameExists;
        RuleDraft base = initial == null ? new RuleDraft(false, false, false, null) : initial;
        this.filters = copyFilters(base.getFilters());
        this.filterPanel = new SourceFilterPanel(this.dbType, this.tables, this.filters, columnSupplier, previewRunner);
        
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(12, 12, 12, 12));
        
        // ── 顶部：本次表数 ──
        totalLabel = new JLabel(" ");
        totalLabel.setFont(UiConstants.FONT_SANS_12);
        totalLabel.setHorizontalAlignment(SwingConstants.RIGHT);
        JPanel ruleRow = new JPanel(new BorderLayout(10, 0));
        ruleRow.add(totalLabel, BorderLayout.EAST);
        
        // ── 规则区：三项规则 ──
        truncateCheck = new JCheckBox("同步前先清空目标表");
        truncateCheck.setFont(UiConstants.FONT_SANS_12);
        truncateCheck.setToolTipText("勾选后，同步数据前会先清空（TRUNCATE）目标表所有数据");
        ignoreAutoCheck = new JCheckBox("忽略自增ID");
        ignoreAutoCheck.setFont(UiConstants.FONT_SANS_12);
        ignoreAutoCheck.setToolTipText("勾选后，跳过源表检测到的全部自增列，不对其写入，由目标库自动生成（源表无自增列时不影响同步）");
        filterCheck = new JCheckBox("源数据条件筛选");
        filterCheck.setFont(UiConstants.FONT_SANS_12);
        filterCheck.setToolTipText("勾选后，按同页下方的筛选条件读取；没有条件的表同步整表");
        filterSummaryLabel = new JLabel(" ");
        filterSummaryLabel.setFont(UiConstants.FONT_SANS_11);
        // 左间距加在标签上：FlowLayout 的 hgap 也会把复选框往右拐，三项规则对不齐
        filterSummaryLabel.setBorder(new EmptyBorder(0, 8, 0, 0));
        JPanel filterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        filterRow.add(filterCheck);
        filterRow.add(filterSummaryLabel);
        // BoxLayout 纵向堆叠时默认居中，统一靠左对齐才整齐
        truncateCheck.setAlignmentX(Component.LEFT_ALIGNMENT);
        ignoreAutoCheck.setAlignmentX(Component.LEFT_ALIGNMENT);
        filterRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        
        warnLabel = new JLabel(" ");
        warnLabel.setFont(UiConstants.FONT_SANS_11);
        // 提示文字统一用偏淡的黄色
        warnLabel.setForeground(UiConstants.COLOR_WARNING);
        warnLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        
        JPanel rulesInner = new JPanel();
        rulesInner.setLayout(new BoxLayout(rulesInner, BoxLayout.Y_AXIS));
        rulesInner.add(truncateCheck);
        rulesInner.add(Box.createRigidArea(new Dimension(0, 4)));
        rulesInner.add(ignoreAutoCheck);
        rulesInner.add(Box.createRigidArea(new Dimension(0, 4)));
        rulesInner.add(filterRow);
        JPanel rulesBox = new JPanel(new BorderLayout());
        TitledBorder rulesBorder = BorderFactory.createTitledBorder("配置规则");
        rulesBorder.setTitleColor(UiConstants.COLOR_PRIMARY);
        rulesBorder.setTitleFont(UiConstants.FONT_SANS_BOLD_14);
        rulesBox.setBorder(BorderFactory.createCompoundBorder(rulesBorder, new EmptyBorder(4, 8, 6, 8)));
        rulesBox.add(rulesInner, BorderLayout.CENTER);
        
        // ── 表清单：确认前能直接看到每张表按什么条件读取 ──
        tableModel = new DefaultTableModel(TABLE_COLUMNS, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        JTable tableList = new JTable(tableModel);
        tableList.setFont(UiConstants.FONT_MONO_12);
        tableList.setRowHeight(24);
        tableList.setFillsViewportHeight(true);
        tableList.getTableHeader().setFont(UiConstants.FONT_SANS_12);
        tableList.getColumnModel().getColumn(0).setPreferredWidth(200);
        tableList.getColumnModel().getColumn(1).setPreferredWidth(520);
        JScrollPane tableScroll = new JScrollPane(tableList);
        JPanel tableBox = new JPanel(new BorderLayout());
        TitledBorder tableBorder = BorderFactory.createTitledBorder("本次同步的表");
        tableBorder.setTitleColor(UiConstants.COLOR_SUCCESS);
        tableBorder.setTitleFont(UiConstants.FONT_SANS_BOLD_14);
        tableBox.setBorder(BorderFactory.createCompoundBorder(tableBorder, new EmptyBorder(4, 8, 6, 8)));
        tableBox.add(tableScroll, BorderLayout.CENTER);
        
        // ── 向导：第 1 步只展示规则，勾选「源数据条件筛选」后才展开筛选编辑区 ──
        JPanel ruleCard = new JPanel(new BorderLayout(0, 8));
        ruleCard.add(rulesBox, BorderLayout.NORTH);
        filterArea.add(filterPanel, FILTER_CARD);
        JLabel filterHintLabel = new JLabel("勾选「源数据条件筛选」后，在这里逐表配置筛选条件（不勾选则全部按整表同步）");
        filterHintLabel.setFont(UiConstants.FONT_SANS_12);
        filterHintLabel.setForeground(UiConstants.COLOR_NEUTRAL_LIGHT);
        JPanel filterHint = new JPanel(new GridBagLayout());
        filterHint.add(filterHintLabel);
        filterArea.add(filterHint, FILTER_HINT_CARD);
        ruleCard.add(filterArea, BorderLayout.CENTER);
        
        stepSummaryLabel = new JLabel(" ");
        stepSummaryLabel.setFont(UiConstants.FONT_SANS_12);
        stepSummaryLabel.setForeground(UiConstants.COLOR_WARNING);
        stepSummaryLabel.setBorder(new EmptyBorder(2, 2, 4, 2));
        targetInfoLabel = new JLabel(" ");
        // 目标数据库是本次写入的去向，字号加粗放大并用绿色突出显示
        targetInfoLabel.setFont(UiConstants.FONT_SANS_BOLD_14);
        targetInfoLabel.setForeground(UiConstants.COLOR_SUCCESS);
        targetInfoLabel.setBorder(new EmptyBorder(4, 2, 2, 2));
        JPanel tableHeader = new JPanel();
        tableHeader.setLayout(new BoxLayout(tableHeader, BoxLayout.Y_AXIS));
        stepSummaryLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        targetInfoLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        tableHeader.add(stepSummaryLabel);
        tableHeader.add(targetInfoLabel);
        JPanel tableCard = new JPanel(new BorderLayout(0, 8));
        tableCard.add(tableHeader, BorderLayout.NORTH);
        tableCard.add(tableBox, BorderLayout.CENTER);
        
        stepCards.add(ruleCard, STEP_RULE);
        stepCards.add(tableCard, STEP_TABLES);
        mainPanel.add(stepCards, BorderLayout.CENTER);
        
        // ── 底部：状态 / 风险提示 + 步骤按钮（下一步 / 上一步 / 确认同步 / 保存模板 / 取消）──
        ruleStateLabel = new JLabel(" ");
        ruleStateLabel.setFont(UiConstants.FONT_SANS_11);
        ruleStateLabel.setForeground(UiConstants.COLOR_WARNING);
        ruleStateLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        
        nextBtn = ButtonFactory.createPrimary("下一步");
        nextBtn.setToolTipText("当前规则已确认，查看本次要同步的表信息");
        nextBtn.addActionListener(e -> nextStep());
        prevBtn = ButtonFactory.createSecondary("上一步");
        prevBtn.setToolTipText("返回修改配置规则与筛选条件");
        prevBtn.addActionListener(e -> showStep(1));
        confirmBtn = ButtonFactory.createPrimary("确认同步");
        confirmBtn.setToolTipText("按当前规则开始同步：只影响本次同步，不会改变已保存的模板");
        confirmBtn.addActionListener(e -> confirm());
        saveTemplateBtn = ButtonFactory.createSecondary("保存模板");
        saveTemplateBtn.setToolTipText("把本次同步任务（源/目标库与表、三项规则与筛选条件）保存为模板，可填写备注，之后不用选源库和目标库即可按模板同步");
        saveTemplateBtn.addActionListener(e -> saveTemplate());
        JButton cancelBtn = ButtonFactory.createSecondary("取消");
        cancelBtn.addActionListener(e -> dispose());
        
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(nextBtn);
        buttons.add(saveTemplateBtn);
        buttons.add(prevBtn);
        buttons.add(confirmBtn);
        buttons.add(cancelBtn);
        JPanel bottomInfo = new JPanel();
        bottomInfo.setLayout(new BoxLayout(bottomInfo, BoxLayout.Y_AXIS));
        bottomInfo.add(warnLabel);
        bottomInfo.add(ruleStateLabel);
        JPanel bottomPanel = new JPanel(new BorderLayout(10, 0));
        bottomPanel.add(bottomInfo, BorderLayout.WEST);
        bottomPanel.add(buttons, BorderLayout.EAST);
        
        mainPanel.add(ruleRow, BorderLayout.NORTH);
        mainPanel.add(bottomPanel, BorderLayout.SOUTH);
        
        filterPanel.setChangeListener(this::onFilterChanged);
        truncateCheck.setSelected(base.isTruncateBeforeSync());
        ignoreAutoCheck.setSelected(base.isIgnoreAutoIncrement());
        filterCheck.setSelected(base.isFilterEnabled() && !filters.isEmpty());
        truncateCheck.addActionListener(e -> {
            refreshState();
            refreshStepSummary();
        });
        ignoreAutoCheck.addActionListener(e -> {
            refreshState();
            refreshStepSummary();
        });
        filterCheck.addActionListener(e -> {
            updateFilterVisibility();
            refreshFilterSummary();
            refreshTableRows();
            refreshState();
            refreshStepSummary();
        });
        updateFilterVisibility();
        
        refreshTableRows();
        refreshFilterSummary();
        refreshState();
        refreshStepSummary();
        showStep(1);
        
        setContentPane(mainPanel);
        setLocationRelativeTo(owner);
        setMinimumSize(new Dimension(960, 640));
    }
    
    /**
     * 确认后的规则：筛选勾选但没有任何条件时按“不启用筛选”处理
     */
    public RuleDraft getRule() {
        // 以筛选区实际编辑的结果为准（刚改完可能还没触发回调）
        filters = filterPanel.getConditions();
        boolean useFilter = filterCheck.isSelected() && countFilteredTables() > 0;
        return new RuleDraft(truncateCheck.isSelected(), ignoreAutoCheck.isSelected(), useFilter, filters);
    }
    
    /**
     * 无对话框确认（自动化验证用）：直接标记确认，跳过清空目标表的二次确认
     */
    boolean confirmSilently() {
        return confirmSilently(true);
    }
    
    /**
     * 无对话框确认（自动化验证用）
     */
    boolean confirmSilently(boolean truncateRule) {
        truncateCheck.setSelected(truncateRule);
        confirmed = true;
        return confirmed;
    }
    
    /**
     * 当前处于第几步（1：配置规则，2：本次同步的表）
     */
    int currentStep() {
        return currentStep;
    }
    
    // ────────── 两步向导 ──────────
    
    /**
     * 切到指定步骤：第 1 步配置规则（含筛选编辑），第 2 步本次同步的表；按钮与标题随之切换
     */
    private void showStep(int step) {
        currentStep = step;
        stepLayout.show(stepCards, step == 1 ? STEP_RULE : STEP_TABLES);
        boolean ruleStep = step == 1;
        nextBtn.setVisible(ruleStep);
        saveTemplateBtn.setVisible(ruleStep);
        prevBtn.setVisible(!ruleStep);
        confirmBtn.setVisible(!ruleStep);
        if (!ruleStep) {
            // 表信息页每次进入都按当前规则重算，保证与第 1 步的勾选与条件一致
            refreshTableRows();
            refreshStepSummary();
        }
        setTitle(ruleStep ? "确认同步 · 第 1 步：配置规则" : "确认同步 · 第 2 步：本次同步的表");
        stepCards.revalidate();
        stepCards.repaint();
    }
    
    /**
     * 勾选「源数据条件筛选」时才展开筛选编辑区；未勾选时只显示提示占位，避免没用到筛选时白占屏
     */
    private void updateFilterVisibility() {
        filterAreaLayout.show(filterArea, filterCheck.isSelected() ? FILTER_CARD : FILTER_HINT_CARD);
        filterArea.revalidate();
        filterArea.repaint();
    }
    
    /**
     * 「下一步」：条件不完整先拦截并定位到出错表，合法才进入表信息页；未勾选筛选时不校验隐藏的条件
     */
    void nextStep() {
        String error = validateStepFilters();
        if (error != null) {
            // 校验失败只弹窗提示，底部状态栏不再显示（避免同一问题重复提示）
            setRuleState(" ", UiConstants.COLOR_WARNING);
            JOptionPane.showMessageDialog(this, error, "条件不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        filters = filterPanel.getConditions();
        showStep(2);
    }
    
    /**
     * 校验第 1 步的筛选条件：返回错误提示（已切到出错表），合法或未启用筛选时返回 null（不弹窗，便于验证）
     */
    String validateStepFilters() {
        return filterCheck.isSelected() ? filterPanel.validateConditions() : null;
    }
    
    /**
     * 第 2 步顶部的规则摘要：三项规则与表数量摆在一起，确认前一眼能核对
     */
    private void refreshStepSummary() {
        if (stepSummaryLabel == null) {
            return;
        }
        int filtered = countFilteredTables();
        String filterText;
        if (!filterCheck.isSelected()) {
            filterText = "未启用（全部按整表同步）";
        } else if (filtered == 0) {
            filterText = "已勾选但还没有条件（将按整表同步）";
        } else {
            filterText = "启用（" + filtered + " 张表按条件读取，其余整表）";
        }
        stepSummaryLabel.setText("<html>本次规则：同步前先清空目标表 <b>" + (truncateCheck.isSelected() ? "是" : "否") + "</b> · 忽略自增ID <b>" + (
                ignoreAutoCheck.isSelected() ? "是" : "否") + "</b> · 源数据条件筛选 <b>" + filterText + "</b>；共 <b>" + tables.size()
                + "</b> 张表</html>");
        // 第 2 步明确写出写入目标库：避免用户确认了表清单却不知道数据要落到哪个目标库
        targetInfoLabel.setText("<html>目标数据库：<b>" + (targetInfo.isEmpty() ? "（未指定）" : escapeHtml(targetInfo)) + "</b>（按同名表写入）</html>");
    }
    
    /**
     * HTML 文本转义：目标库名称里可能含 &、< 等字符，避免摘要标签解析错乱
     */
    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
    
    // ────────── 模板保存 ──────────
    
    /**
     * 输入模板名称与备注后保存当前同步任务（源/目标库与表、三项规则与筛选条件）
     */
    private void saveTemplate() {
        if (templateStore == null) {
            JOptionPane.showMessageDialog(this, "当前环境不支持保存模板", "保存模板失败", JOptionPane.WARNING_MESSAGE);
            return;
        }
        String suggested = defaultTemplateName == null || defaultTemplateName.isBlank() ? "同步模板" : defaultTemplateName;
        JTextField nameField = new JTextField(suggested, 24);
        JTextField remarkField = new JTextField(defaultTemplateRemark, 24);
        JPanel inputPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.gridx = 0;
        gbc.gridy = 0;
        inputPanel.add(new JLabel("模板名称："), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        inputPanel.add(nameField, gbc);
        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.NONE;
        inputPanel.add(new JLabel("备注："), gbc);
        gbc.gridx = 1;
        gbc.weightx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        inputPanel.add(remarkField, gbc);
        int choice = JOptionPane.showConfirmDialog(this, inputPanel, "保存模板（模板名称不能重复；备注可留空）", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }
        // 保存未成功（名称为空 / 重名 / 写入失败）只弹窗提醒：底部状态栏留给保存成功的结果
        if (!saveTemplateWithName(nameField.getText(), remarkField.getText())) {
            JOptionPane.showMessageDialog(this,
                    templateSaveError == null ? "保存模板失败，请稍后重试" : templateSaveError, "保存模板失败",
                    JOptionPane.WARNING_MESSAGE);
        }
    }
    
    /**
     * 以指定名称保存当前模板（备注沿用默认备注；不弹输入框，便于自动化验证）：名称空或保存失败返回 false
     */
    boolean saveTemplateWithName(String name) {
        return saveTemplateWithName(name, defaultTemplateRemark);
    }
    
    /**
     * 以指定名称与备注保存当前模板（不弹输入框，便于自动化验证）：名称空或保存失败返回 false；备注可为空
     */
    boolean saveTemplateWithName(String name, String remark) {
        templateSaveError = null;
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty()) {
            templateSaveError = "模板名称不能为空";
            return false;
        }
        if (templateStore == null) {
            templateSaveError = "当前环境不支持保存模板";
            return false;
        }
        // 新增与编辑都不允许重名：原名保存视为更新自己，改名不能与其他已有模板重名
        if (!trimmed.equals(editingTemplateName) && templateNameExists != null && templateNameExists.test(trimmed)) {
            templateSaveError = "模板名称「" + trimmed + "」已存在，请换一个名称";
            return false;
        }
        String trimmedRemark = remark == null ? "" : remark.trim();
        RuleDraft rule = new RuleDraft(truncateCheck.isSelected(), ignoreAutoCheck.isSelected(),
                filterCheck.isSelected() && countFilteredTables() > 0, filters);
        if (!templateStore.save(trimmed, trimmedRemark, rule, new ArrayList<>(tables))) {
            templateSaveError = "保存模板失败，请稍后重试";
            return false;
        }
        String remarkText = trimmedRemark.isEmpty() ? "" : "（备注：" + trimmedRemark + "）";
        setRuleState("已保存模板「" + trimmed + "」" + remarkText + "：可在主界面「按模板同步」中选择该模板直接同步", UiConstants.COLOR_SUCCESS);
        return true;
    }
    
    // ────────── 筛选条件 ──────────
    
    /**
     * 筛选区里的条件变化：同步到规则快照，并刷新摘要与表清单
     */
    private void onFilterChanged() {
        filters = filterPanel.getConditions();
        refreshFilterSummary();
        refreshTableRows();
        refreshState();
    }
    
    /**
     * 刷新筛选摘要：未启用时说明按整表同步，启用时说明有几张表按条件读取
     */
    private void refreshFilterSummary() {
        if (!filterCheck.isSelected()) {
            filterSummaryLabel.setForeground(UiConstants.COLOR_WARNING);
            filterSummaryLabel.setText(filters.isEmpty() ? "未启用：按整表同步" : "未启用：已设置 " + filters.size() + " 张表的条件，勾选后才生效");
            return;
        }
        int filtered = countFilteredTables();
        filterSummaryLabel.setForeground(filtered == 0 ? UiConstants.COLOR_WARNING : UiConstants.COLOR_SUCCESS);
        filterSummaryLabel.setText(filtered == 0 ? "已勾选但还没有条件：在下方添加筛选条件" : "已为 " + filtered + " 张表设置条件，其余表同步整表");
    }
    
    /**
     * 启用筛选时：有条件的表数
     */
    private int countFilteredTables() {
        if (!filterCheck.isSelected()) {
            return 0;
        }
        int count = 0;
        for (String table : tables) {
            if (SourceFilterUtil.buildWhere(filters.get(table), dbType) != null) {
                count++;
            }
        }
        return count;
    }
    
    // ────────── 表清单 / 状态 ──────────
    
    /**
     * 刷新表清单：未启用筛选时所有表都显示整表
     */
    private void refreshTableRows() {
        tableModel.setRowCount(0);
        boolean showFilter = filterCheck.isSelected();
        for (String table : tables) {
            String where = showFilter ? SourceFilterUtil.buildWhere(filters.get(table), dbType) : null;
            tableModel.addRow(new Object[] {table, where == null ? "（整表）" : "WHERE " + where});
        }
        int filtered = countFilteredTables();
        totalLabel.setText("共 " + tables.size() + " 张表" + (filtered == 0 ? "" : "，其中 " + filtered + " 张按条件读取"));
    }
    
    /**
     * 刷新风险提示：清空目标表 / 忽略自增ID 的组合后果在这里明示
     */
    private void refreshState() {
        StringBuilder warn = new StringBuilder();
        if (truncateCheck.isSelected()) {
            warn.append("同步前将清空目标表，目标表现有数据会被删除");
        }
        if (ignoreAutoCheck.isSelected()) {
            if (!warn.isEmpty()) {
                warn.append("；");
            }
            warn.append(truncateCheck.isSelected() ? "忽略自增ID：自增列由目标库生成" : "忽略自增ID 且未清空目标表，重复同步可能追加数据");
        }
        if (filterCheck.isSelected() && countFilteredTables() == 0) {
            if (!warn.isEmpty()) {
                warn.append("；");
            }
            warn.append("已勾选源数据条件筛选，但还没有任何条件");
        }
        warnLabel.setText(warn.isEmpty() ? " " : warn.toString());
    }
    
    private void setRuleState(String text, Color color) {
        ruleStateLabel.setText(text);
        ruleStateLabel.setForeground(color);
    }
    
    // ────────── 确认 ──────────
    
    private void confirm() {
        // 条件不完整时先定位到出错表，避免把半条条件带进同步（未勾选筛选时条件不生效，不校验）
        if (filterCheck.isSelected()) {
            String error = filterPanel.validateConditions();
            if (error != null) {
                onFilterChanged();
                JOptionPane.showMessageDialog(this, error, "条件不完整", JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        filters = filterPanel.getConditions();
        if (!checkBeforeConfirm()) {
            return;
        }
        confirmed = true;
        dispose();
    }
    
    /**
     * 确认前的软校验：筛选勾选但无条件的二次确认、清空目标表的二次确认
     */
    private boolean checkBeforeConfirm() {
        if (filterCheck.isSelected() && countFilteredTables() == 0) {
            int choice = JOptionPane.showConfirmDialog(this, "已勾选「源数据条件筛选」但还没有设置任何条件，是否按整表同步？", "提示",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.OK_OPTION) {
                return false;
            }
            filterCheck.setSelected(false);
            refreshFilterSummary();
            refreshTableRows();
            refreshState();
        }
        if (truncateCheck.isSelected()) {
            int choice = JOptionPane.showConfirmDialog(this, "「同步前先清空目标表」已勾选，目标表现有数据将被删除。确认继续？", "确认清空",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            return choice == JOptionPane.OK_OPTION;
        }
        return true;
    }
    
    private static Map<String, List<FilterCondition>> copyFilters(Map<String, List<FilterCondition>> source) {
        Map<String, List<FilterCondition>> copy = new LinkedHashMap<>();
        if (source == null) {
            return copy;
        }
        for (Map.Entry<String, List<FilterCondition>> entry : source.entrySet()) {
            List<FilterCondition> conditions = SourceFilterUtil.copyOf(entry.getValue());
            if (!conditions.isEmpty()) {
                copy.put(entry.getKey(), conditions);
            }
        }
        return copy;
    }
    
    /**
     * 模板保存回调：源/目标库与表等上下文由调用方（面板）在闭包里补全
     */
    public interface TemplateStore {
        
        /**
         * 保存（覆盖）一份命名模板
         *
         * @param name   模板名称
         * @param remark 模板备注（可为空串）
         * @param rule   本次确认的三项规则与筛选条件快照
         * @param tables 本次同步的表
         */
        boolean save(String name, String remark, RuleDraft rule, List<String> tables);
    }
    
    /**
     * 规则编辑结果：三项开关 + 筛选条件快照（条件为深拷贝，确认后不再随弹窗变化）
     */
    @Getter
    public static final class RuleDraft {
        
        private final boolean truncateBeforeSync;
        
        private final boolean ignoreAutoIncrement;
        
        private final boolean filterEnabled;
        
        private final Map<String, List<FilterCondition>> filters;
        
        public RuleDraft(boolean truncateBeforeSync, boolean ignoreAutoIncrement, boolean filterEnabled, Map<String, List<FilterCondition>> filters) {
            this.truncateBeforeSync = truncateBeforeSync;
            this.ignoreAutoIncrement = ignoreAutoIncrement;
            this.filterEnabled = filterEnabled;
            this.filters = copyFilters(filters);
        }
        
    }
}
