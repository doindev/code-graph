package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.*;

/**
 * The part of a desktop approval the user must read to decide, laid out so the SQL gets the space:
 * one target line (environment, connection, database, schema, repository), what it is for and who
 * asked, the exact SQL filling the rest of the window, then what the statements can do.
 */
final class ApprovalSummaryView extends JPanel {
    static final Color TEXT = ApprovalStyle.TEXT, MUTED = ApprovalStyle.MUTED;
    static final Color WRITE = ApprovalStyle.WRITE, READ = ApprovalStyle.READ;
    static final int CODE_SIZE = 14;
    private final List<JTextComponent> code = new ArrayList<>();

    ApprovalSummaryView(JsonNode r) {
        super(new BorderLayout(0, 12));
        setOpaque(false);
        JsonNode safe = ApprovalPresentation.safe(r);
        String environment = safe.path("environment").asText("").toUpperCase(Locale.ROOT);
        boolean mutation = r.path("mutation").asBoolean(!r.path("eligiblePersistentRead").asBoolean());

        JPanel top = new JPanel(new BorderLayout(0, 8));
        top.setOpaque(false);
        top.add(target(safe, environment), BorderLayout.NORTH);
        String agent = safe.path("agentName").asText(safe.path("agentId").asText("Agent"));
        String purpose = safe.path("purpose").asText("");
        JLabel requested = ApprovalStyle.label("<html>" + (purpose.isBlank() ? "" : "<span style='color:#e8edf5'>"
                + ApprovalPresentation.escape(purpose) + "</span>&nbsp;&nbsp;·&nbsp;&nbsp;") + "requested by "
                + ApprovalPresentation.escape(agent) + "</html>", 13f, Font.PLAIN, MUTED);
        requested.setName("approval-purpose");
        requested.setBorder(new EmptyBorder(0, 2, 0, 2));
        top.add(requested, BorderLayout.CENTER);
        add(top, BorderLayout.NORTH);

        add(sql(safe), BorderLayout.CENTER);

        JPanel risk = new JPanel(new BorderLayout(8, 2));
        risk.setOpaque(false);
        JLabel headline = ApprovalStyle.label(mutation ? "Can change data or schema" : "Reads data only", 13f, Font.BOLD, mutation ? WRITE : READ);
        headline.setName("approval-risk");
        headline.setIcon(new Dot(mutation ? WRITE : READ));
        headline.setIconTextGap(8);
        risk.add(headline, BorderLayout.NORTH);
        String unavailable = ApprovalPresentation.reusableUnavailable(safe);
        if (!unavailable.isBlank()) {
            JLabel note = ApprovalStyle.label("<html>" + ApprovalPresentation.escape(unavailable) + "</html>", 12f, Font.PLAIN, ApprovalStyle.SUBTLE);
            note.setName("approval-reuse-note");
            note.setBorder(new EmptyBorder(0, 18, 0, 0));
            risk.add(note, BorderLayout.CENTER);
        }
        add(risk, BorderLayout.SOUTH);
    }

    /** Ctrl +/- zoom follows the details view so the SQL can be enlarged too. */
    void setCodeSize(int size) {
        for (JTextComponent c : code) {
            c.setFont(c.getFont().deriveFont((float) size));
            if (c instanceof JTextPane pane) restyle(pane, size);
        }
        revalidate();
        repaint();
    }

    /** One line: environment pill, connection name, then database · schema · repository. */
    private static JComponent target(JsonNode safe, String environment) {
        Color envColor = ApprovalStyle.environment(environment);
        boolean prod = environment.equals("PROD");
        JPanel strip = ApprovalStyle.rounded(new ApprovalStyle.WrapLayout(FlowLayout.LEFT, 0, 4), prod ? new Color(168, 44, 48) : ApprovalStyle.SURFACE,
                prod ? new Color(236, 112, 112) : ApprovalStyle.LINE, 12);
        strip.setName("approval-target");
        strip.setBorder(new EmptyBorder(5, 10, 5, 14));
        if (!environment.isBlank()) {
            JPanel pill = ApprovalStyle.rounded(new FlowLayout(FlowLayout.CENTER, 0, 0), prod ? new Color(110, 20, 24) : envColor, null, 10);
            pill.setBorder(new EmptyBorder(3, 10, 3, 10));
            JLabel env = ApprovalStyle.label(environment, 14f, Font.BOLD, Color.WHITE);
            env.setName("approval-environment");
            pill.add(env);
            strip.add(pill);
            strip.add(Box.createHorizontalStrut(14));
        }
        JLabel connection = ApprovalStyle.label(value(safe.path("connectionName").asText("")), 17f, Font.BOLD, Color.WHITE);
        connection.setName("approval-connection");
        strip.add(connection);
        Color caption = prod ? new Color(255, 214, 214) : MUTED;
        field(strip, "database", safe.path("database").asText(""), caption);
        field(strip, "schema", safe.path("schema").asText(""), caption);
        String repository = safe.path("repositoryName").asText("");
        if (!repository.isBlank()) field(strip, "repository", repository, caption);
        return strip;
    }

    private static void field(JPanel strip, String name, String value, Color caption) {
        // Caption and value wrap together as one unit in a narrow window.
        JPanel pair = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        pair.setOpaque(false);
        pair.setBorder(new EmptyBorder(0, 20, 0, 0));
        pair.add(ApprovalStyle.label(name + "  ", 13f, Font.PLAIN, caption));
        JLabel v = ApprovalStyle.label(value(value), 15f, Font.BOLD, TEXT);
        v.setName("approval-" + name);
        pair.add(v);
        strip.add(pair);
    }

    private static String value(String v) { return v.isBlank() ? "(connection default)" : v; }

    /** The SQL section: a header, then the exact statements filling all remaining space. */
    private JComponent sql(JsonNode safe) {
        JPanel section = new JPanel(new BorderLayout(0, 6));
        section.setOpaque(false);
        JPanel header = new JPanel(new BorderLayout(14, 0));
        header.setOpaque(false);
        header.add(ApprovalStyle.label("SQL", 13f, Font.BOLD, MUTED), BorderLayout.WEST);
        header.add(ApprovalStyle.label("Ctrl + / − to zoom", 12f, Font.PLAIN, ApprovalStyle.SUBTLE), BorderLayout.EAST);
        String sql = safe.path("sql").asText("");
        JsonNode coverage = safe.path("statementCoverage");
        JComponent body;
        if (coverage.size() > 1) {
            int needs = 0;
            for (JsonNode unit : coverage) if (!unit.path("allowed").asBoolean()) needs++;
            JLabel count = ApprovalStyle.label(coverage.size() + " statements · " + needs + " need approval", 13f, Font.BOLD, needs > 0 ? WRITE : READ);
            count.setName("approval-statement-count");
            header.add(count, BorderLayout.CENTER);
            body = statements(coverage, units(sql, safe.path("permissionScope").path("vendor").asText(""), coverage.size()));
        } else body = sqlBlock(sql);
        section.add(header, BorderLayout.NORTH);
        section.add(body, BorderLayout.CENTER);
        return section;
    }

    /** The original text of each statement, or null when it cannot be split the same way as the coverage. */
    private static List<String> units(String sql, String vendor, int expected) {
        try {
            List<String> out = new ArrayList<>();
            for (SqlScript.Unit unit : SqlScript.extract(sql, vendor)) out.add(unit.sql().strip());
            return out.size() == expected ? out : null;
        } catch (RuntimeException unsplittable) { return null; }
    }

    private JComponent sqlBlock(String sql) {
        JTextArea text = new JTextArea(sql.strip());
        text.setName("approval-sql");
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setFont(new Font(Font.MONOSPACED, Font.PLAIN, CODE_SIZE));
        styleCode(text);
        text.getAccessibleContext().setAccessibleName("SQL awaiting approval");
        code.add(text);
        return ApprovalStyle.scroll(text, ApprovalStyle.CODE);
    }

    private JComponent statements(JsonNode coverage, List<String> original) {
        JTextPane pane = new JTextPane();
        pane.setName("approval-statements");
        pane.setEditable(false);
        pane.setFont(new Font(Font.MONOSPACED, Font.PLAIN, CODE_SIZE));
        styleCode(pane);
        pane.getAccessibleContext().setAccessibleName("SQL statements awaiting approval");
        StyledDocument doc = pane.getStyledDocument();
        int i = 0, total = coverage.size();
        try {
            for (JsonNode unit : coverage) {
                boolean allowed = unit.path("allowed").asBoolean();
                String text = original != null ? original.get(i) : unit.path("sql").asText("");
                i++;
                SimpleAttributeSet head = new SimpleAttributeSet();
                StyleConstants.setFontFamily(head, Font.SANS_SERIF);
                StyleConstants.setBold(head, true);
                StyleConstants.setForeground(head, allowed ? READ : WRITE);
                StyleConstants.setSpaceAbove(head, i == 1 ? 0 : 16);
                StyleConstants.setSpaceBelow(head, 4);
                head.addAttribute("approval.role", "head");
                String rule = unit.path("rule").asText("");
                String status = allowed ? "✓  allowed" + (rule.isBlank() ? "" : " by " + rule) : "●  needs approval";
                int start = doc.getLength();
                doc.insertString(start, "STATEMENT " + i + " OF " + total + "     " + status + "\n", head);
                doc.setParagraphAttributes(start, 1, head, false);
                SimpleAttributeSet body = new SimpleAttributeSet();
                StyleConstants.setFontFamily(body, Font.MONOSPACED);
                StyleConstants.setBold(body, false);
                StyleConstants.setForeground(body, allowed ? MUTED : TEXT);
                StyleConstants.setSpaceAbove(body, 0);
                StyleConstants.setSpaceBelow(body, 0);
                body.addAttribute("approval.role", "code");
                start = doc.getLength();
                doc.insertString(start, text + (i < total ? "\n" : ""), body);
                doc.setParagraphAttributes(start, Math.max(1, text.length()), body, false);
            }
        } catch (BadLocationException impossible) { throw new IllegalStateException(impossible); }
        restyle(pane, CODE_SIZE);
        pane.setCaretPosition(0);
        code.add(pane);
        return ApprovalStyle.scroll(pane, ApprovalStyle.CODE);
    }

    private static void styleCode(JTextComponent text) {
        text.setForeground(TEXT);
        text.setBackground(ApprovalStyle.CODE);
        text.setCaretColor(TEXT);
        text.setSelectionColor(new Color(62, 87, 122));
        text.setSelectedTextColor(Color.WHITE);
        text.setBorder(new EmptyBorder(12, 14, 12, 14));
    }

    /** Statement headers stay slightly smaller than the code at every zoom level. */
    private static void restyle(JTextPane pane, int size) {
        StyledDocument doc = pane.getStyledDocument();
        for (int pos = 0; pos < doc.getLength(); ) {
            Element run = doc.getCharacterElement(pos);
            boolean head = "head".equals(run.getAttributes().getAttribute("approval.role"));
            SimpleAttributeSet s = new SimpleAttributeSet();
            StyleConstants.setFontSize(s, head ? Math.max(10, size - 3) : size);
            doc.setCharacterAttributes(run.getStartOffset(), run.getEndOffset() - run.getStartOffset(), s, false);
            pos = Math.max(pos + 1, run.getEndOffset());
        }
    }

    /** Small filled circle used as the risk marker. */
    private record Dot(Color color) implements Icon {
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D p = (Graphics2D) g.create();
            try {
                p.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                p.setColor(color);
                p.fillOval(x, y + 1, 9, 9);
            } finally { p.dispose(); }
        }
        public int getIconWidth() { return 10; }
        public int getIconHeight() { return 11; }
    }
}
