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

/** Renders the desktop approval content offscreen (no window) so its layout can be checked and reviewed as images. */
class ApprovalCardRenderTest {
    static final String SCRIPT = """
            CREATE TABLE public.mcp_test_items (
              id serial PRIMARY KEY,
              name text NOT NULL,
              quantity integer NOT NULL,
              created_at timestamptz NOT NULL DEFAULT now()
            );
            INSERT INTO public.mcp_test_items (name, quantity) VALUES
              ('widget', 10),
              ('gadget', 25),
              ('sprocket', 7);""";

    static ObjectNode request(String environment, String sql, boolean mutation) {
        ObjectNode r = Profiles.JSON.createObjectNode().put("id", UUID.randomUUID().toString()).put("type", "live_sql")
                .put("agentName", "Trusted local agents").put("purpose", "MCP test: create a demo table and insert three rows")
                .put("environment", environment).put("repositoryName", "code-graph").put("connectionName", "test-postgres")
                .put("database", "postgres").put("schema", "public").put("sql", sql).put("mutation", mutation)
                .put("expiresAt", System.currentTimeMillis() + 287_000);
        ObjectNode scope = ReusableOperationTest.scope("postgresql");
        r.set("permissionScope", scope);
        var op = ReusableOperation.classify(sql, scope);
        r.set("operation", op.json());
        r.set("approvalChoices", ApprovalQueue.choices(op, true));
        r.putObject("selectPermission").put("eligible", !mutation).put("reason", mutation ? "Writes need one-time review" : "Scoped read");
        return r;
    }

    static ObjectNode script() {
        ObjectNode r = request("DEV", SCRIPT, true);
        var coverage = r.putArray("statementCoverage");
        coverage.addObject().put("index", 1).put("sql", ReusableApprovals.abbreviated("CREATE TABLE public.mcp_test_items (...)")).put("allowed", false);
        coverage.addObject().put("index", 2).put("sql", ReusableApprovals.abbreviated("INSERT INTO ...")).put("allowed", false);
        return r;
    }

    static List<Component> all(Container c) {
        List<Component> out = new ArrayList<>();
        for (Component child : c.getComponents()) { out.add(child); if (child instanceof Container k) out.addAll(all(k)); }
        return out;
    }

    static JPanel render(ObjectNode r, int width, int height, String file) throws Exception {
        var holder = new Object() { JPanel body; };
        EventQueue.invokeAndWait(() -> {
            try {
                var content = new DesktopApprovals().content(r, () -> {}, new JRootPane());
                JPanel body = content.body();
                content.countdown().setText(DesktopApprovals.remaining(287, 1));
                body.setSize(width, height);
                layout(body);
                BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = image.createGraphics();
                try {
                    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    body.printAll(g);
                } finally { g.dispose(); }
                Path out = Path.of("target", file);
                Files.createDirectories(out.getParent());
                ImageIO.write(image, "png", out.toFile());
                holder.body = body;
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        return holder.body;
    }

    static void layout(Container c) { c.doLayout(); for (Component child : c.getComponents()) if (child instanceof Container k) layout(k); }

    /** Every decision button (not scroll-bar arrows) lies fully inside the content. */
    static void assertButtonsVisible(JPanel body) {
        Rectangle all = new Rectangle(0, 0, body.getWidth(), body.getHeight());
        for (Component c : all(body)) if (c instanceof JButton b && !b.getText().isEmpty() && b.isVisible() && visibleChain(b, body)) {
            Rectangle r = SwingUtilities.convertRectangle(b.getParent(), b.getBounds(), body);
            assertTrue(all.contains(r) && r.width > 0, b.getText() + " is fully visible: " + r);
        }
    }
    static boolean visibleChain(Component c, Component root) { for (; c != null && c != root; c = c.getParent()) if (!c.isVisible()) return false; return true; }

    static Component named(JPanel body, String name) {
        return all(body).stream().filter(c -> name.equals(c.getName())).findFirst().orElseThrow(() -> new AssertionError(name));
    }

    @Test void scriptShowsEveryOriginalStatementInALargeAreaAndAllControlsFit() throws Exception {
        ObjectNode script = script();
        JPanel body = render(script, 1040, DesktopApprovals.preferredHeight(script) - 30, "approval-card-script.png");
        JTextPane statements = (JTextPane) named(body, "approval-statements");
        String text = statements.getDocument().getText(0, statements.getDocument().getLength());
        assertTrue(text.contains("created_at timestamptz NOT NULL DEFAULT now()"), "Original multi-line statement text, not the abbreviation");
        assertTrue(text.contains("('sprocket', 7)"));
        assertTrue(text.contains("STATEMENT 1 OF 2") && text.contains("STATEMENT 2 OF 2"));
        Rectangle area = SwingUtilities.convertRectangle(statements.getParent(), statements.getParent().getBounds(), body);
        assertTrue(area.height >= 300, "SQL area gets the space: " + area);
        assertButtonsVisible(body);
        assertTrue(all(body).stream().noneMatch(c -> c instanceof JButton b && "Allow SELECTs…".equals(b.getText())), "SELECT permissions are not offered for writes");
        assertEquals("Show request details", ((JButton) named(body, "approval-show-details")).getText());
        EventQueue.invokeAndWait(() -> {
            JButton toggle = (JButton) named(body, "approval-show-details");
            toggle.doClick();
            assertEquals("Back to SQL", toggle.getText());
            layout(body);
            BufferedImage image = new BufferedImage(body.getWidth(), body.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            try { body.printAll(g); } finally { g.dispose(); }
            try { ImageIO.write(image, "png", Path.of("target", "approval-card-details.png").toFile()); } catch (java.io.IOException e) { throw new RuntimeException(e); }
            toggle.doClick();
            assertEquals("Show request details", toggle.getText());
        });
        assertEquals("test-postgres", ((JLabel) named(body, "approval-connection")).getText());
    }

    @Test void minimumWindowStillShowsEveryButton() throws Exception {
        JPanel body = render(script(), 620, 430, "approval-card-minimum.png");
        assertButtonsVisible(body);
        JLabel repository = (JLabel) named(body, "approval-repository");
        Rectangle r = SwingUtilities.convertRectangle(repository.getParent(), repository.getBounds(), body);
        Rectangle strip = SwingUtilities.convertRectangle(named(body, "approval-target").getParent(), named(body, "approval-target").getBounds(), body);
        assertTrue(strip.contains(r), "A narrow window wraps the target line instead of hiding it: " + r + " in " + strip);
    }

    /** Draws a button's popup where it opens (above the button) on top of the rendered card. */
    static Rectangle renderWithPopup(ObjectNode r, String buttonText, String file) throws Exception {
        var out = new Object() { Rectangle popup; };
        EventQueue.invokeAndWait(() -> {
            try {
                var content = new DesktopApprovals().content(r, () -> {}, new JRootPane());
                JPanel body = content.body();
                content.countdown().setText(DesktopApprovals.remaining(287, 1));
                int width = 1040, height = DesktopApprovals.preferredHeight(r) - 30;
                body.setSize(width, height);
                layout(body);
                JButton button = (JButton) all(body).stream().filter(c -> c instanceof JButton b && buttonText.equals(b.getText())).findFirst().orElseThrow();
                JPopupMenu menu = (JPopupMenu) button.getClientProperty("approval.popup");
                Dimension size = menu.getPreferredSize();
                menu.setSize(size);
                layout(menu);
                Point at = SwingUtilities.convertPoint(button, 0, 0, body);
                boolean right = buttonText.startsWith("More");
                Rectangle where = new Rectangle(right ? at.x + button.getWidth() - size.width : at.x, at.y - size.height - 6, size.width, size.height);
                BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = image.createGraphics();
                try {
                    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    body.printAll(g);
                    Graphics2D m = (Graphics2D) g.create(where.x, where.y, where.width, where.height);
                    try { menu.printAll(m); } finally { m.dispose(); }
                } finally { g.dispose(); }
                ImageIO.write(image, "png", Path.of("target", file).toFile());
                out.popup = where;
                assertTrue(new Rectangle(0, 0, width, height).contains(where), "Popup opens inside the window: " + where);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        return out.popup;
    }

    @Test void dropdownsOpenAboveTheirButtonsWithExplainedChoices() throws Exception {
        renderWithPopup(script(), "More ▾", "approval-menu-write.png");
        ObjectNode read = request("DEV", "SELECT id, name FROM public.mcp_test_items", false);
        renderWithPopup(read, "More ▾", "approval-menu-read.png");
        renderWithPopup(read, "Allow SELECTs…", "approval-menu-scopes.png");
    }

    @Test void prodSingleStatementAndReadRequest() throws Exception {
        ObjectNode prod = request("PROD", "UPDATE public.orders SET status = 'shipped' WHERE id = 42", true);
        prod.put("connectionName", "orders-primary").put("database", "orders");
        render(prod, 1040, DesktopApprovals.preferredHeight(prod) - 30, "approval-card-prod.png");
        assertEquals(540, DesktopApprovals.preferredHeight(prod), "Short SQL gets a compact window");
        assertEquals(780, DesktopApprovals.preferredHeight(request("DEV", "SELECT 1\n".repeat(60), false)), "Long SQL is capped; the SQL area scrolls");
        ObjectNode read = request("DEV", "SELECT id, name, quantity FROM public.mcp_test_items ORDER BY id", false);
        JPanel body = render(read, 1040, DesktopApprovals.preferredHeight(read) - 30, "approval-card-read.png");
        assertTrue(all(body).stream().anyMatch(c -> c instanceof JButton b && "Allow SELECTs…".equals(b.getText())));
        assertButtonsVisible(body);
    }
}
