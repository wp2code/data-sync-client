package com.omnikit.ui.datasync;

import com.omnikit.components.ButtonFactory;
import com.omnikit.components.FullscreenJDialog;
import com.omnikit.model.SyncTemplate;
import com.omnikit.ui.UiConstants;
import java.awt.*;
import java.awt.event.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.DefaultTableModel;
import lombok.Getter;
import lombok.Setter;

/**
 * 模板选择弹窗：列出全部已保存的同步模板（名称、源库、目标库、表数、规则摘要与备注）， 选中后点「按模板同步」直接按模板记录的源/目标、库、表与规则同步，不需要在主界面选择源数据库和目标数据库。
 *
 * @author liuweiping
 * @date 2026-12-14
 **/
public class SyncTemplateDialog extends FullscreenJDialog {
    
    /**
     * 表格列：模板名称 / 源库 / 目标库 / 表数 / 规则 / 备注（备注放最后一列，不占前面的关键信息位置）
     */
    private static final String[] COLUMNS = {"模板名称", "源库（数据源 / 库 / 模式）", "目标库（数据源 / 库 / 模式）", "表数", "规则", "备注"};
    
    /**
     * 模板删除回调；为 null 时删除不可用
     */
    private final Deleter deleter;
    
    /**
     * 当前列表里的模板（名称 → 模板），删除后同步移除
     */
    private final Map<String, SyncTemplate> templates;
    
    private final DefaultTableModel tableModel;
    
    private final JTable table;
    
    private final JButton deleteBtn;
    
    private final JButton confirmBtn;
    
    private SyncTemplate selected;
    @Getter
    @Setter
    private boolean confirmed;
    
    /**
     * @param owner     宿主窗口
     * @param templates 已保存的模板（名称 → 模板），按展示顺序排列
     * @param deleter   删除模板的回调，可为 null
     */
    public SyncTemplateDialog(Frame owner, Map<String, SyncTemplate> templates, Deleter deleter) {
        super("SYNC_TEMPLATE", owner, "按模板同步", true, 1000, 520);
        this.deleter = deleter;
        this.templates = templates == null ? new LinkedHashMap<>() : new LinkedHashMap<>(templates);
        
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(12, 12, 12, 12));
        
        JLabel hintLabel = new JLabel(
                "选择已保存的模板后点「按模板同步」：直接使用模板里的源库、目标库、表与规则，不需要在主界面选择源数据库和目标数据库。");
        hintLabel.setFont(UiConstants.FONT_SANS_12);
        hintLabel.setForeground(UiConstants.COLOR_NEUTRAL);
        mainPanel.add(hintLabel, BorderLayout.NORTH);
        
        tableModel = new DefaultTableModel(COLUMNS, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        table = new JTable(tableModel) {
            @Override
            public String getToolTipText(MouseEvent event) {
                String tip = cellToolTipFor(rowAtPoint(event.getPoint()), columnAtPoint(event.getPoint()));
                return tip != null ? tip : super.getToolTipText(event);
            }
        };
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFont(UiConstants.FONT_MONO_12);
        table.setRowHeight(24);
        table.setFillsViewportHeight(true);
        table.getTableHeader().setFont(UiConstants.FONT_SANS_12);
        table.getColumnModel().getColumn(0).setPreferredWidth(130);
        table.getColumnModel().getColumn(1).setPreferredWidth(190);
        table.getColumnModel().getColumn(2).setPreferredWidth(190);
        table.getColumnModel().getColumn(3).setPreferredWidth(50);
        table.getColumnModel().getColumn(4).setPreferredWidth(230);
        table.getColumnModel().getColumn(5).setPreferredWidth(150);
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateButtonState();
            }
        });
        // 双击与点「按模板同步」一致
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && table.getSelectedRow() >= 0) {
                    confirmSelection();
                }
            }
        });
        mainPanel.add(new JScrollPane(table), BorderLayout.CENTER);
        
        deleteBtn = ButtonFactory.createDestructive("删除模板");
        deleteBtn.setToolTipText("删除当前选中的模板（模板里保存的规则与筛选条件快照会一并删除）");
        deleteBtn.setEnabled(false);
        deleteBtn.addActionListener(e -> deleteSelected());
        confirmBtn = ButtonFactory.createPrimary("按模板同步");
        confirmBtn.setToolTipText("按选中模板记录的源库、目标库、表与规则确认并执行同步");
        confirmBtn.setEnabled(false);
        confirmBtn.addActionListener(e -> confirmSelection());
        JButton cancelBtn = ButtonFactory.createSecondary("取消");
        cancelBtn.addActionListener(e -> dispose());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(deleteBtn);
        buttons.add(confirmBtn);
        buttons.add(cancelBtn);
        mainPanel.add(buttons, BorderLayout.SOUTH);
        
        refreshRows(null);
        
        setContentPane(mainPanel);
        setLocationRelativeTo(owner);
    }
    
    /**
     * 确认后选中的模板；取消或未选中时为 null
     */
    public SyncTemplate getSelectedTemplate() {
        return confirmed ? selected : null;
    }
    
    /**
     * 刷新表格行并选中指定模板；指定项不存在时默认选第一行
     */
    private void refreshRows(String preferredName) {
        tableModel.setRowCount(0);
        for (SyncTemplate template : templates.values()) {
            tableModel.addRow(new Object[] {template.getName(),
                    describeEndpoint(template.getSourceName(), template.getSourceDb(), template.getSourceSchema()),
                    describeEndpoint(template.getTargetName(), template.getTargetDb(), template.getTargetSchema()),
                    template.getTables().size(), describeRules(template), template.getRemark()});
        }
        int targetRow = -1;
        if (preferredName != null) {
            targetRow = new ArrayList<>(templates.keySet()).indexOf(preferredName);
        }
        if (targetRow < 0 && tableModel.getRowCount() > 0) {
            targetRow = 0;
        }
        if (targetRow >= 0) {
            table.setRowSelectionInterval(targetRow, targetRow);
        }
        updateButtonState();
    }
    
    private void updateButtonState() {
        int selectedRow = table.getSelectedRow();
        boolean hasSelection = selectedRow >= 0 && selectedRow < tableModel.getRowCount();
        confirmBtn.setEnabled(hasSelection);
        deleteBtn.setEnabled(hasSelection && deleter != null);
    }
    
    /**
     * 确认选中的模板：未选中或模板已不存在时提示，确认后关闭弹窗
     */
    boolean confirmSelection() {
        int row = table.getSelectedRow();
        if (row < 0 || row >= tableModel.getRowCount()) {
            JOptionPane.showMessageDialog(this, "请先选择一个模板", "提示", JOptionPane.WARNING_MESSAGE);
            return false;
        }
        String name = String.valueOf(tableModel.getValueAt(row, 0));
        SyncTemplate template = templates.get(name);
        if (template == null) {
            JOptionPane.showMessageDialog(this, "模板「" + name + "」已不存在，请刷新后重试", "提示", JOptionPane.WARNING_MESSAGE);
            return false;
        }
        selected = template;
        confirmed = true;
        dispose();
        return true;
    }
    
    /**
     * 删除当前选中的模板（先弹确认）
     */
    private void deleteSelected() {
        int row = table.getSelectedRow();
        if (row < 0 || row >= tableModel.getRowCount()) {
            return;
        }
        String name = String.valueOf(tableModel.getValueAt(row, 0));
        int confirm = JOptionPane.showConfirmDialog(this, "删除模板「" + name + "」？模板里保存的规则与筛选条件快照会一并删除。", "删除模板",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (confirm != JOptionPane.OK_OPTION) {
            return;
        }
        deleteTemplateForName(name);
    }
    
    /**
     * 删除指定名称的模板（不弹确认框，便于自动化验证）：回调失败时保留该行并提示，成功后移除行并选中相邻行
     */
    boolean deleteTemplateForName(String name) {
        if (deleter == null || name == null || !templates.containsKey(name)) {
            return false;
        }
        if (!deleter.delete(name)) {
            JOptionPane.showMessageDialog(this, "删除模板「" + name + "」失败，请稍后重试", "删除失败", JOptionPane.WARNING_MESSAGE);
            return false;
        }
        int removedIndex = new ArrayList<>(templates.keySet()).indexOf(name);
        templates.remove(name);
        List<String> remain = new ArrayList<>(templates.keySet());
        String nextName = remain.isEmpty() ? null : remain.get(Math.min(Math.max(removedIndex, 0), remain.size() - 1));
        refreshRows(nextName);
        return true;
    }
    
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
     * 源库 / 目标库单元格的悬浮提示：拆成数据源 / 库 / 模式逐行展示，单元格显示不全时也能看完整信息
     */
    static String endpointToolTip(Object value) {
        String text = value == null ? "" : value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        String[] labels = {"数据源", "库", "模式"};
        String[] parts = text.split(" / ");
        StringBuilder tip = new StringBuilder("<html>");
        for (int i = 0; i < parts.length && i < labels.length; i++) {
            if (i > 0) {
                tip.append("<br>");
            }
            tip.append(labels[i]).append("：").append(escapeHtml(parts[i]));
        }
        return tip.append("</html>").toString();
    }
    
    /**
     * 指定单元格的悬浮提示：源库 / 目标库按数据源、库、模式分行展示；模板名称、规则内容与备注较长被截断时给出完整文本；
     * 其它列返回 null（不提示）
     */
    String cellToolTipFor(int row, int column) {
        if (row < 0 || column < 0 || row >= tableModel.getRowCount() || column >= tableModel.getColumnCount()) {
            return null;
        }
        Object value = tableModel.getValueAt(row, column);
        if (column == 1 || column == 2) {
            return endpointToolTip(value);
        }
        // 0=模板名称 4=规则 5=备注：都是可能超宽被截断的长文本列
        if (column == 0 || column == 4 || column == 5) {
            return longTextToolTip(value);
        }
        return null;
    }
    
    /**
     * 长文本悬浮提示：限宽换行，避免提示框横跨屏幕
     */
    static String longTextToolTip(Object value) {
        String text = value == null ? "" : value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        return "<html><body style='width: 420px'>" + escapeHtml(text).replace("\n", "<br>") + "</body></html>";
    }
    
    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
    
    private static String describeRules(SyncTemplate template) {
        StringBuilder text = new StringBuilder();
        text.append("清空目标表:").append(template.isTruncateBeforeSync() ? "是" : "否");
        text.append("  忽略自增ID:").append(template.isIgnoreAutoIncrement() ? "是" : "否");
        if (template.isFilterEnabled() && !template.getFilters().isEmpty()) {
            text.append("  筛选:").append(template.getFilters().size()).append(" 张表");
        } else {
            text.append("  筛选:未启用");
        }
        return text.toString();
    }
    
    /**
     * 模板删除回调：由调用方在闭包里删除本地配置并输出日志
     */
    public interface Deleter {
        
        boolean delete(String name);
    }
}
