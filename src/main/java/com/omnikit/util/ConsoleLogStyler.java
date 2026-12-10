package com.omnikit.util;

import com.omnikit.ui.UiConstants;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JTextPane;
import javax.swing.text.AttributeSet;
import javax.swing.text.BadLocationException;
import javax.swing.text.Position.Bias;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 程序容器控制台日志着色工具。
 * <p>
 * 外部程序（Spring Boot / npm 等）常输出 ANSI SGR 颜色转义序列，本工具在写入 {@link JTextPane} 时解析这些序列，
 * 并按暗色主题重新映射前景/背景色；对不含 ANSI 的日志按 ERROR/WARN/INFO 等级别关键字着色作为兜底。
 * 日志中的 http/https 链接会显示为可点击超链接，单击用系统浏览器打开。
 * 渲染时转义序列被剔除，复制出来的始终是纯文本。
 */
public final class ConsoleLogStyler {

    private static final Logger logger = LoggerFactory.getLogger(ConsoleLogStyler.class);

    /** 日志 URL 在文档属性中的键，鼠标处理器据此识别可跳转片段 */
    public static final String LINK_ATTRIBUTE = "consoleLogUrl";

    private static final String LINK_HANDLER_KEY = "consoleLogLinkHandler";

    private static final Pattern ANSI_SGR = Pattern.compile("\u001B\\[([0-9;]*)m");

    private static final Pattern LEVEL = Pattern.compile(
            "(?i)(?<![A-Za-z])(ERROR|FATAL|WARNING|WARN|INFO|DEBUG|TRACE|SUCCESS|FAILED|成功|失败|错误|警告)(?![A-Za-z])");

    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"]+");

    /** URL 末尾常见标点，命中时剔除避免把句号、右括号等算进链接 */
    private static final String URL_TRAILING_PUNCTUATION = ".,;:!?)]}》，。；！？」』）】";

    /** 日志中的成功/绿色统一用偏纯绿，避免偏青的薄荷绿 */
    private static final Color SUCCESS_TEXT = new Color(0x86EFAC);

    /** 日志超链接用明确的蓝色（非青色），暗色背景下保持清晰 */
    private static final Color LINK_TEXT = new Color(0x60A5FA);

    /** 标准 ANSI 前景色 30-37，适配暗色背景的亮色版本（蓝/青位统一为中性灰） */
    private static final Color[] ANSI_FG = {
            new Color(0x6B7280), new Color(0xF87171), SUCCESS_TEXT, new Color(0xFBBF24),
            new Color(0xD1D5DB), new Color(0xF0ABFC), new Color(0xD1D5DB), new Color(0xE5E7EB)
    };

    /** 亮色 ANSI 前景色 90-97（蓝/青位统一为浅灰） */
    private static final Color[] ANSI_BRIGHT_FG = {
            new Color(0x9CA3AF), new Color(0xFCA5A5), new Color(0xBBF7D0), new Color(0xFDE68A),
            new Color(0xF3F4F6), new Color(0xF5D0FE), new Color(0xF3F4F6), Color.WHITE
    };

    /** 标准 ANSI 背景色 40-47（蓝/青位统一为深灰） */
    private static final Color[] ANSI_BG = {
            new Color(0x2A2A2A), new Color(0x4C1D1D), new Color(0x14352A), new Color(0x4A3A12),
            new Color(0x374151), new Color(0x4A1D4A), new Color(0x374151), new Color(0x3F3F46)
    };

    /** 亮色 ANSI 背景色 100-107（蓝/青位统一为中灰） */
    private static final Color[] ANSI_BRIGHT_BG = {
            new Color(0x3F3F46), new Color(0x7F1D1D), new Color(0x14532D), new Color(0x713F12),
            new Color(0x4B5563), new Color(0x701A75), new Color(0x4B5563), new Color(0x52525B)
    };

    private ConsoleLogStyler() {
    }

    /**
     * 追加带样式的文本到控制台，按行解析 ANSI 与日志级别；调用方需保证在 EDT 执行
     */
    public static void appendText(JTextPane pane, String text) {
        if (pane == null || text == null || text.isEmpty()) {
            return;
        }
        StyledDocument doc = (StyledDocument) pane.getDocument();
        SimpleAttributeSet newlineAttrs = new SimpleAttributeSet();
        StyleConstants.setForeground(newlineAttrs, UiConstants.COLOR_LOG_FG);
        try (BufferedReader reader = new BufferedReader(new StringReader(text))) {
            String line;
            while ((line = reader.readLine()) != null) {
                for (Segment segment : parseLine(line)) {
                    doc.insertString(doc.getLength(), segment.text, segment.attrs);
                }
                doc.insertString(doc.getLength(), "\n", newlineAttrs);
            }
        } catch (BadLocationException | IOException e) {
            logger.debug("[ProgramContainer] 控制台着色写入失败", e);
        }
    }

    /**
     * 清空并重新写入控制台内容（用于切换程序时恢复历史日志）
     */
    public static void setText(JTextPane pane, String text) {
        if (pane == null) {
            return;
        }
        StyledDocument doc = (StyledDocument) pane.getDocument();
        try {
            doc.remove(0, doc.getLength());
        } catch (BadLocationException e) {
            logger.debug("[ProgramContainer] 控制台着色清空失败", e);
        }
        appendText(pane, text);
    }

    /**
     * 为控制台安装链接点击处理器：悬停显示手型光标，单击 http/https 链接用系统浏览器打开。
     * 用 client property 去重，重复调用不会叠加监听器。
     */
    public static void installLinkHandler(JTextPane pane) {
        if (pane == null || Boolean.TRUE.equals(pane.getClientProperty(LINK_HANDLER_KEY))) {
            return;
        }
        pane.putClientProperty(LINK_HANDLER_KEY, Boolean.TRUE);
        pane.addMouseListener(new MouseAdapter() {
            
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() != 1) {
                    return;
                }
                String url = urlAt(pane, e);
                if (url != null) {
                    openInBrowser(url);
                }
            }
            
            @Override
            public void mouseMoved(MouseEvent e) {
                pane.setCursor(urlAt(pane, e) == null
                        ? Cursor.getDefaultCursor()
                        : Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            }
            
            @Override
            public void mouseExited(MouseEvent e) {
                pane.setCursor(Cursor.getDefaultCursor());
            }
        });
    }
    
    /**
     * 取鼠标位置所在文档偏移上的链接地址：边界处回退一个字符，避免点在实际链接末尾被判为普通文本
     */
    private static String urlAt(JTextPane pane, MouseEvent e) {
        StyledDocument doc = (StyledDocument) pane.getDocument();
        int length = doc.getLength();
        if (length == 0) {
            return null;
        }
        int offset = pane.getUI().viewToModel2D(pane, e.getPoint(), new Bias[1]);
        String url = urlAtOffset(doc, offset);
        return url != null ? url : (offset > 0 ? urlAtOffset(doc, offset - 1) : null);
    }
    
    private static String urlAtOffset(StyledDocument doc, int offset) {
        if (offset < 0 || offset > doc.getLength()) {
            return null;
        }
        int safeOffset = Math.min(offset, Math.max(0, doc.getLength() - 1));
        AttributeSet attrs = doc.getCharacterElement(safeOffset).getAttributes();
        Object value = attrs.getAttribute(LINK_ATTRIBUTE);
        return value instanceof String url ? url : null;
    }
    
    private static void openInBrowser(String url) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
            }
        } catch (Exception e) {
            logger.debug("[ProgramContainer] 打开日志链接失败: {}", url, e);
        }
    }

    /**
     * 解析单行日志：先按级别确定兜底前景色，再逐段应用 ANSI SGR 样式与 URL 链接标记
     */
    private static List<Segment> parseLine(String line) {
        List<Segment> segments = new ArrayList<>();
        String visible = ANSI_SGR.matcher(line).replaceAll("");
        List<LinkRange> links = findLinks(visible);
        Color baseColor = levelColor(visible);
        SimpleAttributeSet current = new SimpleAttributeSet();
        StyleConstants.setForeground(current, baseColor);
        boolean explicitFg = false;
        int visibleOffset = 0;

        Matcher matcher = ANSI_SGR.matcher(line);
        int last = 0;
        while (matcher.find()) {
            String plain = line.substring(last, matcher.start());
            if (!plain.isEmpty()) {
                appendPlainSegments(segments, plain, current, visibleOffset, links);
                visibleOffset += plain.length();
            }
            explicitFg = applySgr(current, matcher.group(1), baseColor, explicitFg);
            last = matcher.end();
        }
        String tail = line.substring(last);
        if (!tail.isEmpty()) {
            appendPlainSegments(segments, tail, current, visibleOffset, links);
        }
        return segments;
    }
    
    /**
     * 在剥离 ANSI 后的可见文本上定位 URL，记录其在可见文本中的字符区间
     */
    private static List<LinkRange> findLinks(String visible) {
        List<LinkRange> links = new ArrayList<>();
        Matcher matcher = URL.matcher(visible);
        while (matcher.find()) {
            String raw = matcher.group();
            String url = trimTrailingPunctuation(raw);
            if (url.length() > 7) {
                links.add(new LinkRange(matcher.start(), matcher.start() + url.length(), url));
            }
        }
        return links;
    }
    
    /**
     * 将一段纯文本按 URL 区间拆成普通片段与链接片段；visibleOffset 是该段在整行可见文本中的起点，
     * 因此即使 URL 被 ANSI 转义序列切断也能正确标记
     */
    private static void appendPlainSegments(List<Segment> segments, String plain,
            SimpleAttributeSet baseAttrs, int visibleOffset, List<LinkRange> links) {
        int segmentEnd = visibleOffset + plain.length();
        int cursor = 0;
        for (LinkRange link : links) {
            if (link.end <= visibleOffset || link.start >= segmentEnd) {
                continue;
            }
            int localStart = Math.max(link.start, visibleOffset) - visibleOffset;
            int localEnd = Math.min(link.end, segmentEnd) - visibleOffset;
            if (localStart > cursor) {
                segments.add(new Segment(plain.substring(cursor, localStart), new SimpleAttributeSet(baseAttrs)));
            }
            segments.add(new Segment(plain.substring(localStart, localEnd), linkAttrs(baseAttrs, link.url)));
            cursor = localEnd;
        }
        if (cursor < plain.length()) {
            segments.add(new Segment(plain.substring(cursor), new SimpleAttributeSet(baseAttrs)));
        }
    }
    
    /**
     * 链接样式：蓝色加下划线，并写入点击所需的 URL 属性
     */
    private static SimpleAttributeSet linkAttrs(SimpleAttributeSet baseAttrs, String url) {
        SimpleAttributeSet attrs = new SimpleAttributeSet(baseAttrs);
        StyleConstants.setForeground(attrs, LINK_TEXT);
        StyleConstants.setUnderline(attrs, true);
        attrs.addAttribute(LINK_ATTRIBUTE, url);
        return attrs;
    }
    
    private static String trimTrailingPunctuation(String url) {
        int end = url.length();
        while (end > 0 && URL_TRAILING_PUNCTUATION.indexOf(url.charAt(end - 1)) >= 0) {
            end--;
        }
        return url.substring(0, end);
    }

    /**
     * 应用一组 SGR 参数，返回是否设置了显式前景色（显式色不再被级别兜底色覆盖）
     */
    private static boolean applySgr(SimpleAttributeSet attrs, String codes, Color baseColor, boolean explicitFg) {
        if (codes == null || codes.isEmpty()) {
            reset(attrs, baseColor);
            return false;
        }
        boolean result = explicitFg;
        for (String part : codes.split(";")) {
            int code;
            try {
                code = part.isEmpty() ? 0 : Integer.parseInt(part);
            } catch (NumberFormatException e) {
                continue;
            }
            switch (code) {
                case 0 -> {
                    reset(attrs, baseColor);
                    result = false;
                }
                case 1 -> StyleConstants.setBold(attrs, true);
                case 2, 3 -> StyleConstants.setItalic(attrs, true);
                case 4 -> StyleConstants.setUnderline(attrs, true);
                case 22 -> {
                    StyleConstants.setBold(attrs, false);
                    StyleConstants.setItalic(attrs, false);
                }
                case 24 -> StyleConstants.setUnderline(attrs, false);
                case 39 -> {
                    StyleConstants.setForeground(attrs, baseColor);
                    result = false;
                }
                case 49 -> attrs.removeAttribute(StyleConstants.Background);
                default -> {
                    if (code >= 30 && code <= 37) {
                        StyleConstants.setForeground(attrs, ANSI_FG[code - 30]);
                        result = true;
                    } else if (code >= 90 && code <= 97) {
                        StyleConstants.setForeground(attrs, ANSI_BRIGHT_FG[code - 90]);
                        result = true;
                    } else if (code >= 40 && code <= 47) {
                        StyleConstants.setBackground(attrs, ANSI_BG[code - 40]);
                    } else if (code >= 100 && code <= 107) {
                        StyleConstants.setBackground(attrs, ANSI_BRIGHT_BG[code - 100]);
                    }
                }
            }
        }
        return result;
    }

    private static void reset(SimpleAttributeSet attrs, Color baseColor) {
        Enumeration<?> names = attrs.getAttributeNames();
        List<Object> keys = new ArrayList<>();
        while (names.hasMoreElements()) {
            keys.add(names.nextElement());
        }
        for (Object key : keys) {
            attrs.removeAttribute(key);
        }
        StyleConstants.setForeground(attrs, baseColor);
    }

    /**
     * 无 ANSI 显式色时按日志级别取色，无级别关键字则用默认前景色
     */
    private static Color levelColor(String visible) {
        Matcher matcher = LEVEL.matcher(visible);
        if (matcher.find()) {
            return switch (matcher.group(1).toUpperCase(Locale.ROOT)) {
                case "ERROR", "FATAL", "失败", "错误" -> UiConstants.COLOR_DANGER_LIGHT;
                case "WARN", "WARNING", "警告" -> UiConstants.COLOR_WARNING;
                case "SUCCESS", "成功" -> SUCCESS_TEXT;
                case "DEBUG", "TRACE" -> UiConstants.COLOR_NEUTRAL_LIGHT;
                case "INFO" -> UiConstants.COLOR_LOG_FG;
                default -> UiConstants.COLOR_LOG_FG;
            };
        }
        return UiConstants.COLOR_LOG_FG;
    }

    /**
     * URL 在可见文本中的区间及对应地址
     */
    private record LinkRange(int start, int end, String url) {
    }

    private static final class Segment {
        
        private final String text;
        
        private final SimpleAttributeSet attrs;
        
        private Segment(String text, SimpleAttributeSet attrs) {
            this.text = text;
            this.attrs = attrs;
        }
    }
}
