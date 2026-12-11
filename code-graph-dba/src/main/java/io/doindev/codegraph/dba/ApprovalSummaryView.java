package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.awt.*;
import java.util.Locale;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/**
 * The part of a desktop approval the user must read to decide: where it runs, what the agent
 * says it is for, and the exact statements. Everything else stays behind "Show details".
 */
final class ApprovalSummaryView extends JPanel {
    static final Color TEXT = new Color(232, 237, 245), MUTED = new Color(185, 198, 216);
    static final Color WRITE = new Color(255, 183, 104), READ = new Color(154, 213, 187);

    ApprovalSummaryView(JsonNode r) {
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        JsonNode safe = ApprovalPresentation.safe(r);
        String environment = safe.path("environment").asText("").toUpperCase(Locale.ROOT);
        String connection = safe.path("connectionName").asText(""), repository = safe.path("repositoryName").asText("");

        // What the user must check, in this order: environment, connection, database, schema, then the SQL.
        JPanel banner = new JPanel(new BorderLayout(16, 0));
        banner.setName("approval-target");
        banner.setBorder(new EmptyBorder(10, 14, 10, 14));
        banner.setBackground(environment.equals("PROD") ? new Color(184, 50, 50) : environment.equals("STAGE") ? new Color(150, 110, 30) : new Color(47, 74, 102));
        if (!environment.isBlank()) {
            JLabel env = label(environment, 24f, Font.BOLD, Color.WHITE);
            env.setName("approval-environment");
            env.setVerticalAlignment(SwingConstants.TOP);
            banner.add(env, BorderLayout.WEST);
        }
        JPanel fields = new JPanel(new GridBagLayout());
        fields.setOpaque(false);
        String[][] rows = {{"Connection", connection}, {"Database", safe.path("database").asText("")}, {"Schema", safe.path("schema").asText("")}};
        GridBagConstraints g = new GridBagConstraints();
        g.anchor = GridBagConstraints.WEST; g.insets = new Insets(1, 0, 1, 12);
        for (int i = 0; i < rows.length; i++) {
            String value = rows[i][1].isBlank() ? "(connection default)" : rows[i][1];
            g.gridy = i; g.gridx = 0; g.weightx = 0;
            fields.add(label(rows[i][0], 13f, Font.PLAIN, new Color(225, 232, 242)), g);
            g.gridx = 1; g.weightx = 1;
            JLabel v = label(value, 16f, Font.BOLD, Color.WHITE);
            v.setName("approval-" + rows[i][0].toLowerCase(Locale.ROOT));
            fields.add(v, g);
        }
        banner.add(fields, BorderLayout.CENTER);
        add(stretch(banner));
        add(Box.createVerticalStrut(10));

        JLabel sqlHeading = label("SQL", 13f, Font.BOLD, MUTED);
        add(stretch(sqlHeading));
        add(Box.createVerticalStrut(4));
        JsonNode coverage = safe.path("statementCoverage");
        if (coverage.size() > 1) add(stretch(statements(coverage)));
        else add(stretch(sqlBlock(safe.path("sql").asText(""))));

        add(Box.createVerticalStrut(8));
        boolean mutation = r.path("mutation").asBoolean(!r.path("eligiblePersistentRead").asBoolean());
        JLabel risk = label(mutation ? "Can change data or schema" : "Reads data only", 13f, Font.BOLD, mutation ? WRITE : READ);
        risk.setName("approval-risk");
        add(stretch(risk));
        String agent = safe.path("agentName").asText(safe.path("agentId").asText("Agent"));
        String purpose = safe.path("purpose").asText("");
        add(stretch(wrapped("Requested by " + agent + (purpose.isBlank() ? "" : ": " + purpose) + (repository.isBlank() ? "" : " (" + repository + ")"), 12f, MUTED)));
        String unavailable = ApprovalPresentation.reusableUnavailable(safe);
        if (!unavailable.isBlank()) { add(Box.createVerticalStrut(8)); add(stretch(wrapped(unavailable, 12f, MUTED))); }
    }

    private static JComponent sqlBlock(String sql) {
        JTextArea text = new JTextArea(sql);
        text.setName("approval-sql");
        text.setEditable(false); text.setLineWrap(true); text.setWrapStyleWord(false);
        text.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        text.setForeground(TEXT); text.setBackground(new Color(20, 26, 36)); text.setCaretColor(TEXT);
        text.setBorder(new EmptyBorder(8, 10, 8, 10));
        text.getAccessibleContext().setAccessibleName("SQL awaiting approval");
        JScrollPane scroll = new JScrollPane(text);
        scroll.setBorder(BorderFactory.createLineBorder(new Color(55, 68, 88)));
        int lines = Math.max(2, Math.min(10, sql.split("\n", -1).length + sql.length() / 90));
        scroll.setPreferredSize(new Dimension(600, lines * 20 + 22));
        return scroll;
    }

    private static JComponent statements(JsonNode coverage) {
        JPanel list = column();
        list.setName("approval-statements");
        list.setBorder(new EmptyBorder(6, 10, 6, 10));
        int needs = 0;
        for (JsonNode unit : coverage) if (!unit.path("allowed").asBoolean()) needs++;
        list.add(label(coverage.size() + " statements · " + needs + " need approval", 13f, Font.BOLD, MUTED));
        list.add(Box.createVerticalStrut(4));
        int i = 0;
        for (JsonNode unit : coverage) {
            i++;
            boolean allowed = unit.path("allowed").asBoolean();
            JPanel row = new JPanel(new BorderLayout(10, 0));
            row.setOpaque(false); row.setBorder(new EmptyBorder(3, 0, 3, 0));
            JLabel badge = label(allowed ? "✓ allowed" : "● needs approval", 12f, Font.BOLD, allowed ? READ : WRITE);
            badge.setPreferredSize(new Dimension(130, badge.getPreferredSize().height));
            row.add(badge, BorderLayout.WEST);
            JTextArea sql = new JTextArea(i + ". " + unit.path("sql").asText(""));
            sql.setEditable(false); sql.setLineWrap(true); sql.setOpaque(false);
            sql.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13)); sql.setForeground(allowed ? MUTED : TEXT);
            row.add(sql, BorderLayout.CENTER);
            list.add(stretch(row));
        }
        JScrollPane scroll = new JScrollPane(list);
        scroll.setBorder(BorderFactory.createLineBorder(new Color(55, 68, 88)));
        scroll.getViewport().setBackground(new Color(20, 26, 36));
        scroll.setPreferredSize(new Dimension(600, Math.min(240, 40 + coverage.size() * 26)));
        return scroll;
    }

    private static JPanel column() { JPanel p = new JPanel(); p.setOpaque(false); p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS)); return p; }
    private static JLabel label(String text, float size, int style, Color color) {
        JLabel l = new JLabel(text); l.setForeground(color); l.setFont(l.getFont().deriveFont(style, size)); l.setAlignmentX(LEFT_ALIGNMENT); return l;
    }
    private static JComponent wrapped(String text, float size, Color color) {
        JLabel l = new JLabel("<html><body style='width:560px'>" + ApprovalPresentation.escape(text) + "</body></html>");
        l.setForeground(color); l.setFont(l.getFont().deriveFont(Font.PLAIN, size)); return l;
    }
    private static JComponent stretch(JComponent c) {
        c.setAlignmentX(LEFT_ALIGNMENT);
        c.setMaximumSize(new Dimension(Integer.MAX_VALUE, c.getPreferredSize().height));
        return c;
    }
}
