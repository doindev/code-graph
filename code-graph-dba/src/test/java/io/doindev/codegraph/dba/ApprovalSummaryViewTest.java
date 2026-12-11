package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalSummaryViewTest {
    static ObjectNode request(String environment, String sql) {
        ObjectNode r = Profiles.JSON.createObjectNode().put("type", "live_sql").put("agentName", "Trusted local agents")
                .put("purpose", "Backfill shipped status for order 42").put("environment", environment).put("repositoryName", "orders-app")
                .put("connectionName", "orders prod").put("database", "ORDERS").put("schema", "PUBLIC").put("sql", sql).put("mutation", true);
        r.putObject("permissionScope").put("connectionId", UUID.randomUUID().toString()).put("password", "top-secret");
        return r;
    }
    static List<Component> all(Container c) {
        List<Component> out = new ArrayList<>();
        for (Component child : c.getComponents()) { out.add(child); if (child instanceof Container k) out.addAll(all(k)); }
        return out;
    }
    static String text(List<Component> nodes, String name) {
        return nodes.stream().filter(n -> name.equals(n.getName())).map(n -> n instanceof JLabel l ? l.getText() : ((JTextArea) n).getText()).findFirst().orElseThrow(() -> new AssertionError(name));
    }

    @Test void leadsWithConnectionDatabaseSchemaAndSql() throws Exception {
        var view = new ApprovalSummaryView(request("PROD", "UPDATE PUBLIC.ORDERS SET STATUS='shipped' WHERE ID=42"));
        var nodes = all(view);
        assertEquals("orders prod", text(nodes, "approval-connection"));
        assertEquals("ORDERS", text(nodes, "approval-database"));
        assertEquals("PUBLIC", text(nodes, "approval-schema"));
        assertTrue(text(nodes, "approval-sql").startsWith("UPDATE PUBLIC.ORDERS"));
        assertEquals("PROD", text(nodes, "approval-environment"));
        Color banner = nodes.stream().filter(n -> "approval-target".equals(n.getName())).findFirst().orElseThrow().getBackground();
        assertTrue(banner.getRed() > 150 && banner.getGreen() < 80, "PROD is shown in red");
        assertEquals("Can change data or schema", text(nodes, "approval-risk"));
        for (Component n : nodes) if (n instanceof JLabel l) assertFalse(l.getText().contains("top-secret"));
        render(view, "approval-summary-prod.png");
    }

    @Test void scriptsListEachStatementWithItsCoverage() throws Exception {
        var r = request("DEV", "CREATE TABLE T(ID INT); INSERT INTO T VALUES (1); SELECT * FROM T");
        var coverage = r.putArray("statementCoverage");
        coverage.addObject().put("sql", "CREATE TABLE T(ID INT)").put("allowed", false);
        coverage.addObject().put("sql", "INSERT INTO T VALUES (1)").put("allowed", true);
        coverage.addObject().put("sql", "SELECT * FROM T").put("allowed", true);
        var view = new ApprovalSummaryView(r);var nodes = all(view);
        assertTrue(nodes.stream().anyMatch(n -> "approval-statements".equals(n.getName())));
        assertTrue(nodes.stream().anyMatch(n -> n instanceof JLabel l && l.getText().equals("3 statements · 1 need approval")));
        assertTrue(nodes.stream().noneMatch(n -> "approval-sql".equals(n.getName())), "Scripts show the statement list instead of one SQL box");
        render(view, "approval-summary-script.png");
    }

    @Test void missingTargetPartsSayConnectionDefault() {
        var r = request("TEST", "SELECT 1");r.remove("database");r.remove("schema");
        var nodes = all(new ApprovalSummaryView(r));
        assertEquals("(connection default)", text(nodes, "approval-database"));
        assertEquals("(connection default)", text(nodes, "approval-schema"));
    }

    static void render(JComponent view, String file) throws Exception {
        JPanel frame = new JPanel(new BorderLayout());frame.setBackground(new Color(32, 39, 53));frame.add(view);
        frame.setSize(760, Math.max(200, view.getPreferredSize().height + 20));frame.doLayout();layout(frame);
        BufferedImage image = new BufferedImage(frame.getWidth(), frame.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();try { frame.printAll(g); } finally { g.dispose(); }
        Path out = Path.of("target", file);Files.createDirectories(out.getParent());ImageIO.write(image, "png", out.toFile());
    }
    static void layout(Container c) { c.doLayout(); for (Component child : c.getComponents()) if (child instanceof Container k) layout(k); }
}
