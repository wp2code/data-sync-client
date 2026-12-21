package com.omnikit.ui.datasync;

import com.omnikit.components.AbsJPanl;
import com.omnikit.components.ButtonFactory;
import com.omnikit.components.ChildLayoutPanel;
import com.omnikit.components.CustomTextField;
import com.omnikit.components.FullscreenJDialog;
import com.omnikit.components.LinkJLabel;
import com.omnikit.components.combobox.IconItem;
import com.omnikit.components.combobox.IconJComboBox;
import com.omnikit.core.DbConnector;
import com.omnikit.core.OmniKitService;
import com.omnikit.model.ConnectionWrapper;
import com.omnikit.model.DataSource;
import com.omnikit.model.DbType;
import com.omnikit.model.FilterCondition;
import com.omnikit.model.Script;
import com.omnikit.model.Side;
import com.omnikit.model.SyncTemplate;
import com.omnikit.ui.UiConstants;
import com.omnikit.util.ConfigUtil;
import com.omnikit.util.GlobalUtil;
import com.omnikit.util.IconUtil;
import com.omnikit.util.LogUtil;
import com.omnikit.util.SourceFilterUtil;
import java.awt.*;
import java.awt.event.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import lombok.extern.slf4j.Slf4j;

/**
 * 数据同步内容面板 — 源/目标库选择、连接管理、批量同步、DDL/INSERT 导出、表结构比较
 */
@Slf4j
            public class DataSyncPanel extends AbsJPanl {
    public static final String NAME = "sync";
    // ────────── 源库选择组件 ──────────
    private IconJComboBox srcConfigCombo;
    
    private JLabel srcInfoLabel;
    
    // ────────── 目标库选择组件 ──────────
    private IconJComboBox tgtConfigCombo;
    
    private JLabel tgtInfoLabel;
    
    // ────────── 数据库选择组件 ──────────
    private JComboBox<String> srcDbCombo;
    
    private JComboBox<String> tgtDbCombo;
    
    // ────────── 同步操作组件 ──────────
    private JComboBox<String> srcSyncSchemaCombo;
    
    private JPanel srcSyncTablePanel;
    
    private JComboBox<String> tgtSyncSchemaCombo;
    
    private JPanel tgtSyncTablePanel;
    
    private JButton syncButton;
    
    private LinkJLabel diffLink;
    
    /** 上次确认的同步规则：再次点「开始同步」时用它回显三项规则与筛选条件（仅本次会话） */
    private SyncConfirmDialog.RuleDraft lastRule;
    
    /** 上次确认规则所属的源作用域：作用域一变就不再套用，避免把别的库的规则带过来 */
    private String[] lastRuleScope;
    
    private JPanel srcSchemaPanel;
    
    private JPanel tgtSchemaPanel;
    
    private JLabel srcSchemaLabel;
    
    private JLabel tgtSchemaLabel;
    
    private JLabel srcTableLabel;
    
    // ────────── 当前连接 ──────────
    private volatile ConnectionWrapper srcConn;
    
    private volatile ConnectionWrapper tgtConn;
    
    private boolean suppressComboEvents = false; // 程序性刷新下拉时抑制事件
    
    // ────────── 服务 ──────────
    private final OmniKitService syncService = new OmniKitService();
    
    /** PostgreSQL SET search_path 串行执行器：单线程串行，避免快速切换 schema 时乱序及并发使用同一连接 */
    private final ExecutorService searchPathExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "set-search-path");
        thread.setDaemon(true);
        return thread;
    });
    
    /** 最近一次 schema 选择序号：用于丢弃已被新选择取代的 search_path 任务 */
    private volatile long searchPathSeq;
    
    /** DDL 生成进行中标记：防止异步化后连续点击重复发起 */
    private final AtomicBoolean ddlGenerating = new AtomicBoolean(false);
    
    /** 表结构比较进行中标记：防止异步化后连续点击重复发起 */
    private final AtomicBoolean structureComparing = new AtomicBoolean(false);
    
    /**
     * 宿主窗口（弹窗父级）
     */
    private final Frame ownerFrame;
    
    // ────────── 构造方法 ──────────
    
    public DataSyncPanel(Frame owner) {
        this.ownerFrame = owner;
        setLayout(new BorderLayout(0, 5));
        
        // 中间区域：源库 + 同步按钮 + 目标库，使用 GridBagLayout 等宽自适应
        JPanel centerPanel = new JPanel(new GridBagLayout());
        
        JPanel srcPanel = createDbSidePanel(Side.SOURCE);
        JPanel syncPanel = createSyncActionPanel();
        JPanel tgtPanel = createDbSidePanel(Side.TARGET);
        
        GridBagConstraints gbcCenter = new GridBagConstraints();
        gbcCenter.fill = GridBagConstraints.BOTH;
        gbcCenter.weighty = 1.0;
        gbcCenter.insets = new Insets(0, 0, 0, 0);
        
        gbcCenter.gridx = 0;
        gbcCenter.weightx = 1;
        centerPanel.add(srcPanel, gbcCenter);
        
        gbcCenter.gridx = 1;
        gbcCenter.weightx = 0;
        gbcCenter.insets = new Insets(0, 5, 0, 5);
        centerPanel.add(syncPanel, gbcCenter);
        
        gbcCenter.gridx = 2;
        gbcCenter.weightx = 1;
        gbcCenter.insets = new Insets(0, 0, 0, 0);
        centerPanel.add(tgtPanel, gbcCenter);
        
        add(centerPanel, BorderLayout.CENTER);
        add(createLogPanel(), BorderLayout.SOUTH);
    }
    
    // ────────── 左右两侧面板 ──────────
    
    /**
     * 创建源库或目标库的侧边面板，包含：数据源选择、Schema（单选）、表（多选）、刷新连接
     */
    private JPanel createDbSidePanel(Side side) {
        String title = side == Side.SOURCE ? "源数据库 (Source)" : "目标数据库 (Target)";
        Color accentColor = side == Side.SOURCE ? UiConstants.COLOR_SOURCE : UiConstants.COLOR_SUCCESS; // 源=蓝紫, 目标=绿
        JPanel sourcePanel = new JPanel(new BorderLayout(5, 5));
        TitledBorder titledBorder = BorderFactory.createTitledBorder(title);
        titledBorder.setTitleColor(accentColor);
        titledBorder.setTitleFont(UiConstants.FONT_SANS_BOLD_14);
        sourcePanel.setBorder(BorderFactory.createCompoundBorder(titledBorder, new EmptyBorder(6, 8, 6, 8)));
        // ── 标签固定宽度 ──
        Dimension labelDim = new Dimension(55, 25);
        // ── 数据源选择行 ──
        JPanel configRow = new JPanel(new BorderLayout(5, 0));
        JLabel configLabel = new JLabel("数据源:", SwingConstants.RIGHT);
        configLabel.setFont(UiConstants.FONT_MONO_12);
        configLabel.setPreferredSize(labelDim);
        configRow.add(configLabel, BorderLayout.WEST);
        IconJComboBox configCombo = new IconJComboBox();
        configCombo.setFont(UiConstants.FONT_MONO_12);
        configRow.add(configCombo, BorderLayout.CENTER);
        
        // ── 数据库选择行（单选）──
        JPanel dbRow = new JPanel(new BorderLayout(5, 0));
        JLabel dbLabel = new JLabel("数据库:", SwingConstants.RIGHT);
        dbLabel.setFont(UiConstants.FONT_MONO_12);
        dbLabel.setPreferredSize(labelDim);
        dbRow.add(dbLabel, BorderLayout.WEST);
        JComboBox<String> dbCombo = new JComboBox<>(new String[] {UiConstants.PLACEHOLDER_SELECT_DATABASE});
        dbCombo.setEditable(false); // 仅单选，不允许编辑
        dbCombo.setFont(UiConstants.FONT_MONO_12);
        dbCombo.setEnabled(false);
        dbRow.add(dbCombo, BorderLayout.CENTER);
        
        // ── Schema / 超级表 选择行（单选）──
        JPanel schemaRow = new JPanel(new BorderLayout(5, 0));
        JLabel schemaLabel = new JLabel("模式:", SwingConstants.RIGHT);
        schemaLabel.setFont(UiConstants.FONT_MONO_12);
        schemaLabel.setPreferredSize(labelDim);
        schemaRow.add(schemaLabel, BorderLayout.WEST);
        JComboBox<String> schemaCombo = new JComboBox<>(new String[] {UiConstants.PLACEHOLDER_CONNECT_FIRST});
        schemaCombo.setEditable(false); // 仅单选，不允许编辑
        schemaCombo.setFont(UiConstants.FONT_MONO_12);
        schemaRow.add(schemaCombo, BorderLayout.CENTER);
        // ── 连接状态标签 ──
        JLabel infoLabel = new JLabel(UiConstants.PLACEHOLDER_SELECT_SOURCE, SwingConstants.CENTER);
        infoLabel.setIcon(null);
        infoLabel.setFont(UiConstants.FONT_MONO_12);
        infoLabel.setForeground(Color.GRAY);
        infoLabel.setBorder(new EmptyBorder(4, 0, 2, 0));
        // ── 按钮行 ──
        final JPanel btnRow = new ChildLayoutPanel();
        JPanel tableRow = null;
        JPanel selectRow = null;
        JPanel tableCheckPanel = null;
        if (side == Side.SOURCE) {
            selectRow = new ChildLayoutPanel();
            JButton selectAllTablesBtn = ButtonFactory.createToolbar("全选");
            JButton deselectTablesBtn = ButtonFactory.createToolbar("取消全选");
            // ── 表筛选框──
            final JTextField searchText = new CustomTextField("输入关键字过滤表");
            searchText.setPreferredSize(new Dimension(150, 25));
            selectRow.add(searchText);
            selectRow.add(deselectTablesBtn);
            selectRow.add(selectAllTablesBtn);
            // ── 表选择行（复选框多选）──
            tableRow = new JPanel(new BorderLayout(5, 0));
            srcTableLabel = new JLabel("表:", SwingConstants.RIGHT);
            srcTableLabel.setFont(UiConstants.FONT_MONO_12);
            srcTableLabel.setPreferredSize(labelDim);
            tableRow.add(srcTableLabel, BorderLayout.WEST);
            // 使用 JPanel + JCheckBox 实现复选框多选
            tableCheckPanel = new JPanel();
            tableCheckPanel.setLayout(new BoxLayout(tableCheckPanel, BoxLayout.Y_AXIS));
            JScrollPane tableScrollPane = new JScrollPane(tableCheckPanel);
            tableScrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
            tableRow.add(tableScrollPane, BorderLayout.CENTER);
            final JPanel finalTableCheckPanelForExport = tableCheckPanel;
            searchText.getDocument().addDocumentListener(new DocumentListener() {
                @Override
                public void insertUpdate(DocumentEvent e) {
                    filterTables(searchText, finalTableCheckPanelForExport);
                }
                
                @Override
                public void removeUpdate(DocumentEvent e) {
                    filterTables(searchText, finalTableCheckPanelForExport);
                }
                
                @Override
                public void changedUpdate(DocumentEvent e) {
                    filterTables(searchText, finalTableCheckPanelForExport);
                }
            });
            final JButton exportScriptBtn = ButtonFactory.createToolbar("表 DDL");
            exportScriptBtn.addActionListener(e -> DataSyncPanel.this.showStructureScript(finalTableCheckPanelForExport));
            btnRow.add(exportScriptBtn);
            final JButton exportBtn = ButtonFactory.createToolbar("导出数据 SQL");
            exportBtn.addActionListener(e -> DataSyncPanel.this.exportInsertScript(finalTableCheckPanelForExport));
            selectAllTablesBtn.addActionListener(e -> selectAllTables(finalTableCheckPanelForExport));
            deselectTablesBtn.addActionListener(e -> clearTableSelection(finalTableCheckPanelForExport));
            btnRow.add(exportBtn);
        }
        JButton refreshBtn = ButtonFactory.createToolbar("刷新连接");
        refreshBtn.addActionListener(e -> refreshConnection(side, infoLabel));
        btnRow.add(refreshBtn);
        // ── 组装面板：使用 GridBagLayout 让下拉框宽度一致 ──
        JPanel formPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(0, 0, 5, 0);
        gbc.gridx = 0;
        gbc.weightx = 1.0;
        gbc.gridy = 0;
        formPanel.add(configRow, gbc);
        gbc.gridy = 1;
        formPanel.add(dbRow, gbc);
        gbc.gridy = 2;
        formPanel.add(schemaRow, gbc);
        gbc.fill = GridBagConstraints.BOTH;
        if (selectRow != null) {
            gbc.gridy = 3;
            gbc.weighty = 0; // 表列表行占用剩余垂直空间
            formPanel.add(selectRow, gbc);
        }
        if (tableRow != null) {
            gbc.gridy = 4;
            gbc.weighty = 1.0; // 表列表行占用剩余垂直空间
            formPanel.add(tableRow, gbc);
        }
        gbc.gridy = side == Side.SOURCE ? 5 : 4;
        gbc.weighty = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        formPanel.add(btnRow, gbc);
        
        sourcePanel.add(formPanel, BorderLayout.CENTER);
        sourcePanel.add(infoLabel, BorderLayout.SOUTH);
        
        // ── configCombo ActionListener ──
        configCombo.addActionListener(e -> {
            if (suppressComboEvents) {
                return;
            }
            Object sel = configCombo.getSelectedItem();
            // 获取显示文本（可能是 IconItem 或普通字符串）
            String selText = sel instanceof IconItem item ? item.text() : null;
            if (selText != null && !UiConstants.PLACEHOLDER_SELECT_SOURCE.equals(selText) && !UiConstants.PLACEHOLDER_NONE.equals(selText)
                    && !UiConstants.PLACEHOLDER_NO_MATCHING.equals(selText)) {
                DataSource ds = ConfigUtil.loadDataSourceByName(selText);
                final String srcDataSource = GlobalUtil.getSrcDataSource();
                if (ds != null && (srcDataSource == null || !srcDataSource.equals(ds.getSourceName()))) {
                    loadDatabasesForSide(side, ds);
                }
            } else {
                setInfoLabelIdle(infoLabel);
                dbCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_SELECT_DATABASE}));
                dbCombo.setEnabled(false);
                closeConnection(side, false);
            }
            if (side == Side.SOURCE) {
                onSourceConfigChanged();
            }
        });
        
        // ── 数据库 ItemListener ──
        dbCombo.addItemListener(e -> {
            if (e.getStateChange() == ItemEvent.SELECTED && !suppressComboEvents) {
                onDatabaseSelected(side);
            }
        });
        
        // ── Schema ItemListener ──
        schemaCombo.addItemListener(e -> {
            if (e.getStateChange() == ItemEvent.SELECTED) {
                onSchemaSelected(side);
            }
        });
        
        // ── 保存引用 ──
        if (side == Side.SOURCE) {
            srcConfigCombo = configCombo;
            srcInfoLabel = infoLabel;
            srcDbCombo = dbCombo;
            srcSyncSchemaCombo = schemaCombo;
            srcSyncTablePanel = tableCheckPanel;
            srcSchemaPanel = schemaRow;
            srcSchemaLabel = schemaLabel;
        } else {
            tgtConfigCombo = configCombo;
            tgtInfoLabel = infoLabel;
            tgtDbCombo = dbCombo;
            tgtSyncSchemaCombo = schemaCombo;
            tgtSyncTablePanel = tableCheckPanel;
            tgtSchemaPanel = schemaRow;
            tgtSchemaLabel = schemaLabel;
        }
        
        return sourcePanel;
    }
    
    private void filterTables(JTextField searchText, JPanel tableCheckPanel) {
        String keyword = searchText.getText().trim().toLowerCase();
        for (Component comp : tableCheckPanel.getComponents()) {
            if (comp instanceof JCheckBox) {
                JCheckBox cb = (JCheckBox) comp;
                boolean visible = keyword.isEmpty() || cb.getText().toLowerCase().contains(keyword);
                cb.setVisible(visible);
            }
        }
        tableCheckPanel.revalidate();
        tableCheckPanel.repaint();
    }
    
    /**
     * 弹出保存 SQL 文件对话框，未输入 .sql 后缀时自动补全。 用户取消时返回 null。
     */
    private static java.io.File promptSqlFileSave(Component parent, String dialogTitle, String defaultName) {
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setDialogTitle(dialogTitle);
        fileChooser.setSelectedFile(new java.io.File(defaultName));
        fileChooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("SQL 脚本文件 (*.sql)", "sql"));
        if (fileChooser.showSaveDialog(parent) != JFileChooser.APPROVE_OPTION) {
            return null;
        }
        java.io.File outputFile = fileChooser.getSelectedFile();
        if (!outputFile.getName().toLowerCase().endsWith(".sql")) {
            outputFile = new java.io.File(outputFile.getAbsolutePath() + ".sql");
        }
        return outputFile;
    }
    
    /**
     * 构建 SQL 脚本的文件头注释块（分隔线 + 标题 + 数据库信息 + 可选时间/表数量行）
     */
    private static String buildScriptHeader(String title, DataSource ds, String timeLine, Integer tableCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("-- ============================================\n");
        sb.append("-- ").append(title).append("\n");
        sb.append("-- 数据库: ").append(ds.getDbType().toUpperCase()).append(" | ").append(ds.getHost()).append(":").append(ds.getPort()).append("/")
                .append(ds.getDbName()).append("\n");
        if (timeLine != null) {
            sb.append(timeLine);
        }
        if (tableCount != null) {
            sb.append("-- 表数量: ").append(tableCount).append("\n");
        }
        sb.append("-- ============================================\n\n");
        return sb.toString();
    }
    // ────────── 自动连接 ──────────
    
    /**
     * 关闭指定端的旧连接
     */
    private void closeConnection(Side side, boolean isCloseWindow) {
        ConnectionWrapper oldConn = side == Side.SOURCE ? srcConn : tgtConn;
        if (oldConn != null) {
            String sideLabel = side.label();
            if (oldConn.getDataSource() != null) {
                sideLabel += "[" + oldConn.getDataSource().getSourceName() + "]";
            }
            appendLog(UiConstants.LOG_DISCONNECT + "正在关闭" + sideLabel + "连接…");
            final Connection oldConnection = oldConn.getConnection();
            if (side == Side.SOURCE) {
                srcConn = null;
                if (isCloseWindow) {
                    GlobalUtil.removeSrcDataSource();
                }
            } else {
                tgtConn = null;
                if (isCloseWindow) {
                    GlobalUtil.removeTargetDataSource();
                }
            }
            final String finalSideLabel = sideLabel;
            if (isCloseWindow) {
                // 应用退出路径：随后会执行 System.exit，必须同步关闭，否则守护线程来不及执行导致连接未释放
                DbConnector.closeQuietly(oldConnection);
                appendLog(UiConstants.LOG_DISCONNECT + finalSideLabel + "连接已关闭");
                return;
            }
            // 关闭 JDBC 连接可能因网络阻塞，放到后台线程避免卡住 EDT；关闭完成后再记录日志
            Thread closer = new Thread(() -> {
                DbConnector.closeQuietly(oldConnection);
                appendLog(UiConstants.LOG_DISCONNECT + finalSideLabel + "连接已关闭");
            }, "close-db-connection");
            closer.setDaemon(true);
            closer.start();
        }
    }
    
    /**
     * 应用退出时释放两侧连接（供主窗口关闭流程调用）
     */
    public void closeConnectionsForExit() {
        closeConnection(Side.SOURCE, true);
        closeConnection(Side.TARGET, true);
    }
    
    /**
     * 选中数据源后自动连接：先关闭旧连接，再建立新连接
     */
    private void doAutoConnect(DataSource ds, String title, Side side, JLabel infoLabel) {
        if (ds == null || !ds.isValid()) {
            return;
        }
        
        // 先关闭旧连接
        closeConnection(side, false);
        
        appendLog(UiConstants.LOG_CONNECT + "正在连接 " + title + "…");
        setInfoLabelConnecting(infoLabel);
        final ConnectThread connectThread = new ConnectThread(this, ds, infoLabel, side, false);
        connectThread.start();
    }
    
    // ────────── 连接状态标签 ──────────
    
    /**
     * 连接状态标签置为：未连接（灰）
     */
    private static void setInfoLabelIdle(JLabel infoLabel) {
        infoLabel.setIcon(null);
        infoLabel.setText(UiConstants.PLACEHOLDER_SELECT_SOURCE);
        infoLabel.setFont(UiConstants.FONT_SANS_11);
        infoLabel.setHorizontalAlignment(SwingConstants.CENTER);
        infoLabel.setForeground(Color.GRAY);
    }
    
    /**
     * 连接状态标签置为：连接中
     */
    private static void setInfoLabelConnecting(JLabel infoLabel) {
        infoLabel.setIcon(null);
        infoLabel.setText("连接中…");
        infoLabel.setFont(UiConstants.FONT_SANS_BOLD_14);
        infoLabel.setHorizontalAlignment(SwingConstants.CENTER);
        infoLabel.setForeground(UiConstants.COLOR_CONNECTING);
    }
    
    /**
     * 连接状态标签置为：连接失败
     */
    private static void setInfoLabelFailed(JLabel infoLabel) {
        infoLabel.setIcon(null);
        infoLabel.setText("连接失败");
        infoLabel.setFont(UiConstants.FONT_SANS_BOLD_14);
        infoLabel.setHorizontalAlignment(SwingConstants.CENTER);
        infoLabel.setForeground(UiConstants.COLOR_ERROR);
    }
    
    /**
     * 按数据库类型重置 Schema/超级表 下拉与表选择面板的占位状态
     */
    private void resetMetadataPanels(boolean isPg, boolean isTaos, JComboBox<String> schemaCombo, JPanel tablePanel) {
        if (isPg) {
            schemaCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_QUERYING}));
            setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_SELECT_SCHEMA);
        } else if (isTaos) {
            schemaCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_QUERYING}));
            setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_STABLE_FIRST);
        } else {
            schemaCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_CONNECT_FIRST}));
            setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_QUERYING);
        }
    }
    
    // ────────── 中间同步操作面板 ──────────
    
    private JPanel createSyncActionPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(new EmptyBorder(40, 15, 40, 15));
        
        // 同步图标/方向指示
        JLabel arrowLabel = new JLabel("→");
        arrowLabel.setFont(UiConstants.FONT_SANS_BOLD_100);
        arrowLabel.setForeground(UiConstants.COLOR_PRIMARY);
        arrowLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
        
        syncButton = ButtonFactory.createPrimary("开始同步");
        // 主操作按钮在中间面板需要更大字号以突出，再叠加一次 font 覆盖
        syncButton.setFont(UiConstants.FONT_SANS_BOLD_16);
        diffLink = new LinkJLabel("比较结构差异", null);
        diffLink.setAlignmentX(Component.CENTER_ALIGNMENT);
        diffLink.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                compareTableStructure();
            }
        });
        syncButton.setToolTipText("点此先确认本次同步的规则（清空目标表 / 忽略自增ID / 源数据筛选），确认后才开始同步");
        syncButton.setAlignmentX(Component.CENTER_ALIGNMENT);
        syncButton.addActionListener(e -> startSync());
        JButton templateSyncBtn = ButtonFactory.createSecondary("按模板同步");
        templateSyncBtn.setAlignmentX(Component.CENTER_ALIGNMENT);
        templateSyncBtn.setToolTipText("选择已保存的模板，直接按模板里的源库、目标库、表与规则同步，无需在主界面选择源数据库和目标数据库");
        templateSyncBtn.addActionListener(e -> syncByTemplate());
        
        panel.add(Box.createVerticalGlue());
        panel.add(arrowLabel);
        panel.add(Box.createRigidArea(new Dimension(0, 15)));
        // 「按模板同步」放在「开始同步」上面：已有模板时不必选源/目标库，可直接一键按模板同步
        panel.add(templateSyncBtn);
        panel.add(Box.createRigidArea(new Dimension(0, 10)));
        panel.add(syncButton);
        panel.add(Box.createRigidArea(new Dimension(0, 10)));
        panel.add(diffLink);
        panel.add(Box.createVerticalGlue());
        
        return panel;
    }
    
    // ────────── 源数据筛选 ──────────
    
    /**
     * 当前筛选作用域：源数据源 + 库 + schema。筛选只决定读取哪些行，因此与目标侧无关；源未选择时返回 null
     */
    private String[] currentFilterScope() {
        DataSource source = getSelectedSource(Side.SOURCE);
        if (source == null) {
            return null;
        }
        return new String[] {source.getSourceName(), comboScopeValue(srcDbCombo), nullToEmpty(getSelectedSchema(Side.SOURCE))};
    }
    
    /**
     * 打开确认弹窗时的初始规则：优先用本次会话上次确认的规则（含筛选条件）；
     * 没有时从空规则开始，条件不再从按表配置里回显
     */
    private SyncConfirmDialog.RuleDraft resolveInitialRule(String[] scope) {
        if (lastRule != null && Arrays.equals(scope, lastRuleScope)) {
            return lastRule;
        }
        return new SyncConfirmDialog.RuleDraft(false, false, false, new LinkedHashMap<>());
    }
    
    /**
     * 模板 → 弹窗规则快照（三项开关 + 筛选条件）
     */
    private static SyncConfirmDialog.RuleDraft toRuleDraft(SyncTemplate template) {
        return new SyncConfirmDialog.RuleDraft(template.isTruncateBeforeSync(), template.isIgnoreAutoIncrement(),
                template.isFilterEnabled(), template.getFilters());
    }
    
    /**
     * 保存同步模板：写入本地配置并输出日志
     *
     * @return 是否保存成功（弹窗据此显示保存状态）
     */
    private boolean saveSyncTemplate(SyncTemplate template) {
        if (!ConfigUtil.saveSyncTemplate(template)) {
            appendLog(UiConstants.LOG_ERROR + "同步模板「" + template.getName() + "」保存失败：未写入本地配置，请稍后重试");
            return false;
        }
        appendLog(UiConstants.LOG_SYNC + "已保存同步模板「" + template.getName() + "」"
                + (template.getRemark().isEmpty() ? "" : "（备注：" + template.getRemark() + "）") + "：源["
                + describeEndpoint(template.getSourceName(), template.getSourceDb(), template.getSourceSchema()) + "] → 目标["
                + describeEndpoint(template.getTargetName(), template.getTargetDb(), template.getTargetSchema()) + "]，共 "
                + template.getTables().size() + " 张表，" + describeTemplateRules(template));
        return true;
    }
    
    /**
     * 模板名称是否已存在（读取本地配置）：保存模板时用于重名校验，新增与编辑均不得与已有模板重名
     */
    private static boolean syncTemplateExists(String name) {
        Map<String, SyncTemplate> templates = ConfigUtil.loadSyncTemplates();
        return templates != null && templates.containsKey(name);
    }
    
    /**
     * 删除一份已保存的同步模板
     *
     * @return 是否删除成功
     */
    private boolean deleteSyncTemplate(String name) {
        if (!ConfigUtil.deleteSyncTemplate(name)) {
            appendLog(UiConstants.LOG_ERROR + "同步模板「" + name + "」删除失败");
            return false;
        }
        appendLog(UiConstants.LOG_SYNC + "已删除同步模板「" + name + "」");
        return true;
    }
    
    /**
     * 模板规则摘要：三项开关与筛选情况
     */
    private static String describeTemplateRules(SyncTemplate template) {
        return "清空目标表=" + (template.isTruncateBeforeSync() ? "是" : "否") + "，忽略自增ID="
                + (template.isIgnoreAutoIncrement() ? "是" : "否")
                + (template.isFilterEnabled() ? "，筛选=" + buildFilterText(template.getFilters()) : "，未启用筛选");
    }
    
    /**
     * 数据源/库/模式 的可读描述（用于日志与模板列表）
     */
    private static String describeEndpoint(String sourceName, String db, String schema) {
        StringBuilder text = new StringBuilder(sourceName == null ? "" : sourceName);
        if (db != null && !db.isBlank()) {
            text.append(" / ").append(db);
        }
        if (schema != null && !schema.isBlank()) {
            text.append(" / ").append(schema);
        }
        return text.toString();
    }
    
    /**
     * 生成“源表: 条件”的可读文本
     */
    private static String buildFilterText(Map<String, List<FilterCondition>> filters) {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, List<FilterCondition>> entry : filters.entrySet()) {
            String describe = SourceFilterUtil.describe(entry.getValue());
            if (describe.isEmpty()) {
                continue;
            }
            if (text.length() > 0) {
                text.append("，");
            }
            text.append(entry.getKey()).append(": ").append(describe);
        }
        return text.toString();
    }
    
    /**
     * 从下拉框取作用域值：占位提示（以“（”开头）视为未选择
     */
    private static String comboScopeValue(JComboBox<String> combo) {
        Object selected = combo == null ? null : combo.getSelectedItem();
        if (selected == null) {
            return "";
        }
        String value = selected.toString().trim();
        return value.startsWith("（") ? "" : value;
    }
    
    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
    
    // ────────── 日志面板 ──────────
    
    private JPanel createLogPanel() {
        JPanel panel = new JPanel(new BorderLayout(0, 5));
        panel.setBorder(BorderFactory.createCompoundBorder(new TitledBorder("运行日志"), new EmptyBorder(5, 12, 8, 12)));
        panel.setPreferredSize(new Dimension(850, 350));
        JScrollPane scrollPane = new JScrollPane(LogUtil.DATA_SYNC_UI_LOG_AREA);
        scrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_ALWAYS);
        panel.add(scrollPane, BorderLayout.CENTER);
        LogUtil.attachClearPopupMenu(LogUtil.DATA_SYNC_UI_LOG_AREA);
        return panel;
    }
    
    // ────────── 配置下拉刷新 ──────────
    
    public void refreshConfigCombos() {
        suppressComboEvents = true;
        try {
            refreshSingleCombo(srcConfigCombo, null, null);
            // 目标库根据源库类型过滤，同时排除和源库同名的配置
            String srcType = getSelectedSourceDbType();
            DataSource srcDs = getSelectedSource(Side.SOURCE);
            String excludeName = srcDs != null ? srcDs.getSourceName() : null;
            refreshSingleCombo(tgtConfigCombo, srcType, excludeName);
        } finally {
            suppressComboEvents = false;
        }
    }
    
    private void refreshSingleCombo(IconJComboBox combo, String filterDbType, String excludeName) {
        String selected = combo.getSelectedItem() != null ? combo.getSelectedItem().text() : null;
        combo.removeAllItems();
        // 始终在第一项添加提示（不带图标）
        combo.addItem(new IconItem(null, UiConstants.PLACEHOLDER_SELECT_SOURCE));
        List<String> names = ConfigUtil.loadAllSourceNames();
        List<String> filtered = new ArrayList<>();
        for (String name : names) {
            // 排除指定名称
            if (excludeName != null && excludeName.equals(name)) {
                continue;
            }
            if (filterDbType == null) {
                filtered.add(name);
            } else {
                DataSource ds = ConfigUtil.loadDataSourceByName(name);
                if (ds != null && filterDbType.equalsIgnoreCase(ds.getDbType())) {
                    filtered.add(name);
                }
            }
        }
        if (filtered.isEmpty()) {
            combo.addItem(new IconItem(null, filterDbType != null ? UiConstants.PLACEHOLDER_NO_MATCHING : UiConstants.PLACEHOLDER_NONE));
        } else {
            for (String name : filtered) {
                DataSource ds = ConfigUtil.loadDataSourceByName(name);
                DbType dbType = ds != null ? ds.getDbTypeEnum() : DbType.MYSQL;
                combo.addItem(new IconItem(IconUtil.getDbTypeIcon(dbType), name));
            }
        }
        // 尝试恢复之前的选中项（被排除的项不能恢复），否则选中提示项
        if (selected != null && !selected.equals(excludeName) && !UiConstants.PLACEHOLDER_SELECT_SOURCE.equals(selected)
                && !UiConstants.PLACEHOLDER_NONE.equals(selected) && !UiConstants.PLACEHOLDER_NO_MATCHING.equals(selected)) {
            combo.setSelectedItem(new IconItem(null, selected));
        } else {
            combo.setSelectedItem(new IconItem(null, UiConstants.PLACEHOLDER_SELECT_SOURCE));
        }
    }
    
    // ────────── 获取选中数据源 ──────────
    
    private DataSource getSelectedSource(Side side) {
        IconJComboBox combo = side == Side.SOURCE ? srcConfigCombo : tgtConfigCombo;
        Object sel = combo.getSelectedItem();
        String selText = sel instanceof IconItem item ? item.text() : null;
        if (sel == null || UiConstants.PLACEHOLDER_SELECT_SOURCE.equals(sel.toString()) || UiConstants.PLACEHOLDER_NONE.equals(sel.toString())
                || UiConstants.PLACEHOLDER_NO_MATCHING.equals(selText)) {
            return null;
        }
        return ConfigUtil.loadDataSourceByName(selText);
    }
    
    /**
     * 获取当前源库的数据库类型（mysql / postgresql），未选择时返回 null
     */
    private String getSelectedSourceDbType() {
        DataSource ds = getSelectedSource(Side.SOURCE);
        return ds != null ? ds.getDbType() : null;
    }
    
    /**
     * 源库配置变更时的联动处理： 1. MySQL 隐藏 Schema 行，PostgreSQL 显示 2. 过滤目标库下拉只显示同类型配置
     */
    private void onSourceConfigChanged() {
        String srcType = getSelectedSourceDbType();
        DbType srcDbType = DbType.fromString(srcType);
        boolean isPostgres = srcDbType == DbType.POSTGRESQL;
        boolean isTaos = srcDbType == DbType.TAOS;
        // 显示/隐藏 Schema 行（PostgreSQL 显示模式，TDengine 显示超级表）
        boolean showSchemaRow = isPostgres || isTaos;
        srcSchemaPanel.setVisible(showSchemaRow);
        tgtSchemaPanel.setVisible(showSchemaRow);
        srcSchemaLabel.setText(isTaos ? "超级表:" : "模式:");
        tgtSchemaLabel.setText(isTaos ? "超级表:" : "模式:");
        srcTableLabel.setText(isTaos ? "子表:" : "表:");
        
        // 过滤目标库下拉：同类型 + 排除与源库同名
        DataSource srcDs = getSelectedSource(Side.SOURCE);
        String excludeName = srcDs != null ? srcDs.getSourceName() : null;
        suppressComboEvents = true;
        try {
            refreshSingleCombo(tgtConfigCombo, srcType, excludeName);
        } finally {
            suppressComboEvents = false;
        }
        
        // 切换源库后，若目标库已失效（被过滤或类型不匹配），重置目标侧
        boolean tgtValid = getSelectedSource(Side.TARGET) != null;
        if (!tgtValid) {
            closeConnection(Side.TARGET, false);
            tgtInfoLabel.setIcon(null);
            tgtInfoLabel.setText(UiConstants.PLACEHOLDER_SELECT_SOURCE);
            tgtInfoLabel.setFont(UiConstants.FONT_SANS_11);
            tgtInfoLabel.setHorizontalAlignment(SwingConstants.CENTER);
            tgtInfoLabel.setForeground(Color.GRAY);
            tgtDbCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_SELECT_DATABASE}));
            tgtDbCombo.setEnabled(false);
            tgtSyncSchemaCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_CONNECT_FIRST}));
            setTableCheckItems(tgtSyncTablePanel, UiConstants.PLACEHOLDER_CONNECT_FIRST);
        }
        
        // 清空源库同步面板
        if (!isPostgres) {
            srcSyncSchemaCombo.setSelectedItem("");
        }
        String tableHint = isPostgres ? UiConstants.PLACEHOLDER_SELECT_SCHEMA
                : (isTaos ? UiConstants.PLACEHOLDER_STABLE_FIRST : UiConstants.PLACEHOLDER_CONNECT_FIRST);
        setTableCheckItems(srcSyncTablePanel, tableHint);
        // 目标库仍有效时，同步清空目标库面板
        if (tgtValid) {
            if (!isPostgres) {
                tgtSyncSchemaCombo.setSelectedItem("");
            }
            setTableCheckItems(tgtSyncTablePanel, tableHint);
        }
        // 切换数据源后作用域已变（规则与筛选都在确认弹窗里按作用域重新读取）
    }
    
    // ────────── Database → Schema → Table 联动 ──────────
    
    /**
     * 加载指定数据源可用的数据库列表到下拉框，默认选中数据源配置中保存的数据库。
     */
    private void loadDatabasesForSide(Side side, DataSource ds) {
        JComboBox<String> dbCombo = side == Side.SOURCE ? srcDbCombo : tgtDbCombo;
        JComboBox<String> schemaCombo = side == Side.SOURCE ? srcSyncSchemaCombo : tgtSyncSchemaCombo;
        JPanel tablePanel = side == Side.SOURCE ? srcSyncTablePanel : tgtSyncTablePanel;
        
        suppressComboEvents = true;
        try {
            dbCombo.setEnabled(false);
            dbCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_QUERYING}));
            schemaCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_CONNECT_FIRST}));
            setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_CONNECT_FIRST);
        } finally {
            suppressComboEvents = false;
        }
        
        new Thread(() -> {
            List<String> databases = DbConnector.fetchDatabases(ds);
            SwingUtilities.invokeLater(() -> {
                suppressComboEvents = true;
                try {
                    dbCombo.setEnabled(true);
                    DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>();
                    model.addElement(UiConstants.PLACEHOLDER_SELECT_DATABASE);
                    for (String db : databases) {
                        model.addElement(db);
                    }
                    dbCombo.setModel(model);
                    
                    String defaultDb = ds.getDbName();
                    int selectedIndex = 0;
                    if (defaultDb != null) {
                        for (int i = 0; i < dbCombo.getItemCount(); i++) {
                            if (defaultDb.equals(dbCombo.getItemAt(i))) {
                                selectedIndex = i;
                                break;
                            }
                        }
                    }
                    if (selectedIndex == 0 && dbCombo.getItemCount() > 1) {
                        selectedIndex = 1;
                    }
                    dbCombo.setSelectedIndex(selectedIndex);
                } finally {
                    suppressComboEvents = false;
                }
                if (dbCombo.getSelectedIndex() > 0) {
                    onDatabaseSelected(side);
                }
            });
        }).start();
    }
    
    /**
     * 数据库选择变更时：更新当前数据源的 dbName，关闭旧连接并重新连接，然后加载 Schema/表。
     */
    private void onDatabaseSelected(Side side) {
        JComboBox<String> dbCombo = side == Side.SOURCE ? srcDbCombo : tgtDbCombo;
        JComboBox<String> schemaCombo = side == Side.SOURCE ? srcSyncSchemaCombo : tgtSyncSchemaCombo;
        JPanel tablePanel = side == Side.SOURCE ? srcSyncTablePanel : tgtSyncTablePanel;
        JLabel infoLabel = side == Side.SOURCE ? srcInfoLabel : tgtInfoLabel;
        
        Object sel = dbCombo.getSelectedItem();
        if (sel == null) {
            return;
        }
        String dbName = sel.toString().trim();
        if (dbName.isEmpty() || dbName.startsWith("（")) {
            schemaCombo.setModel(new DefaultComboBoxModel<>(new String[] {UiConstants.PLACEHOLDER_CONNECT_FIRST}));
            setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_CONNECT_FIRST);
            closeConnection(side, false);
            return;
        }
        
        DataSource ds = getSelectedSource(side);
        if (ds == null) {
            return;
        }
        ds.setDbName(dbName);
        
        String title = side == Side.SOURCE ? "源数据库 (Source)" : "目标数据库 (Target)";
        closeConnection(side, false);
        doAutoConnect(ds, title, side, infoLabel);
    }
    
    private void applySelectedDatabase(DataSource ds, Side side) {
        if (ds == null) {
            return;
        }
        JComboBox<String> dbCombo = side == Side.SOURCE ? srcDbCombo : tgtDbCombo;
        Object dbSel = dbCombo.getSelectedItem();
        if (dbSel != null) {
            String dbName = dbSel.toString().trim();
            if (!dbName.isEmpty() && !dbName.startsWith("（")) {
                ds.setDbName(dbName);
            }
        }
    }
    
    private void onSchemaSelected(Side side) {
        JComboBox<String> schemaCombo = side == Side.SOURCE ? srcSyncSchemaCombo : tgtSyncSchemaCombo;
        JPanel tablePanel = side == Side.SOURCE ? srcSyncTablePanel : tgtSyncTablePanel;
        Object sel = schemaCombo.getSelectedItem();
        if (sel == null) {
            return;
        }
        String schema = sel.toString().trim();
        DataSource ds = getSelectedSource(side);
        if (ds == null) {
            return;
        }
        boolean isTaos = ds.getDbTypeEnum() == DbType.TAOS;
        if (schema.isEmpty() || schema.startsWith("（")) {
            // 未选中有效 Schema/超级表，清空表列表
            setTableCheckItems(tablePanel, isTaos ? UiConstants.PLACEHOLDER_STABLE_FIRST : UiConstants.PLACEHOLDER_SELECT_SCHEMA);
            return;
        }
        // TAOS: schema 字段复用为超级表名，供 fetchTables 列出子表
        ds.setSchema(schema);
        
        // 切换已有连接的 search_path，确保后续查询使用用户选中的 schema
        ConnectionWrapper connWrapper = side == Side.SOURCE ? srcConn : tgtConn;
        if (connWrapper != null && connWrapper.getConnection() != null && ds.isPostgresql()) {
            // SET search_path 需要一次 JDBC 往返，放到单线程执行器串行执行避免阻塞 EDT，并丢弃过期的选择任务
            final long seq = ++searchPathSeq;
            final ConnectionWrapper finalWrapper = connWrapper;
            final String finalSchema = schema;
            searchPathExecutor.submit(() -> {
                if (seq != searchPathSeq) {
                    return; // 已被更新的 schema 选择取代
                }
                try (Statement stmt = finalWrapper.getConnection().createStatement()) {
                    stmt.execute("SET search_path TO " + finalSchema + ", public");
                } catch (Exception ignored) {
                    // 忽略 SET 失败
                }
            });
        }
        
        fetchTablesInBackground(tablePanel, ds, schema);
    }
    
    private void fetchTablesInBackground(JPanel tablePanel, DataSource ds, String schema) {
        setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_QUERYING);
        new Thread(() -> {
            List<String> tables = DbConnector.fetchTables(ds, schema);
            SwingUtilities.invokeLater(() -> {
                if (tables.isEmpty()) {
                    setTableCheckItems(tablePanel, UiConstants.PLACEHOLDER_NO_TABLES);
                } else {
                    setTableCheckItems(tablePanel, tables.toArray(new String[0]));
                }
            });
        }).start();
    }
    
    /**
     * 选中表的 CREATE TABLE DDL（结构SQL），先弹窗预览，支持一键复制和导出到文件
     */
    private void showStructureScript(JPanel tablePanel) {
        List<String> checkedTables = GlobalUtil.getCheckedTables(tablePanel);
        if (checkedTables.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先勾选表", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        
        DataSource ds = getSelectedSource(Side.SOURCE);
        applySelectedDatabase(ds, Side.SOURCE);
        if (ds == null || !ds.isValid()) {
            JOptionPane.showMessageDialog(this, "请先选择并连接源数据库", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        ConnectionWrapper wrapper = srcConn;
        if (wrapper == null || wrapper.getConnection() == null) {
            JOptionPane.showMessageDialog(this, "源数据库未连接，请先连接", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        // 设置 Schema（PostgreSQL）
        boolean isPg = ds.isPostgresql();
        String schema = null;
        if (isPg) {
            Object schemaObj = srcSyncSchemaCombo.getSelectedItem();
            if (schemaObj == null || schemaObj.toString().startsWith("（")) {
                JOptionPane.showMessageDialog(this, "请先选择 Schema", "提示", JOptionPane.WARNING_MESSAGE);
                return;
            }
            schema = schemaObj.toString().trim();
        }
        
        if (!ddlGenerating.compareAndSet(false, true)) {
            appendLog(UiConstants.LOG_DDL + "DDL 正在生成中，请稍候…");
            return;
        }
        appendLog(UiConstants.LOG_DDL + "正在生成 " + checkedTables.size() + " 个表的 DDL…");
        
        final DataSource finalDs = ds;
        final String finalSchema = schema;
        // 生成 DDL 需要逐表查询数据库元数据，放到后台线程执行，避免阻塞 EDT
        Thread worker = new Thread(() -> {
            try {
                StringBuilder allDdl = new StringBuilder();
                allDdl.append(buildScriptHeader("OmniKit 表结构 DDL 脚本", finalDs, null, checkedTables.size()));
                allDdl.append("SET FOREIGN_KEY_CHECKS = 0;\n\n");
                
                int successCount = 0;
                for (String tableName : checkedTables) {
                    String ddl = syncService.generateCreateTableDDL(finalDs, tableName, finalSchema);
                    allDdl.append(ddl);
                    if (!ddl.startsWith("-- [ERROR]")) {
                        successCount++;
                    }
                }
                
                allDdl.append("SET FOREIGN_KEY_CHECKS = 1;\n");
                
                final int finalSuccessCount = successCount;
                final String finalDdl = allDdl.toString();
                SwingUtilities.invokeLater(() -> {
                    ddlGenerating.set(false);
                    appendLog(LogUtil.success(
                            LogUtil.logTime() + UiConstants.LOG_DDL + "DDL 生成完成，共 " + finalSuccessCount + "/" + checkedTables.size() + " 个表"));
                    showDdlPreviewDialog(finalDdl, finalDs, finalSchema, checkedTables);
                });
            } catch (Throwable t) {
                log.error("生成表结构 DDL 失败", t);
                SwingUtilities.invokeLater(() -> {
                    ddlGenerating.set(false);
                    appendLog(LogUtil.failed(LogUtil.logTime() + UiConstants.LOG_DDL + "DDL 生成失败: " + t.getMessage()));
                    JOptionPane.showMessageDialog(this, "生成 DDL 失败: " + t.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "ddl-generate");
        worker.setDaemon(true);
        worker.start();
    }
    
    /**
     * 弹出 DDL 预览对话框，支持一键复制和导出 SQL 文件
     */
    private void showDdlPreviewDialog(String ddl, DataSource ds, String schema, List<String> tableNames) {
        FullscreenJDialog ddlDialog = new FullscreenJDialog("DDL", ownerFrame,
                "表结构 DDL 预览 — " + ds.getDbType().toUpperCase() + " | " + ds.getHost() + ":" + ds.getPort() + "/" + ds.getDbName(), false, 780,
                600);
        ddlDialog.setLocationRelativeTo(ownerFrame);
        
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(12, 12, 12, 12));
        
        // ── 标题 ──
        JLabel titleLabel = new JLabel("共 " + tableNames.size() + " 个表: " + String.join(", ", tableNames));
        titleLabel.setFont(UiConstants.FONT_SANS_12_BOLD);
        mainPanel.add(titleLabel, BorderLayout.NORTH);
        
        // ── DDL 文本区域 ──
        JTextArea textArea = new JTextArea(ddl);
        textArea.setEditable(false);
        textArea.setFont(UiConstants.FONT_MONO_12);
        textArea.setTabSize(4);
        textArea.setCaretPosition(0);
        JScrollPane scrollPane = new JScrollPane(textArea);
        scrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        scrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        mainPanel.add(scrollPane, BorderLayout.CENTER);
        
        // ── 按钮栏 ──
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        JButton saveBtn = ButtonFactory.createPrimary("保存脚本");
        saveBtn.addActionListener(e -> saveScript(textArea.getText().trim(), ds.getDbType()));
        JButton copyBtn = ButtonFactory.createSecondary("一键复制");
        copyBtn.addActionListener(e -> {
            textArea.selectAll();
            textArea.copy();
            textArea.setCaretPosition(0);
            JOptionPane.showMessageDialog(ddlDialog, "DDL 已复制到剪贴板", "提示", JOptionPane.INFORMATION_MESSAGE);
        });
        
        JButton exportBtn = ButtonFactory.createSecondary("导出 SQL 文件");
        exportBtn.addActionListener(e -> {
            String defaultName = (tableNames.size() == 1 ? tableNames.get(0) : ds.getDbName()) + "_structure.sql";
            java.io.File outputFile = promptSqlFileSave(ddlDialog, "导出表结构 SQL 文件", defaultName);
            if (outputFile == null) {
                return;
            }
            try (java.io.BufferedWriter writer = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(new java.io.FileOutputStream(outputFile), java.nio.charset.StandardCharsets.UTF_8))) {
                writer.write(ddl);
                JOptionPane.showMessageDialog(ddlDialog, "导出成功！\n保存至: " + outputFile.getAbsolutePath(), "导出完成",
                        JOptionPane.INFORMATION_MESSAGE);
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(ddlDialog, "导出失败: " + ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
            }
        });
        JButton closeBtn = ButtonFactory.createSecondary("关闭");
        closeBtn.addActionListener(e -> ddlDialog.dispose());
        btnPanel.add(saveBtn);
        btnPanel.add(copyBtn);
        btnPanel.add(exportBtn);
        btnPanel.add(closeBtn);
        mainPanel.add(btnPanel, BorderLayout.SOUTH);
        ddlDialog.setContentPane(mainPanel);
        ddlDialog.setVisible(true);
    }
    
    /**
     * 设置复选框面板的内容。单字符串参数显示为提示标签，字符串数组则显示为复选框列表。
     */
    private void setTableCheckItems(JPanel panel, String... items) {
        if (panel == null) {
            return;
        }
        panel.removeAll();
        if (items.length == 1 && items[0] != null && items[0].startsWith("（")) {
            // 提示文字
            JLabel hint = new JLabel(items[0], SwingConstants.CENTER);
            hint.setFont(UiConstants.FONT_SANS_12);
            hint.setForeground(Color.GRAY);
            panel.add(hint);
        } else {
            for (String item : items) {
                JCheckBox checkBox = new JCheckBox(item);
                checkBox.setFont(UiConstants.FONT_SANS_12);
                panel.add(checkBox);
            }
        }
        panel.revalidate();
        panel.repaint();
    }
    
    private void saveScript(String context, String dbType) {
        JTextField nameFieldInput = new JTextField();
        JTextArea remarkInput = new JTextArea(5, 10);
        remarkInput.setWrapStyleWord(true);
        remarkInput.setLineWrap(true);
        JScrollPane scrollPane = new JScrollPane(remarkInput);
        Object[] message = {"脚本名称:", nameFieldInput, "备注:", scrollPane};
        int option = JOptionPane.showConfirmDialog(this, message, "保存脚本", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (option != JOptionPane.OK_OPTION) {
            return;
        }
        String name = nameFieldInput.getText().trim();
        if (name.isEmpty()) {
            JOptionPane.showMessageDialog(this, "脚本名称不能为空", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (ConfigUtil.loadScriptByName(name) != null) {
            JOptionPane.showMessageDialog(this, "已存在同名脚本，请重新命名", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        Script script = new Script(name, context);
        script.setDbType(DbType.fromString(dbType));
        script.setRemark(remarkInput.getText().trim());
        if (!ConfigUtil.saveScript(script)) {
            JOptionPane.showMessageDialog(this, "保存脚本失败", "错误", JOptionPane.ERROR_MESSAGE);
        } else {
            JOptionPane.showMessageDialog(this, "保存脚本成功！可到脚本管理查看", "成功", JOptionPane.INFORMATION_MESSAGE, IconUtil.success());
        }
    }
    
    /**
     * 全选面板中所有复选框。
     */
    private void selectAllTables(JPanel panel) {
        for (Component comp : panel.getComponents()) {
            if (comp instanceof JCheckBox) {
                ((JCheckBox) comp).setSelected(true);
            }
        }
    }
    
    /**
     * 取消面板中所有复选框的选中状态。
     */
    private void clearTableSelection(JPanel panel) {
        for (Component comp : panel.getComponents()) {
            if (comp instanceof JCheckBox) {
                ((JCheckBox) comp).setSelected(false);
            }
        }
    }
    
    
    /**
     * 导出选中表的 INSERT SQL 脚本到 .sql 文件，支持选择指定列
     */
    private void exportInsertScript(JPanel tablePanel) {
        List<String> checkedTables = GlobalUtil.getCheckedTables(tablePanel);
        if (checkedTables.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先勾选需要导出的表", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        
        DataSource ds = getSelectedSource(Side.SOURCE);
        applySelectedDatabase(ds, Side.SOURCE);
        if (ds == null || !ds.isValid()) {
            JOptionPane.showMessageDialog(this, "请先选择并连接源数据库", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        // 检查连接是否可用
        ConnectionWrapper wrapper = srcConn;
        if (wrapper == null || wrapper.getConnection() == null) {
            JOptionPane.showMessageDialog(this, "源数据库未连接，请先连接", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        // 设置 Schema（PostgreSQL）
        boolean isPg = ds.isPostgresql();
        if (isPg) {
            Object schemaObj = srcSyncSchemaCombo.getSelectedItem();
            if (schemaObj == null || schemaObj.toString().startsWith("（")) {
                JOptionPane.showMessageDialog(this, "请先选择 Schema", "提示", JOptionPane.WARNING_MESSAGE);
                return;
            }
            ds.setSchema(schemaObj.toString().trim());
        }
        
        // ── 列选择对话框（按表区分）──
        Map<String, List<String>> tableColumnMap = showColumnSelectionDialog(ds, checkedTables);
        if (tableColumnMap == null) {
            return; // 用户取消
        }
        
        // 选择保存路径
        String defaultName = checkedTables.size() == 1 ? checkedTables.get(0) + ".sql" : ds.getDbName() + "_export.sql";
        java.io.File outputFile = promptSqlFileSave(this, "导出 INSERT SQL 脚本", defaultName);
        if (outputFile == null) {
            return;
        }
        
        final java.io.File finalFile = outputFile;
        final DataSource finalDs = ds;
        final Map<String, List<String>> finalTableColumnMap = tableColumnMap;
        
        syncButton.setEnabled(false);
        appendLog(UiConstants.LOG_EXPORT + "开始导出 " + checkedTables.size() + " 个表的 INSERT 脚本…");
        
        new Thread(() -> {
            try (java.io.BufferedWriter writer = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(new java.io.FileOutputStream(finalFile), java.nio.charset.StandardCharsets.UTF_8))) {
                
                // 文件头
                writer.write(buildScriptHeader("OmniKit 导出的 INSERT SQL 脚本", finalDs,
                        "-- 导出时间: " + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                                + "\n", checkedTables.size()));
                writer.write("SET FOREIGN_KEY_CHECKS = 0;\n\n");
                
                int totalRows = 0;
                for (int i = 0; i < checkedTables.size(); i++) {
                    String tableName = checkedTables.get(i);
                    final int idx = i;
                    SwingUtilities.invokeLater(() -> appendLog(
                            UiConstants.LOG_EXPORT + "正在导出表 [" + (idx + 1) + "/" + checkedTables.size() + "]: " + tableName + "…"));
                    
                    List<String> cols = finalTableColumnMap.get(tableName);
                    String script = syncService.exportInsertScript(finalDs, tableName, wrapper, cols);
                    writer.write(script);
                    writer.write("\n");
                    
                    // 统计行数
                    int rows = countLines(script) - 7;
                    if (rows > 0) {
                        totalRows += rows;
                    }
                }
                
                writer.write("SET FOREIGN_KEY_CHECKS = 1;\n");
                
                final int finalTotalRows = totalRows;
                SwingUtilities.invokeLater(() -> {
                    final String success = LogUtil.success(
                            LogUtil.logTime() + UiConstants.LOG_EXPORT + "导出完成！共 " + checkedTables.size() + " 个表, " + finalTotalRows
                                    + " 条数据 → " + finalFile.getAbsolutePath());
                    appendLog(success);
                    syncButton.setEnabled(true);
                    JOptionPane.showMessageDialog(DataSyncPanel.this,
                            "导出成功！\n" + checkedTables.size() + " 个表, 共 " + finalTotalRows + " 条数据\n保存至: " + finalFile.getAbsolutePath(),
                            "导出完成", JOptionPane.INFORMATION_MESSAGE);
                });
                
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    appendLog(LogUtil.failed(LogUtil.logTime() + UiConstants.LOG_EXPORT + "导出失败: " + ex.getMessage()));
                    syncButton.setEnabled(true);
                    JOptionPane.showMessageDialog(DataSyncPanel.this, "导出失败: " + ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
                });
            }
        }).start();
    }
    
    /**
     * 后台读取所选表的列信息，期间显示模态等待框：读取需要逐表连库，放在 EDT 上会冻结整个界面
     *
     * @return 表名 → 列列表；等待期间用户关闭等待框时返回 null 表示取消
     */
    private LinkedHashMap<String, List<String>> loadTableColumnsWithWait(DataSource ds, List<String> tables, String schema) {
        final java.util.concurrent.atomic.AtomicReference<LinkedHashMap<String, List<String>>> resultRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        FullscreenJDialog waitDialog = new FullscreenJDialog("LOAD_EXPORT_COLUMNS", ownerFrame, "选择导出列", true, 320, 120);
        waitDialog.setLocationRelativeTo(ownerFrame);
        JPanel waitPanel = new JPanel(new BorderLayout());
        waitPanel.setBorder(new EmptyBorder(20, 20, 20, 20));
        JLabel waitLabel = new JLabel("正在读取表列信息…", SwingConstants.CENTER);
        waitLabel.setFont(UiConstants.FONT_SANS_12);
        waitPanel.add(waitLabel, BorderLayout.CENTER);
        waitDialog.setContentPane(waitPanel);
        // 用户点 X 关闭等待框时销毁对话框：既作为取消操作，也避免后台失败后再弹出误导性错误提示
        waitDialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        
        Thread worker = new Thread(() -> {
            LinkedHashMap<String, List<String>> allTableColumns = new LinkedHashMap<>();
            Throwable failure = null;
            try {
                for (String table : tables) {
                    allTableColumns.put(table, DbConnector.fetchColumns(ds, table, schema));
                }
                resultRef.set(allTableColumns);
            } catch (Throwable t) {
                failure = t;
                log.error("读取导出表列信息失败", t);
            } finally {
                final Throwable error = failure;
                // 无论成功还是异常都必须关闭模态等待框，否则界面会永远停在等待框上
                SwingUtilities.invokeLater(() -> {
                    boolean userCancelled = !waitDialog.isDisplayable();
                    waitDialog.dispose();
                    if (error != null && !userCancelled) {
                        JOptionPane.showMessageDialog(ownerFrame, "读取表列信息失败: " + error.getMessage(), "导出失败", JOptionPane.ERROR_MESSAGE);
                    }
                });
            }
        }, "load-export-columns");
        worker.setDaemon(true);
        worker.start();
        waitDialog.setVisible(true);
        return resultRef.get();
    }
    
    /**
     * 弹出列选择对话框，每张表独立展示列列表和勾选状态
     *
     * @param ds     数据源配置
     * @param tables 选中的表名列表
     * @return Map<表名, 该表选中的列列表>（空列表=该表全选），取消返回 null
     */
    private Map<String, List<String>> showColumnSelectionDialog(DataSource ds, List<String> tables) {
        String schema = ds.isPostgresql() ? ds.getSchema() : null;
        
        // 获取每张表的列信息：需要逐表连库查询，放到后台线程并显示等待框，避免阻塞 EDT
        LinkedHashMap<String, List<String>> allTableColumns = loadTableColumnsWithWait(ds, tables, schema);
        if (allTableColumns == null) {
            return null; // 等待期间用户关闭了等待框，视为取消
        }
        
        // 检查是否有任何表的列信息
        boolean hasAnyColumns = false;
        for (List<String> cols : allTableColumns.values()) {
            if (!cols.isEmpty()) {
                hasAnyColumns = true;
                break;
            }
        }
        if (!hasAnyColumns) {
            // 无法获取列信息，直接导出所有列
            Map<String, List<String>> result = new LinkedHashMap<>();
            for (String table : tables) {
                result.put(table, new ArrayList<>());
            }
            return result;
        }
        
        // 构建对话框
        FullscreenJDialog dialog = new FullscreenJDialog("DTAT", ownerFrame, "选择导出列", true, 800, 520);
        dialog.setLayout(new BorderLayout(10, 10));
        dialog.setLocationRelativeTo(ownerFrame);
        // 提示标签
        JLabel hintLabel = new JLabel("按表选择要导出的列（默认全选）：");
        hintLabel.setBorder(new EmptyBorder(10, 12, 5, 12));
        hintLabel.setFont(UiConstants.FONT_SANS_12_BOLD);
        dialog.add(hintLabel, BorderLayout.NORTH);
        
        // 按表分组展示列
        JPanel leftPanel = new JPanel();
        leftPanel.setLayout(new BoxLayout(leftPanel, BoxLayout.Y_AXIS));
        // 右侧脚本预览区
        final JTextArea rightTextArea = new JTextArea();
        rightTextArea.setEditable(false);
        rightTextArea.setLineWrap(true);
        rightTextArea.setWrapStyleWord(true);
        rightTextArea.setFont(UiConstants.FONT_SANS_11);
        rightTextArea.setBorder(new EmptyBorder(10, 10, 10, 10));
        
        // 存储所有复选框引用: 表名 → 该表的复选框列表
        LinkedHashMap<String, List<JCheckBox>> allCheckBoxes = new LinkedHashMap<>();
        
        final Runnable updatePreview = () -> {
            final ConnectionWrapper previewConn = srcConn;
            if (previewConn == null || previewConn.getConnection() == null) {
                SwingUtilities.invokeLater(() -> {
                    rightTextArea.setText("-- 源数据库未连接，无法预览");
                    rightTextArea.setCaretPosition(0);
                });
                return;
            }
            
            // 在 EDT 上快照当前勾选的列：后台线程只使用快照，避免跨线程读取 Swing 组件
            final Map<String, List<String>> selectedColsByTable = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> entry : allTableColumns.entrySet()) {
                String tableName = entry.getKey();
                List<String> allCols = entry.getValue();
                List<String> selectedCols = new ArrayList<>();
                List<JCheckBox> cbs = allCheckBoxes.get(tableName);
                if (allCols != null && !allCols.isEmpty() && cbs != null) {
                    for (JCheckBox cb : cbs) {
                        if (cb.isSelected()) {
                            selectedCols.add(cb.getText());
                        }
                    }
                }
                selectedColsByTable.put(tableName, selectedCols);
            }
            
            SwingUtilities.invokeLater(() -> {
                rightTextArea.setText("-- 正在生成预览…");
                rightTextArea.setCaretPosition(0);
            });
            
            Thread previewThread = new Thread(() -> {
                StringBuilder preview = new StringBuilder();
                preview.append(buildScriptHeader("INSERT SQL 脚本预览", ds,
                        "-- 预览时间: " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\n", null));
                
                for (Map.Entry<String, List<String>> entry : allTableColumns.entrySet()) {
                    String tableName = entry.getKey();
                    List<String> allCols = entry.getValue();
                    List<String> selectedCols = new ArrayList<>(selectedColsByTable.get(tableName));
                    
                    if (selectedCols.isEmpty() && !(allCols == null || allCols.isEmpty())) {
                        preview.append("-- 表 [").append(tableName).append("] 未选择任何列，跳过生成\n\n");
                        continue;
                    }
                    
                    assert allCols != null;
                    if (selectedCols.size() == allCols.size()) {
                        selectedCols = new ArrayList<>();
                    }
                    String script = syncService.exportInsertScript(ds, tableName, previewConn, selectedCols, OmniKitService.LIMIT_COUNT);
                    preview.append(script).append("\n");
                }
                
                final String previewText = preview.toString();
                SwingUtilities.invokeLater(() -> {
                    rightTextArea.setText(previewText);
                    rightTextArea.setCaretPosition(0);
                });
            }, "export-preview");
            previewThread.setDaemon(true);
            previewThread.start();
        };
        
        for (Map.Entry<String, List<String>> entry : allTableColumns.entrySet()) {
            String tableName = entry.getKey();
            List<String> columns = entry.getValue();
            // 表名标题
            JPanel titleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
            titleRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
            titleRow.setPreferredSize(new Dimension(400, 28));
            titleRow.setMinimumSize(new Dimension(200, 28));
            JLabel tableTitle = new JLabel("▸ " + tableName + "（" + columns.size() + " 列）");
            tableTitle.setFont(UiConstants.FONT_SANS_12_BOLD);
            tableTitle.setForeground(UiConstants.COLOR_PRIMARY);
            tableTitle.setVerticalAlignment(SwingConstants.CENTER);
            titleRow.add(tableTitle);
            
            // 该表的全选/取消全选按钮
            if (columns.size() > 3) {
                JButton tbSelectAll = ButtonFactory.createLink("全选");
                JButton tbDeselectAll = ButtonFactory.createLink("取消全选");
                titleRow.add(tbSelectAll);
                titleRow.add(tbDeselectAll);
                
                // 延迟绑定（此时 checkBoxes 还未创建）
                final String finalTableName = tableName;
                tbSelectAll.addActionListener(e -> {
                    List<JCheckBox> cbs = allCheckBoxes.get(finalTableName);
                    if (cbs != null) {
                        for (JCheckBox cb : cbs) {
                            cb.setSelected(true);
                        }
                    }
                });
                tbDeselectAll.addActionListener(e -> {
                    List<JCheckBox> cbs = allCheckBoxes.get(finalTableName);
                    if (cbs != null) {
                        for (JCheckBox cb : cbs) {
                            cb.setSelected(false);
                        }
                    }
                });
            }
            leftPanel.add(titleRow);
            // 该表的列复选框（流式排列）
            if (columns.isEmpty()) {
                JLabel noColLabel = new JLabel("   （无法获取列信息）");
                noColLabel.setFont(UiConstants.FONT_SANS_11);
                noColLabel.setForeground(Color.GRAY);
                leftPanel.add(noColLabel);
                allCheckBoxes.put(tableName, new ArrayList<>());
            } else {
                JPanel colPanel = new JPanel();
                colPanel.setLayout(new BoxLayout(colPanel, BoxLayout.Y_AXIS));
                List<JCheckBox> checkBoxes = new ArrayList<>();
                for (String col : columns) {
                    JCheckBox cb = new JCheckBox(col, true); // 默认全选
                    cb.setFont(UiConstants.FONT_SANS_11);
                    cb.setAlignmentX(Component.LEFT_ALIGNMENT);
                    colPanel.add(cb);
                    checkBoxes.add(cb);
                    cb.addItemListener(e -> updatePreview.run());
                }
                // 用 FlowLayout.LEFT 包装确保靠左
                JPanel colWrapper = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
                colWrapper.setOpaque(false);
                colWrapper.add(colPanel);
                leftPanel.add(colWrapper);
                allCheckBoxes.put(tableName, checkBoxes);
            }
            
        }
        JScrollPane leftScrollPane = new JScrollPane(leftPanel);
        leftScrollPane.setBorder(new EmptyBorder(0, 10, 0, 10));
        leftScrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        JScrollPane rightScrollPane = new JScrollPane(rightTextArea);
        rightScrollPane.setBorder(BorderFactory.createTitledBorder("预览"));
        final JSplitPane jSplitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftScrollPane, rightScrollPane);
        dialog.add(jSplitPane, BorderLayout.CENTER);
        // 底部按钮面板
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 10));
        JButton cancelIncrementBtn = ButtonFactory.createSecondary("排除自增列");
        cancelIncrementBtn.addActionListener(e -> {
            // 查询自增列需要连库，放到后台线程，完成后回到界面线程取消勾选
            final List<String> tableNames = new ArrayList<>(allTableColumns.keySet());
            cancelIncrementBtn.setEnabled(false);
            Thread worker = new Thread(() -> {
                Map<String, String> autoColumns = new LinkedHashMap<>();
                try {
                    for (String tableName : tableNames) {
                        autoColumns.put(tableName, DbConnector.fetchAutoIncrementColumn(ds, tableName, schema));
                    }
                } catch (Throwable t) {
                    log.error("查询自增列失败", t);
                } finally {
                    // 无论成功还是异常都要恢复按钮可用状态
                    SwingUtilities.invokeLater(() -> {
                        if (!dialog.isDisplayable()) {
                            return;
                        }
                        cancelIncrementBtn.setEnabled(true);
                        for (Map.Entry<String, String> entry : autoColumns.entrySet()) {
                            String autoCol = entry.getValue();
                            if (autoCol == null) {
                                continue;
                            }
                            List<JCheckBox> cbs = allCheckBoxes.get(entry.getKey());
                            if (cbs != null) {
                                for (JCheckBox cb : cbs) {
                                    if (cb.getText().equalsIgnoreCase(autoCol)) {
                                        cb.setSelected(false);
                                        break;
                                    }
                                }
                            }
                        }
                    });
                }
            }, "exclude-auto-increment");
            worker.setDaemon(true);
            worker.start();
        });
        JButton copyScriptBtn = ButtonFactory.createSecondary("一键复制");
        JButton saveScriptBtn = ButtonFactory.createPrimary("保存脚本");
        JButton exportBtn = ButtonFactory.createPrimary("导出 SQL 文件");
        JButton cancelBtn = ButtonFactory.createSecondary("关闭");
        cancelBtn.addActionListener(e -> dialog.dispose());
        btnPanel.add(saveScriptBtn);
        btnPanel.add(copyScriptBtn);
        btnPanel.add(exportBtn);
        btnPanel.add(cancelIncrementBtn);
        btnPanel.add(cancelBtn);
        dialog.add(btnPanel, BorderLayout.SOUTH);
        // 结果容器
        @SuppressWarnings("unchecked") final Map<String, List<String>>[] scriptResult = new HashMap[] {null};
        exportBtn.addActionListener(e -> {
            Map<String, List<String>> selected = new LinkedHashMap<>();
            for (java.util.Map.Entry<String, List<JCheckBox>> entry : allCheckBoxes.entrySet()) {
                String tableName = entry.getKey();
                List<JCheckBox> cbs = entry.getValue();
                List<String> allCols = allTableColumns.get(tableName);
                // 如果该表无列信息 → 传空列表表示全选
                if (allCols.isEmpty()) {
                    selected.put(tableName, new ArrayList<>());
                    continue;
                }
                List<String> tableSelected = new ArrayList<>();
                for (JCheckBox cb : cbs) {
                    if (cb.isSelected()) {
                        tableSelected.add(cb.getText());
                    }
                }
                // 校验：每张表必须至少选中一列
                if (tableSelected.isEmpty()) {
                    JOptionPane.showMessageDialog(dialog, "表 [" + tableName + "] 未选择任何列，请至少选择一列！", "校验失败",
                            JOptionPane.WARNING_MESSAGE);
                    return;
                }
                // 如果该表的列全部选中 → 传空列表表示全选
                if (tableSelected.size() == allCols.size()) {
                    selected.put(tableName, new ArrayList<>());
                } else {
                    selected.put(tableName, tableSelected);
                }
            }
            scriptResult[0] = selected;
            dialog.dispose();
        });
        saveScriptBtn.addActionListener(e -> {
            String previewText = rightTextArea.getText();
            if (previewText == null || previewText.trim().isEmpty() || previewText.startsWith("-- 源数据库未连接") || previewText.startsWith(
                    "-- 正在生成预览")) {
                JOptionPane.showMessageDialog(dialog, "预览内容尚未生成，请稍后再试", "提示", JOptionPane.WARNING_MESSAGE);
                return;
            }
            saveScript(previewText.trim(), ds.getDbType());
        });
        copyScriptBtn.addActionListener(e -> GlobalUtil.copy(rightTextArea.getText(), this));
        // 对话框打开时立即生成一次预览
        updatePreview.run();
        dialog.setVisible(true);
        return scriptResult[0];
    }
    
    private int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }
    
    private void fetchSchemasInBackground(JComboBox<String> schemaCombo, DataSource ds) {
        new Thread(() -> {
            List<String> schemas = DbConnector.fetchSchemas(ds);
            SwingUtilities.invokeLater(() -> {
                if (schemas.isEmpty()) {
                    schemas.add("public");
                }
                // 在最前面插入占位项，默认不选中任何 Schema
                schemas.add(0, "（请选择 Schema）");
                DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>(schemas.toArray(new String[0]));
                schemaCombo.setModel(model);
                // 如果 DataSource 中已保存了 schema 配置，自动选中它
                String savedSchema = ds.getSchema();
                if (savedSchema != null && !savedSchema.isBlank() && !"public".equals(savedSchema)) {
                    // 检查该 schema 是否在列表中
                    for (int i = 1; i < schemas.size(); i++) {
                        if (savedSchema.equals(schemas.get(i))) {
                            schemaCombo.setSelectedItem(savedSchema);
                            break;
                        }
                    }
                }
            });
        }).start();
    }
    
    /**
     * 后台加载 TDengine 超级表到第二级下拉（选中后由 onSchemaSelected 列出子表）
     */
    private void fetchStablesInBackground(JComboBox<String> stableCombo, DataSource ds) {
        new Thread(() -> {
            List<String> stables = DbConnector.fetchStables(ds);
            SwingUtilities.invokeLater(() -> {
                stables.add(0, UiConstants.PLACEHOLDER_SELECT_STABLE);
                stableCombo.setModel(new DefaultComboBoxModel<>(stables.toArray(new String[0])));
            });
        }).start();
    }
    
    /**
     * 刷新连接：先关闭旧连接，再重新连接数据库，然后重新加载元数据
     */
    private void refreshConnection(Side side, JLabel infoLabel) {
        String sideLabel = side.label();
        DataSource ds = getSelectedSource(side);
        if (ds == null || !ds.isValid()) {
            appendLog(LogUtil.warn(UiConstants.LOG_REFRESH + sideLabel + "：未选择有效数据源，跳过刷新"));
            return;
        }
        
        // 如果当前已选中了数据库，刷新时保持该数据库
        JComboBox<String> dbCombo = side == Side.SOURCE ? srcDbCombo : tgtDbCombo;
        Object dbSel = dbCombo.getSelectedItem();
        if (dbSel != null) {
            String dbName = dbSel.toString().trim();
            if (!dbName.isEmpty() && !dbName.startsWith("（")) {
                ds.setDbName(dbName);
            }
        }
        
        appendLog(UiConstants.LOG_REFRESH + "正在刷新" + sideLabel + "连接…");
        
        // 重置 Schema/超级表 和表选择
        JComboBox<String> schemaCombo = side == Side.SOURCE ? srcSyncSchemaCombo : tgtSyncSchemaCombo;
        JPanel tablePanel = side == Side.SOURCE ? srcSyncTablePanel : tgtSyncTablePanel;
        resetMetadataPanels(ds.isPostgresql(), ds.getDbTypeEnum() == DbType.TAOS, schemaCombo, tablePanel);
        
        // 先关闭旧连接
        closeConnection(side, false);
        // 重新连接
        setInfoLabelConnecting(infoLabel);
        final ConnectThread connectThread = new ConnectThread(this, ds, infoLabel, side, true);
        connectThread.start();
    }
    
    // ────────── 同步执行 ──────────
    
    private void startSync() {
        final DataSource source = getSelectedSource(Side.SOURCE);
        final DataSource target = getSelectedSource(Side.TARGET);
        applySelectedDatabase(source, Side.SOURCE);
        applySelectedDatabase(target, Side.TARGET);
        if (source == null) {
            JOptionPane.showMessageDialog(this, "请先选择源数据库", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (target == null) {
            JOptionPane.showMessageDialog(this, "请先选择目标数据库", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        // 源和目标不能是同一个数据源
        String srcName = source.getSourceName();
        String tgtName = target.getSourceName();
        if (srcName != null && srcName.equals(tgtName)) {
            JOptionPane.showMessageDialog(this, "源数据库和目标数据库不能是同一个数据源", "配置错误", JOptionPane.WARNING_MESSAGE);
            return;
        }
        boolean isPostgres = source.isPostgresql();
        // ── 获取复选框选中的源表列表 ──
        List<String> srcTables = GlobalUtil.getCheckedTables(srcSyncTablePanel);
        String srcSchema = "";
        String tgtSchema = "";
        if (isPostgres) {
            Object srcSchemaObj = srcSyncSchemaCombo.getSelectedItem();
            Object tgtSchemaObj = tgtSyncSchemaCombo.getSelectedItem();
            srcSchema = srcSchemaObj != null ? srcSchemaObj.toString().trim() : "";
            tgtSchema = tgtSchemaObj != null ? tgtSchemaObj.toString().trim() : "";
            final int selectedIndex = tgtSyncSchemaCombo.getSelectedIndex();
            if (selectedIndex == 0) {
                JOptionPane.showMessageDialog(this, "请选择目标Schema", "参数不完整", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!srcSchema.equals(tgtSchema)) {
                JOptionPane.showMessageDialog(this, "选择的目标数据库模式和源数据库模式不一致", "提示", JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        if (srcTables.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请勾选源表", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        source.setSchema(srcSchema);
        target.setSchema(tgtSchema);
        
        if (!source.isValid()) {
            JOptionPane.showMessageDialog(this, "源数据库参数不完整", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (!target.isValid()) {
            JOptionPane.showMessageDialog(this, "目标数据库参数不完整", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        // ── 确认同步弹窗：三项规则（清空目标表 / 忽略自增ID / 源数据筛选）与已保存模板都在这里确认 ──
        final String[] scope = currentFilterScope();
        if (scope == null) {
            JOptionPane.showMessageDialog(this, "请先选择源数据库：同步规则按数据源区分", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        final String srcDb = comboScopeValue(srcDbCombo);
        final String tgtDb = comboScopeValue(tgtDbCombo);
        final String tgtSchemaValue = nullToEmpty(getSelectedSchema(Side.TARGET));
        SyncConfirmDialog dialog = new SyncConfirmDialog(ownerFrame, source.getDbTypeEnum(), srcTables, resolveInitialRule(scope),
                describeEndpoint(target.getSourceName(), tgtDb, tgtSchemaValue), srcName + "→" + tgtName, "", null,
                DataSyncPanel::syncTemplateExists, new SyncConfirmDialog.TemplateStore() {
                    @Override
                    public boolean save(String name, String remark, SyncConfirmDialog.RuleDraft rule, List<String> dialogTables) {
                        // 模板整份保存：备注 + 源/目标数据源+库+模式、本次同步的表、三项规则与筛选条件快照
                        return saveSyncTemplate(new SyncTemplate(name, remark, source.getSourceName(), srcDb, scope[2],
                                target.getSourceName(), tgtDb, tgtSchemaValue, dialogTables, rule.isTruncateBeforeSync(),
                                rule.isIgnoreAutoIncrement(), rule.isFilterEnabled(), rule.getFilters()));
                    }
                },
                // 列元数据按表懒加载：切到某张表时才建连读取，避免一次为几十张表各开一个连接
                table -> {
                    Map<String, String> columns = new LinkedHashMap<>();
                    for (DbConnector.ColumnDetail column : DbConnector.fetchColumnDetails(source, table, scope[2])) {
                        columns.put(column.columnName, column.dataType == null ? "" : column.dataType);
                    }
                    return columns;
                },
                // 试运行走与同步相同的表名限定与 WHERE 包裹方式，预览结果即同步结果（取前 50 行样例）
                (table, where) -> DbConnector.previewSourceData(source, scope[2], table, where, 50));
        dialog.setVisible(true);
        if (!dialog.isConfirmed()) {
            appendLog(UiConstants.LOG_SYNC + "已取消同步：未开始读取任何数据");
            return;
        }
        // 弹窗期间后台连接流程可能切换数据源 / 库 / 模式，避免把规则记到别的源作用域上
        if (!Arrays.equals(scope, currentFilterScope())) {
            JOptionPane.showMessageDialog(this, "源作用域已变更（数据源 / 库 / 模式被切换），本次同步未开始，请重新确认", "作用域已变更",
                    JOptionPane.WARNING_MESSAGE);
            return;
        }
        final SyncConfirmDialog.RuleDraft rule = dialog.getRule();
        lastRule = rule;
        lastRuleScope = scope.clone();
        // 捕获当前连接引用：手工同步复用主界面已建立的源 / 目标连接
        final ConnectionWrapper[] wrappers = new ConnectionWrapper[] {srcConn, tgtConn};
        executeSync(source, target, srcTables, srcSchema, tgtSchema, rule, () -> waitForConnection(wrappers[0], Side.SOURCE),
                () -> waitForConnection(wrappers[1], Side.TARGET), new ArrayList<>(), "开始批量同步");
    }
    
    /**
     * 按已确认的规则执行批量同步（手工同步与按模板同步共用）：条件在这里拍成 SQL 片段快照，后台线程不再访问弹窗或可变缓存；
     * 本次自建的连接（按模板同步）在同步结束后统一关闭
     *
     * @param srcTables             本次要同步的源表
     * @param srcSchema             源模式（PostgreSQL 必填，其余传空串）
     * @param tgtSchema             目标模式
     * @param rule                  确认后的规则与筛选条件
     * @param srcConnectionSupplier 后台线程获取源连接的提供者（手工同步等待面板连接；按模板同步单独建连）
     * @param tgtConnectionSupplier 后台线程获取目标连接的提供者
     * @param ownedConnections      本次同步自建、需要在结束后关闭的连接
     * @param startLabel            日志里的同步起始标题
     */
    private void executeSync(DataSource source, DataSource target, List<String> srcTables, String srcSchema, String tgtSchema,
            SyncConfirmDialog.RuleDraft rule, ConnectionProvider srcConnectionSupplier, ConnectionProvider tgtConnectionSupplier,
            List<Connection> ownedConnections, String startLabel) {
        // 可视化条件在这里拍成 SQL 片段快照：后台线程不再访问模型对象，也不重复判断列类型
        Map<String, List<FilterCondition>> conditionOf = new LinkedHashMap<>();
        Map<String, String> filterOf = new LinkedHashMap<>();
        for (String srcTable : srcTables) {
            List<FilterCondition> conditions = rule.isFilterEnabled() ? rule.getFilters().get(srcTable) : null;
            String where = SourceFilterUtil.buildWhere(conditions, source.getDbTypeEnum());
            if (where == null || where.isBlank()) {
                continue;
            }
            conditionOf.put(srcTable, conditions);
            filterOf.put(srcTable, where);
        }
        
        syncButton.setEnabled(false);
        final boolean truncateBeforeSync = rule.isTruncateBeforeSync();
        final boolean ignoreAutoIncrement = rule.isIgnoreAutoIncrement();
        final boolean isPostgres = source.isPostgresql();
        final List<String> finalSrcTables = new ArrayList<>(srcTables);
        final String finalSrcSchema = srcSchema;
        final String finalTgtSchema = tgtSchema;
        final Map<String, String> finalFilterOf = new LinkedHashMap<>(filterOf);
        
        appendLog(UiConstants.LOG_SYNC + "======== " + startLabel + " " + finalSrcTables.size() + " 个表 ========");
        if (truncateBeforeSync) {
            appendLog(UiConstants.LOG_SYNC + "已开启\"同步前清空目标表\"，将先清空目标表数据");
        }
        if (ignoreAutoIncrement) {
            appendLog(UiConstants.LOG_SYNC + "已开启\"忽略自增ID\"，同步时将尝试跳过自增列（源表无自增列或读取失败时仍写入全部列）");
        }
        if (!filterOf.isEmpty()) {
            appendLog(UiConstants.LOG_SYNC + "已配置源数据筛选（只同步符合条件的行）：" + buildFilterText(conditionOf));
        }
        
        Consumer<String> logConsumer = msg -> SwingUtilities.invokeLater(() -> appendLog(msg));
        
        new Thread(() -> {
            int totalSyncedRows = 0;
            int failedTables = 0;
            
            try {
                ConnectionWrapper srcWrapper = srcConnectionSupplier.get();
                ConnectionWrapper tgtWrapper = tgtConnectionSupplier.get();
                
                for (int i = 0; i < finalSrcTables.size(); i++) {
                    String tableName = finalSrcTables.get(i);
                    String logPrefix =
                            isPostgres ? "[" + (i + 1) + "/" + finalSrcTables.size() + "] 源[" + source.getSourceName() + "][" + finalSrcSchema + "."
                                    + tableName + "] → 目标[" + target.getSourceName() + "][" + finalTgtSchema + "." + tableName + "]"
                                    : "[" + (i + 1) + "/" + finalSrcTables.size() + "] 源[" + tableName + "] → 目标[" + tableName + "]";
                    appendLog(UiConstants.LOG_SYNC + logPrefix + " 开始…");
                    
                    // 筛选条件用界面线程算好的快照，后台线程不再读可变缓存
                    String sourceFilter = finalFilterOf.get(tableName);
                    int rows = syncService.syncTableWithConn(source, target, tableName, tableName, truncateBeforeSync, ignoreAutoIncrement,
                            sourceFilter, srcWrapper, tgtWrapper, logConsumer);
                    if (rows >= 0) {
                        totalSyncedRows += rows;
                        appendLog(UiConstants.LOG_SYNC + logPrefix + " 完成，同步 " + rows + " 条");
                    } else {
                        failedTables++;
                        appendLog(UiConstants.LOG_SYNC + logPrefix + " 失败！");
                    }
                }
                
                final int finalTotalRows = totalSyncedRows;
                final int finalFailed = failedTables;
                SwingUtilities.invokeLater(() -> {
                    if (finalFailed == 0) {
                        JOptionPane.showMessageDialog(DataSyncPanel.this,
                                "全部同步完成！\n" + finalSrcTables.size() + " 个表，共同步 " + finalTotalRows + " 条数据", "同步成功",
                                JOptionPane.INFORMATION_MESSAGE);
                    } else {
                        JOptionPane.showMessageDialog(DataSyncPanel.this,
                                "同步结束（部分失败）\n成功: " + (finalSrcTables.size() - finalFailed) + " 个表, 共 " + finalTotalRows + " 条\n失败: "
                                        + finalFailed + " 个表，请查看日志详情", "同步结果", JOptionPane.WARNING_MESSAGE);
                    }
                    syncButton.setEnabled(true);
                });
            } catch (Exception ex) {
                log.error("同步异常", ex);
                SwingUtilities.invokeLater(() -> {
                    appendLog(UiConstants.LOG_ERROR + "同步异常: " + ex.getMessage());
                    syncButton.setEnabled(true);
                });
            } finally {
                // 按模板同步单独建的连接不复用主界面连接，同步结束即关闭
                for (Connection owned : ownedConnections) {
                    DbConnector.closeQuietly(owned);
                }
            }
        }).start();
    }
    
    /**
     * 后台线程取连接：允许抛受检异常，由同步线程统一按异常处理
     */
    @FunctionalInterface
    private interface ConnectionProvider {
        
        ConnectionWrapper get() throws Exception;
    }
    
    // ────────── 按模板同步 ──────────
    
    /**
     * 按模板同步入口：选择一份已保存的模板，直接按模板记录的源/目标、库、表与规则同步，
     * 不依赖主界面当前选择的源数据库和目标数据库
     */
    private void syncByTemplate() {
        Map<String, SyncTemplate> templates = ConfigUtil.loadSyncTemplates();
        if (templates == null) {
            appendLog(UiConstants.LOG_ERROR + "读取同步模板失败：请稍后重试");
            JOptionPane.showMessageDialog(this, "读取同步模板失败，请稍后重试", "读取失败", JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (templates.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "还没有保存的同步模板\n请先点「开始同步」确认规则，在确认弹窗里点「保存模板」，保存后即可直接按模板同步", "暂无模板",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        SyncTemplateDialog dialog = new SyncTemplateDialog(ownerFrame, templates, this::deleteSyncTemplate);
        dialog.setVisible(true);
        if (!dialog.isConfirmed()) {
            return;
        }
        SyncTemplate selected = dialog.getSelectedTemplate();
        if (selected == null) {
            return;
        }
        runTemplateSync(selected);
    }
    
    /**
     * 按模板执行同步：重新加载模板记录的源/目标数据源并套用库与模式，确认规则（可微调后再次保存模板）后单独建连同步；
     * 全程不读取也不修改主界面当前选择的源/目标库与连接
     */
    private void runTemplateSync(SyncTemplate template) {
        final String templateName = template.getName();
        DataSource source = template.getSourceName().isEmpty() ? null : ConfigUtil.loadDataSourceByName(template.getSourceName());
        DataSource target = template.getTargetName().isEmpty() ? null : ConfigUtil.loadDataSourceByName(template.getTargetName());
        if (source == null || target == null) {
            String missing = source == null ? "源数据源「" + template.getSourceName() + "」" : "目标数据源「" + template.getTargetName() + "」";
            JOptionPane.showMessageDialog(this, "模板「" + templateName + "」记录的" + missing + "不存在，请重新选择模板或先创建该数据源", "模板不可用",
                    JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (source.getSourceName() != null && source.getSourceName().equals(target.getSourceName())) {
            JOptionPane.showMessageDialog(this, "模板「" + templateName + "」的源数据库和目标数据库不能是同一个数据源", "配置错误", JOptionPane.WARNING_MESSAGE);
            return;
        }
        // 套用模板保存的库与模式（不读取主界面当前下拉框）
        if (!template.getSourceDb().isEmpty()) {
            source.setDbName(template.getSourceDb());
        }
        if (!template.getTargetDb().isEmpty()) {
            target.setDbName(template.getTargetDb());
        }
        source.setSchema(template.getSourceSchema());
        target.setSchema(template.getTargetSchema());
        final boolean isPostgres = source.isPostgresql();
        final String srcSchema = isPostgres ? template.getSourceSchema() : "";
        final String tgtSchema = isPostgres ? template.getTargetSchema() : "";
        if (isPostgres) {
            if (srcSchema.isEmpty() || tgtSchema.isEmpty()) {
                JOptionPane.showMessageDialog(this, "模板「" + templateName + "」缺少 PostgreSQL 模式，请重新通过「开始同步」保存该模板", "模板不可用",
                        JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!srcSchema.equals(tgtSchema)) {
                JOptionPane.showMessageDialog(this, "模板「" + templateName + "」中的目标模式与源模式不一致，请重新通过「开始同步」保存该模板", "模板不可用",
                        JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        final List<String> tables = new ArrayList<>(template.getTables());
        if (tables.isEmpty()) {
            JOptionPane.showMessageDialog(this, "模板「" + templateName + "」没有保存要同步的表，请重新保存模板", "模板不可用", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (!source.isValid()) {
            JOptionPane.showMessageDialog(this, "模板「" + templateName + "」的源数据库参数不完整，请先在数据源管理中补全", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (!target.isValid()) {
            JOptionPane.showMessageDialog(this, "模板「" + templateName + "」的目标数据库参数不完整，请先在数据源管理中补全", "参数不完整", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        final DataSource finalSource = source;
        final DataSource finalTarget = target;
        final String srcDb = template.getSourceDb();
        final String tgtDb = template.getTargetDb();
        final String srcSchemaValue = template.getSourceSchema();
        final String tgtSchemaValue = template.getTargetSchema();
        SyncConfirmDialog dialog = new SyncConfirmDialog(ownerFrame, finalSource.getDbTypeEnum(), tables, toRuleDraft(template),
                describeEndpoint(finalTarget.getSourceName(), tgtDb, tgtSchemaValue), templateName, template.getRemark(),
                templateName, DataSyncPanel::syncTemplateExists, new SyncConfirmDialog.TemplateStore() {
                    @Override
                    public boolean save(String name, String remark, SyncConfirmDialog.RuleDraft rule, List<String> dialogTables) {
                        // 按模板同步时再次保存：源/目标与库/模式沿用当前模板，备注、表和规则取本次编辑结果
                        return saveSyncTemplate(new SyncTemplate(name, remark, finalSource.getSourceName(), srcDb, srcSchemaValue,
                                finalTarget.getSourceName(), tgtDb, tgtSchemaValue, dialogTables, rule.isTruncateBeforeSync(),
                                rule.isIgnoreAutoIncrement(), rule.isFilterEnabled(), rule.getFilters()));
                    }
                },
                // 列元数据按表懒加载：用模板记录的源库与模式建连读取，不依赖主界面已连接的源库
                table -> {
                    Map<String, String> columns = new LinkedHashMap<>();
                    for (DbConnector.ColumnDetail column : DbConnector.fetchColumnDetails(finalSource, table, srcSchema)) {
                        columns.put(column.columnName, column.dataType == null ? "" : column.dataType);
                    }
                    return columns;
                },
                // 试运行走与同步相同的表名限定与 WHERE 包裹方式，预览结果即同步结果（取前 50 行样例）
                (table, where) -> DbConnector.previewSourceData(finalSource, srcSchema, table, where, 50));
        dialog.setVisible(true);
        if (!dialog.isConfirmed()) {
            appendLog(UiConstants.LOG_SYNC + "已取消按模板「" + templateName + "」同步：未开始读取任何数据");
            return;
        }
        final SyncConfirmDialog.RuleDraft rule = dialog.getRule();
        appendLog(UiConstants.LOG_SYNC + "按模板「" + templateName + "」同步：源[" + describeEndpoint(finalSource.getSourceName(),
                finalSource.getDbName(), srcSchemaValue) + "] → 目标[" + describeEndpoint(finalTarget.getSourceName(),
                        finalTarget.getDbName(), tgtSchemaValue) + "]，共 " + tables.size() + " 张表");
        final List<Connection> ownedConnections = new ArrayList<>();
        executeSync(finalSource, finalTarget, tables, srcSchema, tgtSchema, rule, () -> connectForSync(finalSource, ownedConnections),
                () -> connectForSync(finalTarget, ownedConnections), ownedConnections, "开始按模板「" + templateName + "」批量同步");
    }
    
    /**
     * 按模板同步时单独建连：连接登记到本次同步的清理列表，同步结束后统一关闭，不改动主界面当前连接
     */
    private ConnectionWrapper connectForSync(DataSource ds, List<Connection> ownedConnections) throws Exception {
        Connection conn = DbConnector.getConnection(ds);
        ownedConnections.add(conn);
        return new ConnectionWrapper(ds, conn);
    }
    
    // ────────── 连接等待 ──────────
    
    /**
     * 等待异步连接就绪。如果已有连接则直接返回；否则轮询等待直到连接建立或超时。
     *
     * @param current 当前已知的连接引用
     * @param side    数据库侧
     * @return 就绪的 ConnectionWrapper，超时仍为 null
     */
    private ConnectionWrapper waitForConnection(ConnectionWrapper current, Side side) {
        if (current != null && current.getConnection() != null) {
            return current;
        }
        
        String sideLabel = side.label();
        appendLog(UiConstants.LOG_WAIT + "等待" + sideLabel + "连接就绪…");
        
        long deadline = System.currentTimeMillis() + UiConstants.CONNECT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            ConnectionWrapper conn = side == Side.SOURCE ? srcConn : tgtConn;
            if (conn != null && conn.getConnection() != null) {
                appendLog(UiConstants.LOG_WAIT + sideLabel + "连接已就绪");
                return conn;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        
        // 超时：返回 null，syncTableWithConn 内部会自动创建连接
        appendLog(UiConstants.LOG_WAIT + sideLabel + "连接等待超时，将自动创建新连接");
        return null;
    }
    
    public void appendLog(String msg) {
        LogUtil.appendLog(msg, LogUtil.DATA_SYNC_UI_LOG_AREA);
    }
    
    @Override
    public String name() {
        return NAME;
    }
    
    public static class ConnectThread extends Thread {
        
        private final DataSyncPanel syncPanel;
        
        private final DataSource ds;
        
        private final JLabel infoLabel;
        
        private final Side side;
        
        private final boolean isReset;
        
        public ConnectThread(DataSyncPanel syncPanel, DataSource ds, JLabel infoLabel, Side side, boolean isReset) {
            this.syncPanel = syncPanel;
            this.ds = ds;
            this.infoLabel = infoLabel;
            this.side = side;
            this.isReset = isReset;
        }
        
        @Override
        public void run() {
            try {
                Connection conn = DbConnector.getConnection(ds);
                SwingUtilities.invokeLater(() -> {
                    String result;
                    if (isReset) {
                        result = UiConstants.LOG_REFRESH + UiConstants.LOG_SUCCESS + "重新连接成功[" + ds.getSourceName() + "] → " + ds.getDbType()
                                .toUpperCase() + " " + ds.getHost() + ":" + ds.getPort() + "/" + ds.getDbName();
                    } else {
                        result = UiConstants.LOG_CONNECT + UiConstants.LOG_SUCCESS + "连接成功[" + ds.getSourceName() + "] → " + ds.getDbType()
                                .toUpperCase() + " " + ds.getHost() + ":" + ds.getPort() + "/" + ds.getDbName();
                    }
                    syncPanel.appendLog(LogUtil.success(LogUtil.logTime() + result));
                    // 保存连接
                    if (side == Side.SOURCE) {
                        syncPanel.srcConn = new ConnectionWrapper(ds, conn);
                        GlobalUtil.addSrcDataSource(ds);
                    } else {
                        syncPanel.tgtConn = new ConnectionWrapper(ds, conn);
                        GlobalUtil.addTargetDataSource(ds);
                    }
                    infoLabel.setIcon(IconUtil.getDbTypeIcon(ds.getDbTypeEnum()));
                    infoLabel.setText(ds.getDbType().toUpperCase() + " | " + ds.getHost() + ":" + ds.getPort() + "/" + ds.getDbName());
                    infoLabel.setFont(UiConstants.FONT_SANS_11);
                    infoLabel.setHorizontalAlignment(SwingConstants.LEADING);
                    infoLabel.setForeground(UiConstants.COLOR_CONNECTED);
                    
                    // 加载元数据
                    boolean isPg = ds.isPostgresql();
                    boolean isTaos = ds.getDbTypeEnum() == DbType.TAOS;
                    JComboBox<String> sCombo = side == Side.SOURCE ? syncPanel.srcSyncSchemaCombo : syncPanel.tgtSyncSchemaCombo;
                    JPanel tPanel = side == Side.SOURCE ? syncPanel.srcSyncTablePanel : syncPanel.tgtSyncTablePanel;
                    
                    // 重置为默认状态
                    syncPanel.resetMetadataPanels(isPg, isTaos, sCombo, tPanel);
                    
                    if (isPg) {
                        syncPanel.fetchSchemasInBackground(sCombo, ds);
                    } else if (isTaos) {
                        // TDengine: 先加载超级表，选中后再列出子表
                        syncPanel.fetchStablesInBackground(sCombo, ds);
                    } else {
                        syncPanel.fetchTablesInBackground(tPanel, ds, null);
                    }
                });
            } catch (Exception e) {
                String failMsg = e.getMessage();
                String error = "连接失败: " + failMsg;
                log.error(error, e);
                SwingUtilities.invokeLater(() -> {
                    if (isReset) {
                        syncPanel.appendLog(UiConstants.LOG_REFRESH + UiConstants.LOG_FAILED + "连接失败" + failMsg);
                    } else {
                        syncPanel.appendLog(UiConstants.LOG_CONNECT + UiConstants.LOG_FAILED + "连接失败" + failMsg);
                    }
                    setInfoLabelFailed(infoLabel);
                });
            }
        }
    }
    
    // ────────── 表结构比较 ──────────
    
    /**
     * 比较源库和目标库选中表的结构差异，弹窗展示差异并生成 ALTER TABLE 脚本
     */
    private void compareTableStructure() {
        // 获取勾选的源表列表
        List<String> srcTables = GlobalUtil.getCheckedTables(srcSyncTablePanel);
        if (srcTables.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请先在源库勾选需要比较的表", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        
        DataSource source = getSelectedSource(Side.SOURCE);
        DataSource target = getSelectedSource(Side.TARGET);
        applySelectedDatabase(source, Side.SOURCE);
        applySelectedDatabase(target, Side.TARGET);
        if (source == null || !source.isValid()) {
            JOptionPane.showMessageDialog(this, "请先选择并连接源数据库", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (target == null || !target.isValid()) {
            JOptionPane.showMessageDialog(this, "请先选择并连接目标数据库", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        
        String srcSchema = getSelectedSchema(Side.SOURCE);
        String tgtSchema = getSelectedSchema(Side.TARGET);
        
        // 将用户选择的 schema 设置到 DataSource 对象上，确保连接使用正确的 schema
        if (srcSchema != null) {
            source.setSchema(srcSchema);
            if (!srcSchema.equals(tgtSchema)) {
                JOptionPane.showMessageDialog(this, "选择的目标数据库模式和源数据库模式不一致", "提示", JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        if (tgtSchema != null) {
            target.setSchema(tgtSchema);
        }
        if (!structureComparing.compareAndSet(false, true)) {
            JOptionPane.showMessageDialog(this, "表结构比较正在进行中，请稍候", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final ConnectionWrapper[] knownWrappers = new ConnectionWrapper[] {srcConn, tgtConn};
        // 后台执行比较
        Thread compareThread = new Thread(() -> {
            // 等待连接就绪：轮询等待会阻塞线程，不能放在 EDT 上
            ConnectionWrapper srcWrapper = waitForConnection(knownWrappers[0], Side.SOURCE);
            if (srcWrapper == null || srcWrapper.getConnection() == null) {
                SwingUtilities.invokeLater(() -> {
                    structureComparing.set(false);
                    JOptionPane.showMessageDialog(this, "源数据库未连接，请先连接", "提示", JOptionPane.WARNING_MESSAGE);
                });
                return;
            }
            ConnectionWrapper tgtWrapper = waitForConnection(knownWrappers[1], Side.TARGET);
            if (tgtWrapper == null || tgtWrapper.getConnection() == null) {
                SwingUtilities.invokeLater(() -> {
                    structureComparing.set(false);
                    JOptionPane.showMessageDialog(this, "目标数据库未连接，请先连接", "提示", JOptionPane.WARNING_MESSAGE);
                });
                return;
            }
            try {
                StringBuilder allScripts = new StringBuilder();
                StringBuilder summaryDetailHtml = new StringBuilder();
                summaryDetailHtml.append("<html><body style='font-family:SansSerif;font-size:12px;'>");
                boolean hasAnyDiff = false;
                int totalDiffs = 0;
                
                for (String tableName : srcTables) {
                    List<DbConnector.ColumnDetail> srcCols = DbConnector.fetchColumnDetails(source, tableName, srcSchema);
                    List<DbConnector.ColumnDetail> tgtCols = DbConnector.fetchColumnDetails(target, tableName, tgtSchema);
                    
                    if (tgtCols.isEmpty()) {
                        // 目标表不存在
                        summaryDetailHtml.append("<p style='color:red;'><b>").append(tableName).append("</b>: 目标表不存在，需要创建</p>");
                        hasAnyDiff = true;
                        totalDiffs++;
                        continue;
                    }
                    
                    // 列差异
                    List<OmniKitService.ColumnDiff> diffs = syncService.compareTableStructure(srcCols, tgtCols, source, target);
                    
                    // 索引差异
                    List<DbConnector.IndexDetail> srcIndexes = DbConnector.fetchIndexes(source, tableName, srcSchema);
                    List<DbConnector.IndexDetail> tgtIndexes = DbConnector.fetchIndexes(target, tableName, tgtSchema);
                    List<OmniKitService.IndexDiff> indexDiffs = syncService.compareIndexes(srcIndexes, tgtIndexes, target.getDbType(), tgtSchema);
                    
                    boolean hasColDiff = !diffs.isEmpty();
                    boolean hasIdxDiff = !indexDiffs.isEmpty();
                    
                    if (!hasColDiff && !hasIdxDiff) {
                        summaryDetailHtml.append("<p style='color:green;'><b>").append(tableName).append("</b>: 结构一致 ✓</p>");
                    } else {
                        hasAnyDiff = true;
                        int tableDiffs = diffs.size() + indexDiffs.size();
                        totalDiffs += tableDiffs;
                        summaryDetailHtml.append("<p><b>").append(tableName).append("</b>: ").append(tableDiffs).append(" 处差异（列 ")
                                .append(diffs.size()).append(" / 索引 ").append(indexDiffs.size()).append("）</p>");
                        
                        // 列差异详情
                        if (hasColDiff) {
                            summaryDetailHtml.append("<ul>");
                            for (OmniKitService.ColumnDiff diff : diffs) {
                                String icon = diff.type == OmniKitService.DiffType.ADD_COLUMN ? "+"
                                        : diff.type == OmniKitService.DiffType.DROP_COLUMN ? "-"
                                                : diff.type == OmniKitService.DiffType.COMMENT_DIFF ? "💬" : "~";
                                String color = diff.type == OmniKitService.DiffType.ADD_COLUMN ? "green"
                                        : diff.type == OmniKitService.DiffType.DROP_COLUMN ? "red"
                                                : diff.type == OmniKitService.DiffType.COMMENT_DIFF ? "#6B7280" : "orange";
                                summaryDetailHtml.append("<li style='color:").append(color).append(";'>").append(icon).append(" ")
                                        .append(diff.type.getLabel()).append(": <code>").append(diff.columnName).append("</code>");
                                if (diff.type == OmniKitService.DiffType.MODIFY_COLUMN && diff.tgtColumn != null) {
                                    summaryDetailHtml.append(" (").append(diff.tgtColumn.dataType)
                                            .append(diff.tgtColumn.columnSize > 0 ? "(" + diff.tgtColumn.columnSize + ")" : "").append(" → ")
                                            .append(diff.srcColumn.dataType)
                                            .append(diff.srcColumn.columnSize > 0 ? "(" + diff.srcColumn.columnSize + ")" : "").append(")");
                                }
                                if (diff.type == OmniKitService.DiffType.COMMENT_DIFF && diff.tgtColumn != null && diff.srcColumn != null) {
                                    String tgtCmt =
                                            diff.tgtColumn.comment != null && !diff.tgtColumn.comment.isBlank() ? diff.tgtColumn.comment : "(空)";
                                    String srcCmt =
                                            diff.srcColumn.comment != null && !diff.srcColumn.comment.isBlank() ? diff.srcColumn.comment : "(空)";
                                    summaryDetailHtml.append(" (注释: \"").append(tgtCmt).append("\" → \"").append(srcCmt).append("\")");
                                }
                                summaryDetailHtml.append("</li>");
                            }
                            summaryDetailHtml.append("</ul>");
                        }
                        
                        // 索引差异详情
                        if (hasIdxDiff) {
                            summaryDetailHtml.append("<ul>");
                            for (OmniKitService.IndexDiff idxDiff : indexDiffs) {
                                String icon = idxDiff.type == OmniKitService.DiffType.ADD_INDEX ? "+"
                                        : idxDiff.type == OmniKitService.DiffType.DROP_INDEX ? "-" : "~";
                                String color = idxDiff.type == OmniKitService.DiffType.ADD_INDEX ? "green"
                                        : idxDiff.type == OmniKitService.DiffType.DROP_INDEX ? "red" : "orange";
                                summaryDetailHtml.append("<li style='color:").append(color).append(";'>").append(icon).append(" ")
                                        .append(idxDiff.type.getLabel()).append(": <code>").append(idxDiff.indexName).append("</code>").append(" (")
                                        .append(idxDiff.getColumnNames()).append(")");
                                if (idxDiff.isUnique()) {
                                    summaryDetailHtml.append(" <b>UNIQUE</b>");
                                }
                                summaryDetailHtml.append("</li>");
                            }
                            summaryDetailHtml.append("</ul>");
                        }
                        
                        // 生成 ALTER TABLE 脚本（含索引差异）
                        String alterScript = syncService.generateAlterScript(tableName, diffs, target.getDbType(), tgtSchema, indexDiffs);
                        allScripts.append(alterScript).append("\n");
                    }
                }
                summaryDetailHtml.append("</body></html>");
                StringBuilder summaryHtml = new StringBuilder();
                summaryHtml.append("<html><body style='font-family:SansSerif;font-size:13px;'>共检查 <b>").append(srcTables.size())
                        .append("</b> 个表");
                if (hasAnyDiff) {
                    summaryHtml.append("，发现 <b style='color:red;'>").append(totalDiffs).append("</b> 处差异");
                } else {
                    summaryHtml.append("，结构全部一致");
                }
                summaryHtml.append("</body></html>");
                final boolean finalHasDiff = hasAnyDiff;
                final String finalSummaryDetail = summaryDetailHtml.toString();
                final String finalSummary = summaryHtml.toString();
                final String finalScripts = allScripts.toString();
                
                SwingUtilities.invokeLater(() -> {
                    structureComparing.set(false);
                    showDiffResultDialog(finalSummaryDetail, finalSummary, finalScripts, finalHasDiff, target);
                });
                
            } catch (Exception ex) {
                log.error("表结构比较失败", ex);
                SwingUtilities.invokeLater(() -> {
                    structureComparing.set(false);
                    appendLog(UiConstants.LOG_ERROR + "表结构比较失败: " + ex.getMessage());
                    JOptionPane.showMessageDialog(DataSyncPanel.this, "比较失败: " + ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "compare-table-structure");
        compareThread.setDaemon(true);
        compareThread.start();
    }
    
    /**
     * 获取当前选中的 Schema（PostgreSQL）或 null（MySQL）
     */
    private String getSelectedSchema(Side side) {
        JComboBox<String> combo = side == Side.SOURCE ? srcSyncSchemaCombo : tgtSyncSchemaCombo;
        if (combo == null) {
            return null;
        }
        Object item = combo.getSelectedItem();
        if (item == null) {
            return null;
        }
        String schema = item.toString().trim();
        // 排除占位文本
        if (schema.startsWith("（")) {
            return null;
        }
        return schema;
    }
    
    /**
     * 弹窗展示结构差异结果和 ALTER 脚本
     */
    private void showDiffResultDialog(String summaryDetailHtml, String summaryHtml, String alterScript, boolean hasDiff, DataSource target) {
        FullscreenJDialog dialog = new FullscreenJDialog("DIFF_RESULT_DIALOG", ownerFrame, "表结构差异比较结果", false, 850, 750);
        LogUtil.clearLog(LogUtil.DIFF_SYNC_LOG_AREA);
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(12, 12, 12, 12));
        // 底部面板：差异摘要 + 按钮
        JPanel bottomPanel = new JPanel(new BorderLayout(0, 5));
        JPanel topPanel = new JPanel(new BorderLayout());
        topPanel.setBorder(BorderFactory.createTitledBorder("差异摘要"));
        JEditorPane summaryPane = new JEditorPane();
        summaryPane.setContentType("text/html");
        summaryPane.setEditable(false);
        summaryPane.setText(summaryHtml);
        topPanel.add(summaryPane, BorderLayout.NORTH);
        JEditorPane summaryDetailPane = new JEditorPane();
        summaryDetailPane.setBorder(BorderFactory.createEmptyBorder());
        summaryDetailPane.setContentType("text/html");
        summaryDetailPane.setEditable(false);
        summaryDetailPane.setText(summaryDetailHtml);
        JScrollPane summaryScroll = new JScrollPane(summaryDetailPane);
        summaryScroll.setBorder(BorderFactory.createEmptyBorder());
        summaryScroll.setPreferredSize(new Dimension(810, 150));
        topPanel.add(summaryScroll, BorderLayout.CENTER);
        mainPanel.add(topPanel, BorderLayout.NORTH);
        
        if (hasDiff && !alterScript.trim().isEmpty()) {
            // 中部：使用 JSplitPane 上下分栏（脚本 + 日志）
            JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
            splitPane.setResizeWeight(0.5);
            
            // 上侧：ALTER TABLE 脚本
            JTextArea scriptArea = new JTextArea();
            scriptArea.setFont(UiConstants.FONT_MONO_11);
            scriptArea.setEditable(false);
            scriptArea.setText(alterScript);
            scriptArea.setBackground(UiConstants.COLOR_LOG_BG);
            JScrollPane scriptScroll = new JScrollPane(scriptArea);
            scriptScroll.setBorder(BorderFactory.createTitledBorder("ALTER TABLE 同步脚本"));
            
            // 下侧：执行日志
            JScrollPane execLogScroll = new JScrollPane(LogUtil.DIFF_SYNC_LOG_AREA);
            execLogScroll.setBorder(BorderFactory.createTitledBorder("执行日志"));
            
            splitPane.setTopComponent(scriptScroll);
            splitPane.setBottomComponent(execLogScroll);
            mainPanel.add(splitPane, BorderLayout.CENTER);
            // 按钮行
            JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 5));
            JButton clearBtn = ButtonFactory.createDestructive("清空日志");
            clearBtn.addActionListener(e -> LogUtil.clearLog(LogUtil.DIFF_SYNC_LOG_AREA));
            btnPanel.add(clearBtn);
            JButton copyBtn = ButtonFactory.createSecondary("一键复制");
            copyBtn.addActionListener(e -> GlobalUtil.copy(alterScript, dialog));
            btnPanel.add(copyBtn);
            
            JButton applyBtn = ButtonFactory.createPrimary("应用到目标库");
            applyBtn.addActionListener(e -> {
                int confirm = JOptionPane.showConfirmDialog(dialog,
                        "确定要在目标库[" + target.getSourceName() + "]执行以下 ALTER TABLE 脚本吗？\n此操作将修改目标库表结构！", "确认执行",
                        JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (confirm == JOptionPane.YES_OPTION) {
                    applyBtn.setEnabled(false);
                    copyBtn.setEnabled(false);
                    LogUtil.appendLog("[INFO] ======== 开始执行结构同步脚本 ========", LogUtil.DIFF_SYNC_LOG_AREA);
                    executeAlterScript(alterScript, target.getDbType(), () -> {
                        SwingUtilities.invokeLater(() -> {
                            applyBtn.setEnabled(true);
                            copyBtn.setEnabled(true);
                        });
                    });
                }
            });
            btnPanel.add(applyBtn);
            btnPanel.add(Box.createHorizontalStrut(20));
            JButton closeBtn = ButtonFactory.createSecondary("关闭");
            closeBtn.addActionListener(e -> dialog.dispose());
            btnPanel.add(closeBtn);
            
            bottomPanel.add(btnPanel, BorderLayout.SOUTH);
        } else {
            JButton closeBtn = ButtonFactory.createSecondary("关闭");
            closeBtn.addActionListener(e -> dialog.dispose());
            JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
            btnPanel.add(closeBtn);
            bottomPanel.add(btnPanel, BorderLayout.SOUTH);
        }
        
        mainPanel.add(bottomPanel, BorderLayout.SOUTH);
        
        dialog.setContentPane(mainPanel);
        dialog.setVisible(true);
    }
    
    /**
     * 执行单条 SQL 并统计成功/失败数量，失败时记录错误信息与日志
     *
     * @return int[2]: [0]=成功条数, [1]=失败条数
     */
    private static int[] execCounted(Statement stmt, String sql, List<String> failSqlInfo) {
        try {
            stmt.executeUpdate(sql);
            LogUtil.appendLog(LogUtil.success("[OK] " + GlobalUtil.truncateSql(sql)), LogUtil.DIFF_SYNC_LOG_AREA);
            return new int[] {1, 0};
        } catch (SQLException ex) {
            failSqlInfo.add(sql + "，异常" + ex.getMessage());
            LogUtil.appendLog(LogUtil.failed(UiConstants.LOG_FAILED + ex.getMessage() + " | SQL: " + GlobalUtil.truncateSql(sql)),
                    LogUtil.DIFF_SYNC_LOG_AREA);
            log.error(sql + "，异常", ex);
            return new int[] {0, 1};
        }
    }
    
    /**
     * 在目标库执行 ALTER TABLE 脚本
     *
     * @param alterScript ALTER TABLE 脚本
     * @param tgtDbType   目标库类型
     * @param onComplete  执行完成回调（恢复按钮状态）
     */
    private void executeAlterScript(String alterScript, String tgtDbType, Runnable onComplete) {
        ConnectionWrapper wrapper = tgtConn;
        if (wrapper == null || wrapper.getConnection() == null) {
            LogUtil.appendLog("[ERROR] 目标库未连接", LogUtil.DIFF_SYNC_LOG_AREA);
            if (onComplete != null) {
                onComplete.run();
            }
            return;
        }
        
        new Thread(() -> {
            Connection conn = wrapper.getConnection();
            try (Statement stmt = conn.createStatement()) {
                conn.setAutoCommit(false);
                // 按分号拆分 SQL 语句，跳过空行和注释
                String[] rawStatements = alterScript.split(";");
                int executed = 0;
                int failed = 0;
                String currentPgTable = null; // PG 模式下跟踪当前表名
                List<String> failSqlInfo = new ArrayList<>();
                for (String raw : rawStatements) {
                    // 清洗每段：去掉注释行，提取真正的 SQL
                    String sql = GlobalUtil.cleanSql(raw);
                    if (sql == null) {
                        continue; // 纯注释或空
                    }
                    // 处理 PG 的多条语句合并（用 \n    缩进分隔的子语句，如 ALTER COLUMN）
                    if (DbType.fromString(tgtDbType) == DbType.POSTGRESQL) {
                        // 如果是完整的 ALTER TABLE 语句，记录表名
                        if (sql.startsWith("ALTER TABLE")) {
                            currentPgTable = GlobalUtil.extractTableNameFromAlter(sql);
                        }
                        // COMMENT ON COLUMN / CREATE INDEX / DROP INDEX 是独立语句，直接执行
                        if (sql.startsWith("COMMENT ON COLUMN") || sql.startsWith("CREATE ") || sql.startsWith("DROP INDEX")) {
                            int[] r = execCounted(stmt, sql, failSqlInfo);
                            executed += r[0];
                            failed += r[1];
                            continue;
                        }
                        
                        // 按 \n    (4空格缩进) 拆分为独立子语句
                        String[] subStatements = sql.split("\n    ");
                        for (int i = 0; i < subStatements.length; i++) {
                            String subSql = subStatements[i].trim();
                            if (subSql.isEmpty()) {
                                continue;
                            }
                            if (i == 0) {
                                // 第一条子语句：保持原样（可能是完整 ALTER TABLE 或独立子句）
                                // 如果不是 ALTER TABLE 也不是 COMMENT ON COLUMN，需要补表名前缀
                                if (!subSql.startsWith("ALTER TABLE") && !subSql.startsWith("COMMENT ON COLUMN") && currentPgTable != null) {
                                    subSql = "ALTER TABLE " + currentPgTable + " " + subSql;
                                }
                            } else {
                                // 后续子语句：补 "ALTER TABLE xxx " 前缀
                                if (currentPgTable != null) {
                                    subSql = "ALTER TABLE " + currentPgTable + " " + subSql;
                                }
                            }
                            
                            int[] r = execCounted(stmt, subSql, failSqlInfo);
                            executed += r[0];
                            failed += r[1];
                        }
                    } else {
                        // MySQL 模式：直接执行
                        int[] r = execCounted(stmt, sql, failSqlInfo);
                        executed += r[0];
                        failed += r[1];
                    }
                }
                conn.commit();
                final int finalExecuted = executed;
                final int finalFailed = failed;
                SwingUtilities.invokeLater(() -> {
                    LogUtil.appendLog(LogUtil.success("[STRUCT SYNC] 执行完成: 成功 " + finalExecuted + " 条, 失败 " + finalFailed + " 条"),
                            LogUtil.DIFF_SYNC_LOG_AREA);
                    if (finalFailed == 0) {
                        LogUtil.appendLog(LogUtil.success(UiConstants.LOG_SUCCESS + "表结构同步成功！共执行 " + finalExecuted + " 条 ALTER 语句"),
                                LogUtil.DIFF_SYNC_LOG_AREA);
                    } else {
                        if (finalExecuted > 0) {
                            LogUtil.appendLog(LogUtil.warn("[WARN] 部分语句执行失败，成功: " + finalExecuted + " 条, 失败: " + finalFailed + " 条"),
                                    LogUtil.DIFF_SYNC_LOG_AREA);
                        }
                    }
                    failSqlInfo.forEach(s -> LogUtil.appendLog(LogUtil.failed(UiConstants.LOG_FAILED + s), LogUtil.DIFF_SYNC_LOG_AREA));
                    // 同时写入主窗口日志
                    appendLog("[STRUCT SYNC] 执行完成: 成功 " + finalExecuted + " 条, 失败 " + finalFailed + " 条");
                    if (onComplete != null) {
                        onComplete.run();
                    }
                });
                
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                SwingUtilities.invokeLater(() -> {
                    LogUtil.appendLog(LogUtil.failed(UiConstants.LOG_ERROR + "结构同步失败: " + ex.getMessage()), LogUtil.DIFF_SYNC_LOG_AREA);
                    appendLog(LogUtil.failed(UiConstants.LOG_ERROR + "结构同步失败: " + ex.getMessage()));
                    if (onComplete != null) {
                        onComplete.run();
                    }
                });
            } finally {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {
                }
            }
        }).start();
    }
}
