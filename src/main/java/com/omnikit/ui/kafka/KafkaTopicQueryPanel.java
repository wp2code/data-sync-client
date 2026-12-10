package com.omnikit.ui.kafka;

import com.omnikit.components.ButtonFactory;
import com.omnikit.components.ChildLayoutPanel;
import com.omnikit.components.ComboWithButton;
import com.omnikit.core.KafkaPushService;
import com.omnikit.model.KafkaConnection;
import com.omnikit.ui.UiConstants;
import com.omnikit.util.LogUtil;
import java.awt.*;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableRowSorter;

/**
 * Topic 数据查询组件（独立页签）— Topic 由外层面板顶部的共用选择框决定， 按最新/最早查询指定条数，结果以表格展示，表头：Partition | Offset | Key | Value | Headers | Timestamp
 */
public class KafkaTopicQueryPanel extends JPanel {
    
    private static final SimpleDateFormat TIME_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
    
    /**
     * 消息头 JSON 序列化器（ObjectMapper 线程安全，静态复用）
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper HEADER_JSON_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();
    
    /**
     * 获取当前选中的 Kafka 连接（由外层面板提供）
     */
    private final Supplier<KafkaConnection> connectionSupplier;
    
    /**
     * 获取当前选中的 Topic（与消息推送页签共用外层面板顶部的选择框）
     */
    private final Supplier<String> topicSupplier;
    
    /**
     * 日志回调（写入外层面板的日志区）
     */
    private final Consumer<String> logConsumer;
    
    // ── UI 组件 ──
    /**
     * 查询条数：下拉可选 50/100/200/500，也可手动输入任意正整数
     */
    private JComboBox<String> limitCombo;
    
    private JComboBox<String> positionCombo;
    
    /**
     * 不参照消费组判断消费状态的选项
     */
    private static final String NO_GROUP = "（不判断消费状态）";
    
    /**
     * 消费组下拉：从集群拉取，选择后按该组已提交位点判断消息是否已消费
     */
    private JComboBox<String> groupCombo;
    
    /**
     * 程序化刷新消费组下拉时抑制联动
     */
    private boolean suppressGroupEvents = false;
    
    /**
     * 当前参照消费组对本次查询结果各分区的已提交位点
     */
    private Map<Integer, Long> consumedOffsets = Map.of();
    
    /**
     * 本次查询是否参照了消费组（区分"未选择组"与"组无提交位点"）
     */
    private boolean consumeStatusEnabled = false;
    
    /**
     * 本次查询结果对应的 Topic，用于异步结果过期判断
     */
    private String currentTopic;
    
    private record QueryResult(List<KafkaPushService.KafkaMessage> messages, Map<Integer, Long> committedOffsets,
            String consumeStatusError) {
    }
    
    private JButton queryBtn;
    
    // ── Key / Value 筛选 ──
    private JTextField keyFilterField;
    
    private JTextField valueFilterField;
    
    /**
     * 最近一次查询到的全部消息（筛选前的完整数据）
     */
    private List<KafkaPushService.KafkaMessage> allMessages = List.of();
    
    private DefaultTableModel tableModel;
    
    private JTable messageTable;
    
    /**
     * 表格标题栏：查询后动态携带当前 Topic，突出显示结果来源
     */
    private TitledBorder listBorder;
    
    private JScrollPane listScroll;
    
    private JLabel statusLabel;
    
    public KafkaTopicQueryPanel(Supplier<KafkaConnection> connectionSupplier, Supplier<String> topicSupplier, Consumer<String> logConsumer) {
        this.connectionSupplier = connectionSupplier;
        this.topicSupplier = topicSupplier;
        this.logConsumer = logConsumer;
        initUI();
    }
    
    /**
     * 清空查询结果：连接或 Topic 切换后旧数据不再适用，清空表格与缓存数据
     */
    public void clearResults() {
        allMessages = List.of();
        consumedOffsets = Map.of();
        consumeStatusEnabled = false;
        currentTopic = null;
        tableModel.setRowCount(0);
        listBorder.setTitle("消息列表（双击列复制，Value / Headers 双击查看详情）");
        listScroll.repaint();
        setStatus(" ");
    }
    
    private void initUI() {
        setLayout(new BorderLayout(6, 6));
        // 页签内容与页签线之间留出间距，避免操作组件紧贴页签线
        setBorder(new EmptyBorder(10, 12, 4, 12));
        
        // ── 顶栏单行：查询条件 + 消费组 + Key / Value 筛选（Topic 取自外层顶部共用选择框） ──
        limitCombo = new JComboBox<>(new String[] {"50", "100", "200", "500"});
        limitCombo.setEditable(true);
        limitCombo.setSelectedItem("50");
        limitCombo.setPreferredSize(new Dimension(72, 28));
        limitCombo.setToolTipText("选择或输入查询条数（大于 0 的整数），回车生效");
        // 回车或选择候选项后立即触发查询（可编辑下拉的 ActionEvent 在回车与选择时均会触发）
        limitCombo.addActionListener(e -> queryTopicData());
        positionCombo = new JComboBox<>(new String[] {"最新", "最早"});
        positionCombo.setPreferredSize(new Dimension(64, 28));
        queryBtn = ButtonFactory.createPill("查询数据", UiConstants.COLOR_SUCCESS, UiConstants.COLOR_SUCCESS_LIGHT);
        queryBtn.addActionListener(e -> queryTopicData());
        
        groupCombo = new JComboBox<>(new String[] {NO_GROUP});
        groupCombo.setEditable(true);
        groupCombo.setToolTipText("选择集群中的消费组，按该组已提交位点判断每条消息是否已消费；也可手动输入组名");
        groupCombo.addActionListener(e -> {
            if (!suppressGroupEvents) {
                updateConsumeStatus();
            }
        });
        // 下拉 + 刷新按钮组合为一个整体组件（与 Topic 选择使用同一组件）
        ComboWithButton<String> groupSelector = new ComboWithButton<>(groupCombo, "刷新", "重新加载当前 Topic 的消费组", 200);
        groupSelector.getButton().addActionListener(e -> refreshConsumerGroups(connectionSupplier.get()));
        
        keyFilterField = new JTextField(10);
        keyFilterField.setToolTipText("按 Key 包含关键字筛选（不区分大小写）");
        valueFilterField = new JTextField(12);
        valueFilterField.setToolTipText("按 Value 包含关键字筛选（不区分大小写）");
        DocumentListener filterListener = new DocumentListener() {
            @Override
            public void insertUpdate(javax.swing.event.DocumentEvent e) {
                applyFilter();
            }
            
            @Override
            public void removeUpdate(javax.swing.event.DocumentEvent e) {
                applyFilter();
            }
            
            @Override
            public void changedUpdate(javax.swing.event.DocumentEvent e) {
                applyFilter();
            }
        };
        keyFilterField.getDocument().addDocumentListener(filterListener);
        valueFilterField.getDocument().addDocumentListener(filterListener);
        JButton clearFilterBtn = ButtonFactory.createLink("清空筛选");
        clearFilterBtn.addActionListener(e -> {
            keyFilterField.setText("");
            valueFilterField.setText("");
        });
        
        ChildLayoutPanel headerRow = new ChildLayoutPanel(new Insets(0, 4, 4, 4), ChildLayoutPanel.LayoutType.RIGHT);
        headerRow.add(new JLabel("查询："));
        headerRow.add(limitCombo);
        headerRow.add(new JLabel("条"));
        headerRow.add(positionCombo);
        headerRow.add(queryBtn);
        headerRow.add(new JLabel("消费组："));
        headerRow.add(groupSelector);
        headerRow.add(new JLabel("筛选 Key："));
        headerRow.add(keyFilterField);
        headerRow.add(new JLabel("Value："));
        headerRow.add(valueFilterField);
        headerRow.add(clearFilterBtn);
        
        JPanel headerPanel = new JPanel(new BorderLayout());
        headerPanel.add(headerRow, BorderLayout.EAST);
        add(headerPanel, BorderLayout.NORTH);
        
        // ── 中部：消息表格 ──
        tableModel = new DefaultTableModel(new Object[] {"Partition", "Offset", "Key", "Value", "Headers", "消费状态", "Timestamp"}, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        messageTable = new JTable(tableModel);
        messageTable.setFont(UiConstants.FONT_MONO_12);
        messageTable.setRowHeight(24);
        messageTable.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        // 点击表头排序（Timestamp 为定长格式化文本，字典序即时间序）
        messageTable.setAutoCreateRowSorter(true);
        // 允许按单元格选中，配合 Ctrl+C 复制选中内容（如 Key）
        messageTable.setRowSelectionAllowed(true);
        messageTable.setColumnSelectionAllowed(true);
        messageTable.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION);
        messageTable.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("control C"), "copySelectedCell");
        messageTable.getActionMap().put("copySelectedCell", new javax.swing.AbstractAction() {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                int viewRow = messageTable.getSelectedRow();
                int viewCol = messageTable.getSelectedColumn();
                if (viewRow < 0 || viewCol < 0) {
                    return;
                }
                Object cellValue = messageTable.getValueAt(viewRow, viewCol);
                if (cellValue != null) {
                    java.awt.datatransfer.StringSelection selection = new java.awt.datatransfer.StringSelection(cellValue.toString());
                    java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(selection, null);
                    setStatus("已复制选中单元格内容");
                }
            }
        });
        // 双击复制单元格内容（Value / Headers 除外，这两列双击弹出详情，JSON 格式化 / 文本两种显示）
        messageTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2) {
                    return;
                }
                int row = messageTable.rowAtPoint(e.getPoint());
                int col = messageTable.columnAtPoint(e.getPoint());
                if (row < 0 || col < 0) {
                    return;
                }
                int modelCol = messageTable.convertColumnIndexToModel(col);
                int modelRow = messageTable.convertRowIndexToModel(row);
                Object cellValue = tableModel.getValueAt(modelRow, modelCol);
                String text = cellValue == null ? "" : cellValue.toString();
                // Value / Headers 列双击仅弹出详情，不复制；其余列双击复制该单元格内容
                if (modelCol == 3 || modelCol == 4) {
                    Object offsetValue = tableModel.getValueAt(modelRow, 1);
                    java.awt.Frame owner = (java.awt.Frame) javax.swing.SwingUtilities.getAncestorOfClass(java.awt.Frame.class,
                            KafkaTopicQueryPanel.this);
                    if (modelCol == 4) {
                        if (text.isEmpty()) {
                            setStatus("该消息没有消息头");
                        } else {
                            new KafkaValueDialog(owner, "消息头（offset=" + offsetValue + "）", text).setVisible(true);
                        }
                    } else {
                        new KafkaValueDialog(owner, "消息内容（offset=" + offsetValue + "）", text).setVisible(true);
                    }
                    return;
                }
                if (!text.isEmpty()) {
                    java.awt.datatransfer.StringSelection selection = new java.awt.datatransfer.StringSelection(text);
                    java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(selection, null);
                    String preview = text.length() > 30 ? text.substring(0, 30) + "…" : text;
                    setStatus("已复制 " + tableModel.getColumnName(modelCol) + "：" + preview);
                } else {
                    setStatus("该单元格为空，未复制");
                }
            }
        });
        setColumnWidths();
        // Timestamp 列表头始终显示排序箭头：未按该列排序时显示升序箭头提示可点击
        TableCellRenderer defaultHeaderRenderer = messageTable.getTableHeader().getDefaultRenderer();
        Icon sortHintIcon = createSortHintIcon();
        messageTable.getColumnModel().getColumn(6).setHeaderRenderer((table, value, isSelected, hasFocus, row, column) -> {
            Component comp = defaultHeaderRenderer.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            int modelColumn = table.convertColumnIndexToModel(column);
            boolean sortedHere = false;
            RowSorter<?> rowSorter = table.getRowSorter();
            if (rowSorter != null) {
                for (RowSorter.SortKey sortKey : rowSorter.getSortKeys()) {
                    if (sortKey.getColumn() == modelColumn && sortKey.getSortOrder() != SortOrder.UNSORTED) {
                        sortedHere = true;
                        break;
                    }
                }
            }
            if (!sortedHere && comp instanceof JLabel label) {
                label.setIcon(sortHintIcon);
                label.setHorizontalTextPosition(SwingConstants.LEFT);
            }
            return comp;
        });
        // 消费状态列：已消费绿色 / 未消费橙色 / 未判断灰色
        messageTable.getColumnModel().getColumn(5).setCellRenderer(new javax.swing.table.DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                    boolean hasFocus, int row, int column) {
                Component comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
                if (!isSelected && comp instanceof JLabel label) {
                    String text = value == null ? "" : value.toString();
                    if ("已消费".equals(text)) {
                        label.setForeground(UiConstants.COLOR_SUCCESS);
                    } else if ("未消费".equals(text)) {
                        label.setForeground(UiConstants.COLOR_WARNING);
                    } else {
                        label.setForeground(UiConstants.COLOR_NEUTRAL);
                    }
                }
                return comp;
            }
        });
        JScrollPane scroll = new JScrollPane(messageTable);
        // 表格标题动态携带当前查询的 Topic，突出显示本次结果来自哪个 Topic
        listBorder = BorderFactory.createTitledBorder("消息列表（双击列复制，Value / Headers 双击查看详情）");
        listBorder.setTitleFont(UiConstants.FONT_SANS_12.deriveFont(Font.BOLD));
        scroll.setBorder(BorderFactory.createCompoundBorder(listBorder, new EmptyBorder(0, 1, 0, 1)));
        listScroll = scroll;
        add(scroll, BorderLayout.CENTER);
        
        statusLabel = new JLabel(" ");
        statusLabel.setFont(UiConstants.FONT_SANS_11);
        statusLabel.setBorder(new EmptyBorder(2, 4, 2, 4));
        add(statusLabel, BorderLayout.SOUTH);
    }
    
    /**
     * 排序提示箭头：优先使用主题自带升序图标，缺失时回退为自绘小三角
     */
    private static Icon createSortHintIcon() {
        Icon icon = UIManager.getIcon("Table.ascendingSortIcon");
        if (icon != null) {
            return icon;
        }
        return new Icon() {
            @Override
            public int getIconWidth() {
                return 8;
            }
            
            @Override
            public int getIconHeight() {
                return 8;
            }
            
            @Override
            public void paintIcon(Component c, Graphics g, int x, int y) {
                g.setColor(java.awt.Color.GRAY);
                int cx = x + getIconWidth() / 2;
                g.drawLine(cx - 3, y + 5, cx, y + 2);
                g.drawLine(cx, y + 2, cx + 3, y + 5);
                g.drawLine(cx - 3, y + 6, cx + 3, y + 6);
            }
        };
    }
    
    private void setColumnWidths() {
        int[] widths = {80, 100, 160, 500, 220, 90, 180};
        for (int i = 0; i < widths.length && i < messageTable.getColumnCount(); i++) {
            messageTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
    }
    
    /**
     * 读取查询条数：下拉选中项或手动输入，需为大于 0 的整数（不设上限）。
     * 非法输入时给出提示并返回 -1，不发起查询。
     */
    private int readLimit() {
        Object editorValue = limitCombo.getEditor().getItem();
        String text = editorValue != null ? editorValue.toString().trim() : "";
        try {
            int limit = Integer.parseInt(text);
            if (limit > 0) {
                // 用编辑器回填，避免 setSelectedItem 再次触发 ActionEvent 造成递归查询
                limitCombo.getEditor().setItem(String.valueOf(limit));
                return limit;
            }
        } catch (NumberFormatException ignored) {
        }
        String message = "查询条数请输入大于 0 的整数";
        setStatus(message);
        logConsumer.accept(LogUtil.warn("[KAFKA] " + message));
        return -1;
    }

    /**
     * 当前选择的参照消费组 ID；未选择（或手动输入为空）时返回 null
     */
    private String selectedGroupId() {
        Object item = groupCombo.getEditor().getItem();
        if (item == null) {
            return null;
        }
        String group = item.toString().trim();
        return group.isEmpty() || NO_GROUP.equals(group) ? null : group;
    }

    /**
     * 从集群拉取消费组列表并填充下拉框（异步，失败时仅记日志，不打断查询）
     */
    public void refreshConsumerGroups(KafkaConnection conn) {
        if (conn == null || conn.getId() == null) {
            resetGroupCombo();
            return;
        }
        String topic = topicSupplier.get();
        if (topic == null || topic.isBlank()) {
            resetGroupCombo();
            return;
        }
        String previous = selectedGroupId();
        new SwingWorker<List<String>, Void>() {
            @Override
            protected List<String> doInBackground() throws Exception {
                return KafkaPushService.listConsumerGroupsForTopic(conn, topic);
            }

            @Override
            protected void done() {
                if (connectionSupplier.get() != conn || !Objects.equals(topic, topicSupplier.get())) {
                    return;
                }
                try {
                    List<String> groups = get();
                    suppressGroupEvents = true;
                    try {
                        groupCombo.removeAllItems();
                        groupCombo.addItem(NO_GROUP);
                        groups.forEach(groupCombo::addItem);
                        if (previous != null && groups.contains(previous)) {
                            groupCombo.setSelectedItem(previous);
                        } else {
                            groupCombo.setSelectedItem(NO_GROUP);
                            consumedOffsets = Map.of();
                            consumeStatusEnabled = false;
                            applyFilter();
                        }
                    } finally {
                        suppressGroupEvents = false;
                    }
                } catch (Exception ex) {
                    logConsumer.accept(LogUtil.warn("[KAFKA] 查询消费组失败：" + KafkaPushService.friendlyError(ex)));
                }
            }
        }.execute();
    }

    private void resetGroupCombo() {
        suppressGroupEvents = true;
        try {
            groupCombo.removeAllItems();
            groupCombo.addItem(NO_GROUP);
            groupCombo.setSelectedItem(NO_GROUP);
        } finally {
            suppressGroupEvents = false;
        }
        consumedOffsets = Map.of();
        consumeStatusEnabled = false;
    }

    /**
     * 仅重新拉取已提交位点并刷新消费状态列（消息不重新查询）
     */
    private void updateConsumeStatus() {
        if (allMessages.isEmpty()) {
            return;
        }
        KafkaConnection conn = connectionSupplier.get();
        String groupId = selectedGroupId();
        String topic = topicSupplier.get();
        if (conn == null || groupId == null || topic == null || topic.isEmpty()) {
            consumedOffsets = Map.of();
            consumeStatusEnabled = groupId != null;
            applyFilter();
            return;
        }
        new SwingWorker<Map<Integer, Long>, Void>() {
            @Override
            protected Map<Integer, Long> doInBackground() throws Exception {
                return KafkaPushService.getCommittedOffsets(conn, groupId, topic);
            }

            @Override
            protected void done() {
                if (connectionSupplier.get() != conn || !Objects.equals(groupId, selectedGroupId())
                        || !Objects.equals(topic, topicSupplier.get())) {
                    return;
                }
                try {
                    consumedOffsets = get();
                    consumeStatusEnabled = true;
                    applyFilter();
                } catch (Exception ex) {
                    logConsumer.accept(LogUtil.warn("[KAFKA] 读取消费组 " + groupId + " 位点失败："
                            + KafkaPushService.friendlyError(ex)));
                }
            }
        }.execute();
    }

    private void queryTopicData() {
        // 上一次查询尚未结束时忽略重复触发（如回车与下拉选择事件叠加）
        if (!queryBtn.isEnabled()) {
            return;
        }
        KafkaConnection conn = connectionSupplier.get();
        if (conn == null || conn.getId() == null) {
            logConsumer.accept(LogUtil.warn("[KAFKA] 请先在顶部选择 Kafka 连接"));
            return;
        }
        String topic = topicSupplier.get();
        if (topic == null || topic.isEmpty()) {
            logConsumer.accept(LogUtil.warn("[KAFKA] 请在顶部选择或输入要查询的 Topic"));
            return;
        }
        int limit = readLimit();
        if (limit < 0) {
            return;
        }
        boolean latest = positionCombo.getSelectedIndex() == 0;
        String groupId = selectedGroupId();
        // 突出显示本次查询使用的 Topic：日志加粗 + 表格标题栏携带 Topic
        logConsumer.accept(LogUtil.warn("[KAFKA] 查询 Topic 数据 → <b>" + topic + "</b>（" + (latest ? "最新" : "最早") + " " + limit + " 条"
                + (groupId == null ? "" : "，消费组 " + groupId) + "）"));
        listBorder.setTitle("消息列表（双击列复制，Value / Headers 双击查看详情）— Topic: " + topic);
        listScroll.repaint();
        queryBtn.setEnabled(false);
        setStatus("正在查询 Topic 数据 ...");
        
        new SwingWorker<QueryResult, Void>() {
            @Override
            protected QueryResult doInBackground() throws Exception {
                List<KafkaPushService.KafkaMessage> messages = KafkaPushService.queryTopicMessages(conn, topic, limit, latest);
                Map<Integer, Long> committed = Map.of();
                String consumeError = null;
                if (groupId != null) {
                    try {
                        committed = KafkaPushService.getCommittedOffsets(conn, groupId, topic);
                    } catch (Exception ex) {
                        consumeError = KafkaPushService.friendlyError(ex);
                    }
                }
                return new QueryResult(messages, committed, consumeError);
            }
            
            @Override
            protected void done() {
                queryBtn.setEnabled(true);
                // 查询期间连接或 Topic 已切换，过期结果丢弃并清空
                if (connectionSupplier.get() != conn || !topic.equals(topicSupplier.get())) {
                    logConsumer.accept(LogUtil.warn("[KAFKA] 查询期间已切换连接/Topic，本次查询结果已丢弃"));
                    clearResults();
                    return;
                }
                try {
                    QueryResult result = get();
                    currentTopic = topic;
                    consumeStatusEnabled = groupId != null;
                    fillTable(result.messages(), result.committedOffsets());
                    if (result.consumeStatusError() != null) {
                        logConsumer.accept(LogUtil.warn("[KAFKA] 读取消费组 " + groupId + " 位点失败：" + result.consumeStatusError()));
                    }
                    logConsumer.accept(LogUtil.success("[KAFKA] 查询完成，共 " + result.messages().size() + " 条消息 → Topic: <b>" + topic + "</b>"));
                    setStatus("查询完成 → Topic: " + topic + "，共 " + result.messages().size() + " 条消息");
                } catch (Exception ex) {
                    logConsumer.accept(LogUtil.failed("[KAFKA] 查询失败：" + KafkaPushService.friendlyError(ex)));
                    setStatus("查询失败：" + ex.getMessage());
                }
            }
        }.execute();
    }
    
    private void fillTable(List<KafkaPushService.KafkaMessage> messages, Map<Integer, Long> committedOffsets) {
        allMessages = messages;
        consumedOffsets = committedOffsets;
        applyFilter();
        // 点击查询后重置全部排序：默认按 Timestamp 降序（Timestamp 为定长格式化文本，字典序即时间序）
        TableRowSorter<DefaultTableModel> sorter = new TableRowSorter<>(tableModel);
        messageTable.setRowSorter(sorter);
        sorter.setSortKeys(List.of(new RowSorter.SortKey(6, SortOrder.DESCENDING)));
        sorter.sort();
    }
    
    /**
     * 按筛选关键字重建表格数据：Key / Value 不区分大小写的包含匹配，任一为空则该维度不过滤
     */
    private void applyFilter() {
        String keyText = keyFilterField.getText().trim().toLowerCase();
        String valueText = valueFilterField.getText().trim().toLowerCase();
        tableModel.setRowCount(0);
        int shown = 0;
        for (KafkaPushService.KafkaMessage message : allMessages) {
            boolean keyOk = keyText.isEmpty() || (message.key() != null && message.key().toLowerCase().contains(keyText));
            boolean valueOk = valueText.isEmpty() || (message.value() != null && message.value().toLowerCase().contains(valueText));
            if (keyOk && valueOk) {
                tableModel.addRow(
                        new Object[] {message.partition(), message.offset(), message.key(), message.value(), formatHeaders(message.headers()),
                                consumeStatus(message), TIME_FORMAT.format(new Date(message.timestamp()))});
                shown++;
            }
        }
        if (shown != allMessages.size()) {
            setStatus("显示 " + shown + " / " + allMessages.size() + " 条（筛选生效）");
        } else if (!allMessages.isEmpty()) {
            setStatus("共 " + allMessages.size() + " 条消息");
        }
    }
    
    /**
     * 消费状态：已提交位点大于消息 offset 视为该消费组已消费。
     * committed offset 表示下一条待消费位置，因此 offset < committed 即已消费。
     */
    private String consumeStatus(KafkaPushService.KafkaMessage message) {
        if (!consumeStatusEnabled) {
            return "—";
        }
        Long committed = consumedOffsets.get(message.partition());
        return committed != null && message.offset() < committed ? "已消费" : "未消费";
    }

    private void setStatus(String message) {
        statusLabel.setText(message);
    }
    
    /**
     * 消息头格式化为 JSON 文本（与消息头输入格式一致，便于复制复用）；无消息头时返回空串
     */
    private static String formatHeaders(java.util.Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return "";
        }
        com.fasterxml.jackson.databind.node.ObjectNode node = HEADER_JSON_MAPPER.createObjectNode();
        headers.forEach(node::put);
        return node.toString();
    }
}
