package com.omnikit.components;

import com.omnikit.ui.UiConstants;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JPanel;
import javax.swing.UIManager;
import javax.swing.border.EmptyBorder;

/**
 * 下拉框 + 附加按钮组合控件：两者共享统一外边框与底色，视觉上呈现为单一组件。
 * <p>
 * 典型用途：下拉选择 + 刷新按钮。按钮通过 {@link #getButton()} 获取以绑定事件。
 *
 * @param <T> 下拉项类型
 * @author liuweiping
 * @date 2026-12-10
 */
public class ComboWithButton<T> extends JPanel {
    
    /**
     * 圆角外边框的弧直径（像素）
     */
    private static final int ARC = 12;
    
    private final JComboBox<T> comboBox;
    
    private final JButton button;
    
    private final Color fieldBg;
    
    private final Color borderColor;
    
    public ComboWithButton(JComboBox<T> comboBox, String buttonText, String buttonToolTip, int width) {
        super(new BorderLayout(0, 0));
        this.comboBox = comboBox;
        this.button = ButtonFactory.createToolbar(buttonText);
        this.button.setToolTipText(buttonToolTip);
        
        this.fieldBg = resolveColor("ComboBox.background", resolveColor("TextField.background", UiConstants.COLOR_LOG_BG));
        this.borderColor = resolveColor("Component.borderColor", UiConstants.COLOR_NEUTRAL_LIGHT);
        // 自绘圆角背景与边框，避免面板先填充矩形导致圆角处露出直角
        setOpaque(false);
        setPreferredSize(new Dimension(width, 28));
        // 四周留出内边距，使子组件不覆盖圆角区域
        setBorder(new EmptyBorder(2, 8, 2, 4));
        
        // 下拉框与按钮均去掉各自边框，仅保留外层统一边框
        comboBox.setBorder(new EmptyBorder(0, 0, 0, 0));
        button.setBorder(new EmptyBorder(0, 8, 0, 8));
        button.setContentAreaFilled(false);
        button.setOpaque(false);
        button.setFocusPainted(false);
        
        add(comboBox, BorderLayout.CENTER);
        add(button, BorderLayout.EAST);
    }
    
    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int width = getWidth();
            int height = getHeight();
            g2.setColor(fieldBg);
            g2.fillRoundRect(0, 0, width, height, ARC, ARC);
            g2.setColor(borderColor);
            g2.drawRoundRect(0, 0, width - 1, height - 1, ARC, ARC);
        } finally {
            g2.dispose();
        }
    }
    
    public JComboBox<T> getComboBox() {
        return comboBox;
    }
    
    public JButton getButton() {
        return button;
    }
    
    private static Color resolveColor(String key, Color fallback) {
        Color color = UIManager.getColor(key);
        return color != null ? color : fallback;
    }
}
