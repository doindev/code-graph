package io.doindev.codegraph.dba;

import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.util.Locale;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** Prompt-local colours, buttons and scroll panes for the desktop approval window; never touches the global look and feel. */
final class ApprovalStyle {
    private ApprovalStyle() {}

    static final Color WINDOW = new Color(30, 36, 48);
    static final Color SURFACE = new Color(39, 47, 62);
    static final Color CODE = new Color(21, 26, 35);
    static final Color LINE = new Color(58, 70, 90);
    static final Color TEXT = new Color(232, 237, 245);
    static final Color MUTED = new Color(160, 174, 195);
    static final Color SUBTLE = new Color(120, 134, 156);
    static final Color ACCENT = new Color(86, 156, 230);
    static final Color WRITE = new Color(255, 183, 104);
    static final Color READ = new Color(120, 205, 160);
    static final Color DANGER = new Color(232, 96, 96);

    /** Environment colour: PROD red, STAGE amber, TEST violet, DEV (and unknown) blue. */
    static Color environment(String environment) {
        return switch (environment == null ? "" : environment.toUpperCase(Locale.ROOT)) {
            case "PROD" -> new Color(206, 62, 62);
            case "STAGE" -> new Color(196, 138, 36);
            case "TEST" -> new Color(128, 98, 204);
            default -> new Color(48, 118, 196);
        };
    }

    enum Kind { PRIMARY, SECONDARY, DENY, QUIET }

    /** A flat, rounded button with hover, pressed, disabled and keyboard-focus states. */
    static JButton button(String text, Kind kind) {
        JButton b = new JButton(text) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D p = (Graphics2D) g.create();
                try {
                    p.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    ButtonModel m = getModel();
                    Color fill = switch (kind) {
                        case PRIMARY -> ACCENT;
                        case DENY -> new Color(64, 40, 46);
                        case SECONDARY -> new Color(52, 63, 82);
                        case QUIET -> new Color(0, 0, 0, 0);
                    };
                    if (!isEnabled()) fill = kind == Kind.QUIET ? fill : new Color(44, 52, 66);
                    else if (m.isPressed()) fill = fill.darker();
                    else if (m.isRollover()) fill = kind == Kind.QUIET ? new Color(52, 63, 82) : brighter(fill);
                    RoundRectangle2D shape = new RoundRectangle2D.Float(1, 1, getWidth() - 2, getHeight() - 2, 8, 8);
                    p.setColor(fill);
                    p.fill(shape);
                    Color edge = kind == Kind.DENY ? new Color(150, 72, 80) : kind == Kind.SECONDARY ? LINE : kind == Kind.PRIMARY ? ACCENT.darker() : null;
                    if (edge != null && isEnabled()) { p.setColor(edge); p.draw(shape); }
                    if (isFocusOwner()) {
                        p.setStroke(new BasicStroke(2f));
                        p.setColor(new Color(150, 200, 255));
                        p.draw(new RoundRectangle2D.Float(2, 2, getWidth() - 4, getHeight() - 4, 8, 8));
                    }
                } finally { p.dispose(); }
                super.paintComponent(g);
            }
        };
        b.setContentAreaFilled(false);
        b.setFocusPainted(false);
        b.setBorderPainted(false);
        b.setOpaque(false);
        b.setRolloverEnabled(true);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setFont(b.getFont().deriveFont(kind == Kind.PRIMARY ? Font.BOLD : Font.PLAIN, 13f));
        b.setForeground(kind == Kind.PRIMARY ? Color.WHITE : kind == Kind.DENY ? new Color(255, 205, 205) : TEXT);
        b.setBorder(new EmptyBorder(8, 16, 8, 16));
        // Disabled text must stay legible on the dark surface.
        b.setUI(new javax.swing.plaf.basic.BasicButtonUI() {
            @Override protected void paintText(Graphics g, AbstractButton c, Rectangle r, String t) {
                g.setColor(c.isEnabled() ? c.getForeground() : SUBTLE);
                g.setFont(c.getFont());
                FontMetrics fm = g.getFontMetrics();
                ((Graphics2D) g).setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.drawString(t, r.x, r.y + fm.getAscent());
            }
        });
        b.setBorder(new EmptyBorder(8, 16, 8, 16));
        return b;
    }

    private static Color brighter(Color c) {
        return new Color(Math.min(255, c.getRed() + 18), Math.min(255, c.getGreen() + 18), Math.min(255, c.getBlue() + 18), c.getAlpha());
    }

    /** Dark scroll pane with the prompt's own scroll bars (no light platform scroll bars on the dark window). */
    static JScrollPane scroll(JComponent view, Color background) {
        JScrollPane scroll = new JScrollPane(view);
        scroll.setBorder(BorderFactory.createLineBorder(LINE));
        scroll.setBackground(ApprovalDetailsView.TRACK);
        scroll.getViewport().setBackground(background);
        for (JScrollBar bar : new JScrollBar[]{scroll.getVerticalScrollBar(), scroll.getHorizontalScrollBar()}) {
            bar.setUI(new ApprovalDetailsView.DarkScrollBarUI());
            bar.setBackground(ApprovalDetailsView.TRACK);
            bar.setUnitIncrement(18);
        }
        for (String corner : new String[]{JScrollPane.LOWER_RIGHT_CORNER, JScrollPane.LOWER_LEFT_CORNER,
                JScrollPane.UPPER_RIGHT_CORNER, JScrollPane.UPPER_LEFT_CORNER}) {
            JPanel fill = new JPanel();
            fill.setBackground(ApprovalDetailsView.TRACK);
            scroll.setCorner(corner, fill);
        }
        return scroll;
    }

    /** FlowLayout that wraps onto further rows and reports the wrapped height, so nothing is pushed off-screen. */
    static final class WrapLayout extends FlowLayout {
        WrapLayout(int align, int hgap, int vgap) { super(align, hgap, vgap); }
        @Override public Dimension preferredLayoutSize(Container target) { return size(target, true); }
        @Override public Dimension minimumLayoutSize(Container target) {
            Dimension d = size(target, false);
            d.width -= getHgap() + 1;
            return d;
        }
        private Dimension size(Container target, boolean preferred) {
            synchronized (target.getTreeLock()) {
                int available = target.getWidth();
                Container c = target;
                while (available == 0 && c.getParent() != null) { c = c.getParent(); available = c.getWidth(); }
                if (available == 0) available = Integer.MAX_VALUE;
                Insets in = target.getInsets();
                int max = available - in.left - in.right - getHgap() * 2;
                int width = 0, height = 0, rowWidth = 0, rowHeight = 0;
                for (Component m : target.getComponents()) {
                    if (!m.isVisible()) continue;
                    Dimension d = preferred ? m.getPreferredSize() : m.getMinimumSize();
                    if (rowWidth > 0 && rowWidth + getHgap() + d.width > max) {
                        width = Math.max(width, rowWidth); height += rowHeight + getVgap(); rowWidth = 0; rowHeight = 0;
                    }
                    rowWidth += (rowWidth > 0 ? getHgap() : 0) + d.width;
                    rowHeight = Math.max(rowHeight, d.height);
                }
                width = Math.max(width, rowWidth);
                height += rowHeight;
                return new Dimension(width + in.left + in.right + getHgap() * 2, height + in.top + in.bottom + getVgap() * 2);
            }
        }
    }

    /** Dark popup matching the window (the platform popup is light and unbordered on the dark card). */
    static JPopupMenu menu() {
        JPopupMenu menu = new JPopupMenu();
        menu.setBackground(SURFACE);
        menu.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE), new EmptyBorder(4, 0, 4, 0)));
        return menu;
    }

    static JMenuItem item(String text) {
        JMenuItem item = new JMenuItem(text) {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(isArmed() && isEnabled() ? new Color(52, 72, 102) : SURFACE);
                g.fillRect(0, 0, getWidth(), getHeight());
                g.setColor(isEnabled() ? TEXT : SUBTLE);
                g.setFont(getFont());
                ((Graphics2D) g).setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                Insets in = getInsets();
                FontMetrics fm = g.getFontMetrics();
                g.drawString(getText(), in.left, (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
            }
        };
        item.setFont(item.getFont().deriveFont(Font.PLAIN, 13f));
        item.setBorder(new EmptyBorder(7, 14, 7, 18));
        item.setOpaque(true);
        return item;
    }

    /** An HTML label that wraps at {@code width} pixels; CSS widths alone are not honoured reliably inside popups. */
    static JLabel wrapped(String escapedHtml, int width) {
        JLabel label = new JLabel("<html>" + escapedHtml + "</html>");
        label.setFont(label.getFont().deriveFont(Font.PLAIN, 12f));
        label.setBorder(new EmptyBorder(8, 14, 6, 14));
        javax.swing.text.View view = (javax.swing.text.View) label.getClientProperty(javax.swing.plaf.basic.BasicHTML.propertyKey);
        if (view != null) {
            view.setSize(width, 0);
            Insets in = label.getInsets();
            int w = (int) Math.ceil(Math.min(width, view.getPreferredSpan(javax.swing.text.View.X_AXIS)));
            view.setSize(w, 0);
            int h = (int) Math.ceil(view.getPreferredSpan(javax.swing.text.View.Y_AXIS));
            label.setPreferredSize(new Dimension(w + in.left + in.right, h + in.top + in.bottom));
        }
        return label;
    }

    static JLabel label(String text, float size, int style, Color color) {
        JLabel l = new JLabel(text);
        l.setForeground(color);
        l.setFont(l.getFont().deriveFont(style, size));
        return l;
    }

    /** A rounded, filled panel used for the target strip and pills. */
    static JPanel rounded(LayoutManager layout, Color fill, Color edge, int arc) {
        JPanel panel = new JPanel(layout) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D p = (Graphics2D) g.create();
                try {
                    p.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    p.setColor(getBackground());
                    p.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
                    if (edge != null) { p.setColor(edge); p.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc); }
                } finally { p.dispose(); }
            }
        };
        panel.setOpaque(false);
        panel.setBackground(fill);
        return panel;
    }
}
