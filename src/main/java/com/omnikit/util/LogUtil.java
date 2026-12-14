package com.omnikit.util;

import com.omnikit.ui.UiConstants;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.regex.Pattern;
import javax.swing.*;
import javax.swing.text.BadLocationException;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.HTMLEditorKit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 日志格式化与输出工具类。 负责生成带时间戳的日志行、追加到 JEditorPane、清空日志区域。
 */
public final class LogUtil {
    
    private LogUtil() {
    }
    
    public static JEditorPane DATA_SYNC_UI_LOG_AREA = createLogArea();
    
    public static JEditorPane SCRIPT_LOG_AREA = createLogArea();
    
    public static JTextArea DATA_SOURCE_LOG_AREA = createLogArea2();
    
    /**
     *
     */
    public static JEditorPane DIFF_SYNC_LOG_AREA = createLogArea();
    
    private static final Logger logger = LoggerFactory.getLogger(LogUtil.class);
    
    private static final SimpleDateFormat LOG_DATE_FORMAT = new SimpleDateFormat("HH:mm:ss.SSS");
    
    /**
     * 文档级 HTML 标签（html / head / body）。日志区域只能插入内联片段，文档级标签必须先剔除。
     */
    private static final Pattern HTML_DOCUMENT_TAG = Pattern.compile("(?i)</?(?:html|body|head)\\b[^>]*>");
    
    
    public static JEditorPane createLogArea() {
        JEditorPane logArea = new JEditorPane();
        logArea.setEditable(false);
        logArea.setContentType("text/html");
        logArea.setFont(UiConstants.FONT_MONO_12);
        logArea.setBackground(UiConstants.COLOR_LOG_BG);
        logArea.setForeground(UiConstants.COLOR_LOG_FG);
        return logArea;
    }
    
    public static JTextArea createLogArea2() {
        JTextArea statusArea = new JTextArea();
        statusArea.setRows(3);
        statusArea.setEditable(false);
        statusArea.setFont(UiConstants.FONT_MONO_11);
        statusArea.setBackground(UiConstants.COLOR_LOG_BG);
        statusArea.setForeground(UiConstants.COLOR_LOG_FG);
        return statusArea;
    }
    
    /**
     * 追加日志到 JEditorPane（HTML 格式）。
     * <p>插入内容会先归一为内联片段，详见 {@link #toInlineFragment(String)}。
     */
    public static void appendLog(String message, Object logArea) {
        boolean isNeedAppTime = !message.contains("<html>") && !hasTimestamp(message);
        if (isNeedAppTime) {
            message = logTime() + message;
        }
        final String finalMessage = message;
        if (logArea instanceof JEditorPane jEditorPane) {
            SwingUtilities.invokeLater(() -> {
                HTMLDocument doc = (HTMLDocument) jEditorPane.getDocument();
                HTMLEditorKit kit = (HTMLEditorKit) jEditorPane.getEditorKit();
                try {
                    kit.insertHTML(doc, doc.getLength(), toInlineFragment(finalMessage) + "<br>", 0, 0, null);
                    // 自动滚动到底部
                    jEditorPane.setCaretPosition(doc.getLength());
                } catch (BadLocationException | IOException | RuntimeException e) {
                    // 单条日志渲染失败不应影响界面与后续日志
                    logger.error("日志追加失败", e);
                }
            });
        }
        if (logArea instanceof JTextArea jTextArea) {
            SwingUtilities.invokeLater(() -> jTextArea.append(finalMessage + "\n"));
        }
    }
    
    public static String logTime() {
        return "[" + LOG_DATE_FORMAT.format(new Date()) + "]";
    }
    
    /**
     * 把消息归一为可安全追加到已有 HTML 文档的内联片段（剔除 &lt;html&gt; / &lt;head&gt; / &lt;body&gt;）。
     * <p>HTMLEditorKit.insertHTML 只适合插入片段：如果把完整文档反复插到已有文档末尾，解析器会不断嵌套
     * html / body / p-implied 元素，元素树与已缓存的视图偏移逐渐失配，随后任意一次布局
     * （如鼠标划过页签触发的 getPreferredSize）都会在 GlyphView 取换行点时抛出
     * {@code IllegalArgumentException: offset out of bounds}。
     */
    private static String toInlineFragment(String message) {
        if (message == null || message.indexOf('<') < 0) {
            return message;
        }
        return HTML_DOCUMENT_TAG.matcher(message).replaceAll("");
    }
    
    /**
     * 为日志区域附加右键弹出菜单（清空日志）
     */
    public static void attachClearPopupMenu(JComponent logArea) {
        logArea.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                maybeShowPopup(e);
            }
            
            @Override
            public void mouseReleased(MouseEvent e) {
                maybeShowPopup(e);
            }
            
            private void maybeShowPopup(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    JPopupMenu popup = new JPopupMenu();
                    JMenuItem clearItem = new JMenuItem("清空日志");
                    clearItem.addActionListener(ev -> clearLog(logArea));
                    popup.add(clearItem);
                    popup.show(e.getComponent(), e.getX(), e.getY());
                }
            }
        });
    }
    
    /**
     * 清空日志区域
     */
    public static void clearLog(Object logArea) {
        if (logArea instanceof JEditorPane jEditorPane) {
            SwingUtilities.invokeLater(() -> {
                jEditorPane.setText("<html><body></body></html>");
            });
            return;
        }
        if (logArea instanceof JTextArea jTextArea) {
            SwingUtilities.invokeLater(() -> {
                jTextArea.setText("");
            });
        }
    }
    
    /**
     * 判断消息是否已带时间戳前缀（如 [12:30:01.123]）
     */
    private static boolean hasTimestamp(String message) {
        return message.startsWith("[") && message.length() > 1 && !isNotNumber(message.charAt(1));
    }
    
    /**
     * 为消息补充时间戳前缀（已有时不重复添加）
     */
    private static String withTime(String message) {
        return hasTimestamp(message) ? message : logTime() + message;
    }
    
    public static String success(String message) {
        logger.info(message);
        return """
                <html><body><span style="color: green;font-weight: bold;">%s</span></body></html>
                """.formatted(withTime(message));
    }
    
    public static String failed(String message) {
        logger.error(message);
        return """
                <html><body><span style="color: red;">%s</span></body></html>
                """.formatted(withTime(message));
    }
    
    public static String warn(String message) {
        logger.warn(message);
        return """
                <html><body><span style="color: orange;">%s</span></body></html>
                """.formatted(withTime(message));
    }
    
    public static boolean isNotNumber(Character ch) {
        return !Character.isDigit(ch);
    }
}
