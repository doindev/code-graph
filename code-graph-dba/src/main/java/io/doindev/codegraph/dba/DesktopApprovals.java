package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.awt.*;
import java.awt.event.*;
import java.net.URI;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

/** JDK-only consent curtain. No OS elevation, input capture, screenshots, or exclusive fullscreen. */
final class DesktopApprovals implements ApprovalBroker.Desktop {
    private volatile Boolean usable;
    private volatile boolean closed;
    private JFrame backdrop;
    private JDialog card;
    private Timer timer;
    private Timer raiseTimer;
    private Consumer<ApprovalBroker.Decision> decision;
    private JsonNode request;
    private boolean resolving;
    private volatile int waitingCount;
    private final java.util.function.IntUnaryOperator translucencyPolicy;
    DesktopApprovals(){this(level->level);}
    DesktopApprovals(java.util.function.IntUnaryOperator policy){translucencyPolicy=policy;}
    public void updateWaiting(int waiting){waitingCount=waiting;}
    public boolean available(){
        if(closed)return false;if(usable!=null)return usable;
        synchronized(this){if(usable!=null)return usable;
            try{
                if(GraphicsEnvironment.isHeadless())return usable=false;
                FutureTask<Boolean> probe=new FutureTask<>(()->{
                    GraphicsDevice device=GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
                    device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
                    Window w=new Window((Frame)null,device.getDefaultConfiguration());try{w.addNotify();return w.isDisplayable();}finally{w.dispose();}
                });
                EventQueue.invokeLater(probe);usable=probe.get(3,TimeUnit.SECONDS);
            }catch(Throwable e){usable=false;}return usable;
        }
    }
    public boolean browse(URI uri){
        try{if(closed||GraphicsEnvironment.isHeadless()||!Desktop.isDesktopSupported())return false;Desktop d=Desktop.getDesktop();if(!d.isSupported(Desktop.Action.BROWSE))return false;d.browse(uri);return true;}
        catch(Exception|LinkageError e){return false;}
    }
    static GraphicsConfiguration activeConfiguration(){
        GraphicsEnvironment env=GraphicsEnvironment.getLocalGraphicsEnvironment();GraphicsConfiguration primary=env.getDefaultScreenDevice().getDefaultConfiguration();
        Point point=null;try{PointerInfo info=MouseInfo.getPointerInfo();if(info!=null)point=info.getLocation();}catch(SecurityException ignored){}
        if(point!=null)for(GraphicsDevice d:env.getScreenDevices()){GraphicsConfiguration c=d.getDefaultConfiguration();if(c.getBounds().contains(point))return c;}
        return primary;
    }
    static int translucency(GraphicsDevice device){
        if(device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT))return 2;
        if(device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.TRANSLUCENT))return 1;
        return 0;
    }
    public void show(JsonNode r,int waiting,Consumer<ApprovalBroker.Decision> callback,Runnable detailed){
        waitingCount=waiting;
        if(!available())return;EventQueue.invokeLater(()->{
            if(closed)return;
            try{disposeWindows();request=r;decision=callback;resolving=false;
                GraphicsConfiguration config=activeConfiguration();Rectangle bounds=config.getBounds();
                backdrop=new JFrame("Code Graph approval backdrop",config);backdrop.setUndecorated(true);backdrop.setType(Window.Type.UTILITY);backdrop.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
                int alpha=translucencyPolicy.applyAsInt(translucency(config.getDevice()));
                if(alpha==2){backdrop.setBackground(new Color(12,18,28,150));JPanel shade=new JPanel();shade.setOpaque(false);backdrop.setContentPane(shade);}
                else{backdrop.getContentPane().setBackground(new Color(12,18,28));if(alpha==1)backdrop.setOpacity(.60f);}
                backdrop.setBounds(bounds);backdrop.setFocusableWindowState(false);backdrop.setAutoRequestFocus(false);
                // Hiding an owner also hides its owned dialogs. Keep the approval independent
                // so switching applications can dismiss the dimmer without losing the prompt.
                card=new JDialog((Window)null,"Code Graph approval",Dialog.ModalityType.APPLICATION_MODAL,config);
                card.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);card.setResizable(true);card.setFocusCycleRoot(true);
                Content content=content(r,detailed,card.getRootPane());JPanel body=content.body();JLabel countdown=content.countdown();JButton deny=content.deny();boolean summary=content.summary();
                ApprovalTitleBar.install(card,body);
                card.getRootPane().registerKeyboardAction(e->resolve("reject",false),KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),JComponent.WHEN_IN_FOCUSED_WINDOW);
                WindowAdapter close=new WindowAdapter(){public void windowClosing(WindowEvent e){resolve("reject",false);}};card.addWindowListener(close);backdrop.addWindowListener(close);
                // Switching apps hides the input-blocking backdrop. Returning to the card restores it without stealing focus.
                card.addWindowFocusListener(new WindowAdapter(){
                    public void windowLostFocus(WindowEvent e){if(e.getWindow()==card&&backdrop!=null){releaseInitialRaise();backdrop.setVisible(false);}}
                    public void windowGainedFocus(WindowEvent e){JDialog current=card;JFrame shade=backdrop;if(e.getWindow()==current&&current!=null&&shade!=null&&!resolving){shade.setVisible(true);if(card==current&&current.isDisplayable())current.toFront();}}
                });
                // Large enough that a multi-statement script is readable without scrolling sideways; the SQL takes all extra height.
                int width=Math.min(summary?1040:900,Math.max(320,bounds.width-64)),height=Math.min(summary?preferredHeight(r):680,Math.max(240,bounds.height-80));
                card.setSize(width,height);card.setMinimumSize(new Dimension(Math.min(620,width),Math.min(460,height)));
                card.setLocation(bounds.x+(bounds.width-width)/2,bounds.y+(bounds.height-height)/2);
                long expires=r.path("expiresAt").asLong();
                timer=new Timer(1000,e->{try{long seconds=Math.max(0,(expires-System.currentTimeMillis()+999)/1000);countdown.setText(remaining(seconds,waitingCount));
                    if(seconds==0){disposeWindows();return;}
                    if(card!=null){boolean present=java.util.Arrays.stream(GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()).anyMatch(d->d.getDefaultConfiguration().getBounds().equals(bounds));
                        if(!present){Rectangle b=activeConfiguration().getBounds();backdrop.setBounds(b);card.setLocation(b.x+Math.max(0,(b.width-card.getWidth())/2),b.y+Math.max(0,(b.height-card.getHeight())/2));}}
                }catch(Throwable displayFailure){usable=false;disposeWindows();}
                });timer.setInitialDelay(0);timer.start();
                JDialog shown=card;JFrame shade=backdrop;
                // Raise once, briefly: background-launched Windows processes may not acquire
                // focus with toFront alone. Never retain topmost status after an app switch.
                if(shade.isAlwaysOnTopSupported())shade.setAlwaysOnTop(true);
                if(shown.isAlwaysOnTopSupported())shown.setAlwaysOnTop(true);
                raiseTimer=new Timer(600,e->{
                    releaseInitialRaise();
                    if(card==shown&&!shown.isFocused()&&backdrop==shade)shade.setVisible(false);
                });raiseTimer.setRepeats(false);raiseTimer.start();
                shade.setVisible(true);EventQueue.invokeLater(()->{if(card==shown&&shown.isShowing()){shown.toFront();shown.requestFocus();deny.requestFocusInWindow();}});shown.setVisible(true);
            }catch(Throwable failure){usable=false;disposeWindows();}
        });
    }
    /** Window height that fits the SQL (wrapped at roughly 110 columns) between a comfortable minimum and 780 px. */
    static int preferredHeight(JsonNode r){
        int lines=0;for(String line:r.path("sql").asText("").strip().split("\n",-1))lines+=Math.max(1,(line.length()+109)/110);
        int headers=r.path("statementCoverage").size()>1?r.path("statementCoverage").size()*2:0;
        return Math.max(540,Math.min(780,400+(lines+headers)*20));
    }
    record Content(JPanel body,JLabel countdown,JButton deny,boolean summary){}
    static String remaining(long seconds,int waiting){
        String time=seconds>=60?(seconds/60)+":"+String.format("%02d",seconds%60)+" left":seconds+" s left";
        return waiting>1?time+"  ·  "+waiting+" requests waiting":time;
    }
    /** Builds the approval content (no window): heading, request, details toggle and decision buttons. */
    Content content(JsonNode r,Runnable detailed,JRootPane root){
        JPanel body=new JPanel(new BorderLayout(0,16));body.setBackground(ApprovalStyle.WINDOW);body.setBorder(new EmptyBorder(16,22,18,22));
        boolean summary=r.has("sql");
        JPanel heading=new JPanel(new BorderLayout(12,0));heading.setOpaque(false);
        JLabel icon=new JLabel("◇");icon.setForeground(ApprovalStyle.ACCENT);icon.setFont(icon.getFont().deriveFont(Font.BOLD,26f));icon.getAccessibleContext().setAccessibleName("Code Graph application");heading.add(icon,BorderLayout.WEST);
        JLabel title=ApprovalStyle.label(summary?"Approve this database request?":"Code Graph · Approval required",20f,Font.BOLD,Color.WHITE);heading.add(title,BorderLayout.CENTER);
        body.add(heading,BorderLayout.NORTH);
        ApprovalDetailsView details=new ApprovalDetailsView(ApprovalPresentation.html(r));details.installShortcuts(root);
        JPanel footer=new JPanel(new BorderLayout(0,10));footer.setOpaque(false);
        JPanel notes=new JPanel();notes.setOpaque(false);notes.setLayout(new BoxLayout(notes,BoxLayout.Y_AXIS));
        JPanel meta=new JPanel(new BorderLayout(12,0));meta.setOpaque(false);
        JLabel countdown=ApprovalStyle.label(" ",12f,Font.PLAIN,ApprovalStyle.MUTED);countdown.setName("approval-countdown");meta.add(countdown,BorderLayout.EAST);
        if(summary){
            // Request first; the full request details swap into the same space on demand.
            ApprovalSummaryView view=new ApprovalSummaryView(r);details.onZoom(view::setCodeSize);
            CardLayout cards=new CardLayout();JPanel center=new JPanel(cards);center.setOpaque(false);
            center.add(view,"summary");center.add(details,"details");
            JButton more=ApprovalStyle.button("Show request details",ApprovalStyle.Kind.QUIET);more.setName("approval-show-details");
            more.setForeground(new Color(140,190,245));more.setBorder(new EmptyBorder(6,8,6,8));
            more.getAccessibleContext().setAccessibleDescription("Switch between the SQL summary and the full request details");
            more.addActionListener(e->{boolean showing="Back to SQL".equals(more.getText());cards.show(center,showing?"summary":"details");more.setText(showing?"Show request details":"Back to SQL");});
            meta.add(more,BorderLayout.WEST);
            body.add(center,BorderLayout.CENTER);
        }else{
            body.add(details,BorderLayout.CENTER);
            boolean mutation=r.path("mutation").asBoolean(!r.path("eligiblePersistentRead").asBoolean());
            notes.add(ApprovalStyle.label(mutation?"This action can change database or application configuration.":"Read-only access requested.",13f,Font.BOLD,mutation?ApprovalStyle.WRITE:ApprovalStyle.READ));
            notes.add(ApprovalStyle.label("Choosing Allow confirms the exact request, target, and displayed risks.",12f,Font.PLAIN,ApprovalStyle.TEXT));
            notes.add(ApprovalStyle.label("Application consent · No operating-system administrator privileges",12f,Font.PLAIN,ApprovalStyle.SUBTLE));
        }
        if(r.has("readGrantError"))notes.add(ApprovalStyle.label(r.path("readGrantError").asText(),12f,Font.PLAIN,ApprovalStyle.WRITE));
        if(notes.getComponentCount()>0)footer.add(notes,BorderLayout.NORTH);
        JPanel decisions=new JPanel(new BorderLayout(12,0));decisions.setOpaque(false);
        decisions.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1,0,0,0,ApprovalStyle.LINE),new EmptyBorder(14,0,0,0)));
        JButton deny=ApprovalStyle.button("Deny",ApprovalStyle.Kind.DENY);deny.addActionListener(e->resolve("reject",false));
        deny.getAccessibleContext().setAccessibleDescription("Reject this request. Escape and closing the window also deny.");
        JPanel left=new JPanel(new FlowLayout(FlowLayout.LEFT,0,0));left.setOpaque(false);left.add(deny);decisions.add(left,BorderLayout.WEST);
        JPanel actions=new JPanel(new ApprovalStyle.WrapLayout(FlowLayout.RIGHT,8,0));actions.setOpaque(false);
        JButton once=ApprovalStyle.button("Allow once",ApprovalStyle.Kind.PRIMARY);once.addActionListener(e->resolve("approve_once",true));once.getAccessibleContext().setAccessibleDescription("Approve this exact request once without creating a permission");
        boolean writes=r.path("mutation").asBoolean(!r.path("eligiblePersistentRead").asBoolean());
        // SELECT permissions can never cover a write, so the option is only offered for reads.
        if(r.has("selectPermission")&&!writes){
            JButton read=ApprovalStyle.button("Allow SELECTs…",ApprovalStyle.Kind.SECONDARY);read.setEnabled(r.path("selectPermission").path("eligible").asBoolean());read.setToolTipText(r.path("selectPermission").path("reason").asText());
            JPopupMenu scopes=ApprovalStyle.menu();String[] levels={"object","schema","database","connection"},labels={"These tables/views…","These schemas…","These databases…","This connection…"};
            String[] scopeHelp={"Only the tables and views this query reads","Every table and view in the schemas it reads","Everything in the databases it reads","Any SELECT on this connection"};
            for(int i=0;i<levels.length;i++){String level=levels[i];JMenuItem item=ApprovalStyle.item(labels[i],scopeHelp[i]);item.addActionListener(e->chooseReadScope(r,level));scopes.add(item);}
            JMenuItem custom=ApprovalStyle.item("Custom selection…","Pick objects in the browser review");custom.addActionListener(e->detailed.run());scopes.add(custom);
            read.addActionListener(e->ApprovalStyle.showAbove(scopes,read,false));read.putClientProperty("approval.popup",scopes);actions.add(read);
        }
        if(r.path("approvalChoices").isArray()){
            JButton arrow=ApprovalStyle.button("More ▾",ApprovalStyle.Kind.SECONDARY);arrow.setToolTipText("Reusable approval choices");arrow.getAccessibleContext().setAccessibleName("Reusable approval choices");
            JPopupMenu menu=ApprovalStyle.menu();
            for(JsonNode choice:r.path("approvalChoices")){
                if(java.util.Set.of("session_exact","always_exact","approve_once").contains(choice.path("action").asText()))continue;
                String lifetime=choice.path("lifetime").asText();
                String meaning=choice.path("enabled").asBoolean()?"Same kind of statement on these objects · "+("mcp_session".equals(lifetime)?"until this agent session ends":"until you revoke it"):"Not available for this request";
                JMenuItem item=ApprovalStyle.item(choice.path("label").asText(),meaning);
                item.setEnabled(choice.path("enabled").asBoolean());item.setToolTipText(choice.path("reason").asText()+" · "+choice.path("lifetime").asText());
                item.getAccessibleContext().setAccessibleDescription(item.getToolTipText());item.addActionListener(e->resolve(choice.path("action").asText(),true));menu.add(item);
            }
            String unavailable=ApprovalPresentation.reusableUnavailable(r);
            if(!unavailable.isBlank()){
                menu.add(ApprovalStyle.separator());
                JLabel explanation=ApprovalStyle.wrapped(unavailable,300);
                explanation.setName("approval-reuse-unavailable");explanation.setForeground(ApprovalStyle.MUTED);
                explanation.getAccessibleContext().setAccessibleName("Reusable approval unavailable");
                explanation.getAccessibleContext().setAccessibleDescription(unavailable);menu.add(explanation);
            }
            arrow.addActionListener(e->ApprovalStyle.showAbove(menu,arrow,true));arrow.putClientProperty("approval.popup",menu);
            if(menu.getComponentCount()>0)actions.add(arrow);
            // Always allow (this session / until revoked) are first-class buttons; similar-statement rules stay in the menu.
            for(JsonNode choice:r.path("approvalChoices"))if(java.util.Set.of("session_exact","always_exact").contains(choice.path("action").asText())){
                JButton b=ApprovalStyle.button(choice.path("label").asText(),ApprovalStyle.Kind.SECONDARY);b.setEnabled(choice.path("enabled").asBoolean());b.setToolTipText(choice.path("reason").asText());
                b.getAccessibleContext().setAccessibleDescription(choice.path("reason").asText());String action=choice.path("action").asText();b.addActionListener(e->resolve(action,true));actions.add(b);
            }
        }else if(r.path("eligiblePersistentRead").asBoolean()){
            JButton persistent=ApprovalStyle.button("Allow selected read access",ApprovalStyle.Kind.SECONDARY);
            persistent.setToolTipText("Always allow this read on this target");
            persistent.addActionListener(e->resolve(r.has("projectId")?"always_binding_read":"always_connection_read",true));actions.add(persistent);
        }
        if(r.path("bypassAvailable").asBoolean()){
            // The button covers this connection, database and schema; its menu widens that to the connection or the whole session.
            String connection=r.path("connectionName").asText(r.path("target").path("connectionName").asText("this connection")),target=r.path("bypassTarget").asText(connection);
            JButton bypass=ApprovalStyle.button("Bypass approvals",ApprovalStyle.Kind.SECONDARY);bypass.setName("approval-bypass");
            bypass.setToolTipText("Approve this request and every later request from this agent session to "+target+" without asking, until the session ends");
            bypass.getAccessibleContext().setAccessibleDescription(bypass.getToolTipText());bypass.addActionListener(e->resolve(ReusableApprovals.BYPASS,true,bypassScope(ReusableApprovals.BYPASS_TARGET)));actions.add(bypass);
            JButton wider=ApprovalStyle.button("▾",ApprovalStyle.Kind.SECONDARY);wider.setName("approval-bypass-scope");wider.setToolTipText("Bypass approvals scope");wider.getAccessibleContext().setAccessibleName("Bypass approvals scope");
            JPopupMenu scopes=ApprovalStyle.menu();
            String[][] items={{ReusableApprovals.BYPASS_TARGET,"This database and schema","Every later request to "+target+"; statements naming another schema still ask"},
                {ReusableApprovals.BYPASS_CONNECTION,"This connection","Every later request to any database or schema on "+connection},
                {ReusableApprovals.BYPASS_SESSION,"Everything in this agent session","Every later request from this agent session, on every connection"}};
            for(String[] item:items){JMenuItem choice=ApprovalStyle.item(item[1],item[2]);choice.setName("approval-bypass-"+item[0]);choice.setToolTipText(item[2]);
                choice.getAccessibleContext().setAccessibleDescription(item[2]);choice.addActionListener(e->resolve(ReusableApprovals.BYPASS,true,bypassScope(item[0])));scopes.add(choice);}
            wider.addActionListener(e->ApprovalStyle.showAbove(scopes,wider,true));wider.putClientProperty("approval.popup",scopes);actions.add(wider);
        }
        actions.add(once);
        decisions.add(actions,BorderLayout.CENTER);
        footer.add(meta,BorderLayout.CENTER);footer.add(decisions,BorderLayout.SOUTH);
        body.add(footer,BorderLayout.SOUTH);
        return new Content(body,countdown,deny,summary);
    }
    private void releaseInitialRaise(){
        if(raiseTimer!=null){raiseTimer.stop();raiseTimer=null;}
        if(backdrop!=null&&backdrop.isAlwaysOnTop())backdrop.setAlwaysOnTop(false);
        if(card!=null&&card.isAlwaysOnTop())card.setAlwaysOnTop(false);
    }
    private void chooseReadScope(JsonNode request,String level){
        var selectors=Profiles.JSON.createArrayNode();java.util.Set<String> seen=new java.util.HashSet<>();
        for(JsonNode original:request.path("readGrantDraft").path("selectors").isArray()?request.path("readGrantDraft").path("selectors"):request.path("selectPermission").path("selectors")){
            com.fasterxml.jackson.databind.node.ObjectNode selector=original.deepCopy();selector.put("level",level);
            if(!level.equals("object"))selector.remove("object");
            if(level.equals("database")||level.equals("connection"))selector.remove("schema");
            if(level.equals("connection"))selector.remove("database");
            if(level.equals("object")&&!selector.has("object")||java.util.Set.of("object","schema").contains(level)&&!selector.has("schema"))continue;
            if(seen.add(selector.toString()))selectors.add(selector);
        }
        if(selectors.isEmpty()){JOptionPane.showMessageDialog(card,"This query has no concrete table selection. Choose a schema or database scope.");return;}
        JComboBox<String> duration=new JComboBox<>(new String[]{"This MCP session","Until revoked"});duration.getAccessibleContext().setAccessibleName("Permission duration");duration.setSelectedIndex(request.path("readGrantDraft").path("lifetime").asText().equals("until_revoked")?1:0);
        JTextArea preview=new JTextArea(request.path("agentName").asText()+"\n"+selectors.toPrettyString()+"\nIncludes scoped metadata. Broad scopes include future objects and system catalogs. Database privileges still apply.");preview.setEditable(false);preview.setLineWrap(true);preview.setWrapStyleWord(true);preview.setRows(10);preview.setColumns(55);
        JPanel panel=new JPanel(new BorderLayout(0,8));panel.add(new JScrollPane(preview),BorderLayout.CENTER);panel.add(duration,BorderLayout.SOUTH);
        if(JOptionPane.showOptionDialog(card,panel,"Allow SELECTs",JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE,null,new String[]{"Grant and run","Cancel"},"Cancel")!=0)return;
        var grant=Profiles.JSON.createObjectNode().put("lifetime",duration.getSelectedIndex()==0?"mcp_session":"until_revoked");grant.set("selectors",selectors);
        var options=Profiles.JSON.createObjectNode();options.set("readGrant",grant);resolve(ReadPermissions.ACTION,true,options);
    }
    private static JsonNode bypassScope(String level){return Profiles.JSON.createObjectNode().put("bypassScope",level);}
    private void resolve(String action,boolean acknowledged){resolve(action,acknowledged,Profiles.JSON.createObjectNode());}
    private void resolve(String action,boolean acknowledged,JsonNode options){if(resolving)return;resolving=true;Consumer<ApprovalBroker.Decision> callback=decision;disposeWindows();if(callback!=null)callback.accept(new ApprovalBroker.Decision(action,acknowledged,options));}
    public void dismiss(){if(Boolean.TRUE.equals(usable)||card!=null||backdrop!=null)EventQueue.invokeLater(this::disposeWindows);}
    private void disposeWindows(){if(raiseTimer!=null){raiseTimer.stop();raiseTimer=null;}if(timer!=null){timer.stop();timer=null;}if(card!=null){JDialog old=card;card=null;old.dispose();}if(backdrop!=null){JFrame old=backdrop;backdrop=null;old.dispose();}request=null;decision=null;}
    public void handoff(URI uri,String code){EventQueue.invokeLater(()->{
        JTextArea text=new JTextArea("Open this local page in your browser:\n"+uri+"\n\nPairing code: "+code+"\n\nThe code expires with this approval.");text.setEditable(false);text.setLineWrap(true);text.setWrapStyleWord(true);text.setColumns(48);text.setRows(7);
        JOptionPane.showMessageDialog(null,text,"Code Graph detailed approval",JOptionPane.INFORMATION_MESSAGE);
    });}
    public void close(){closed=true;dismiss();}
}
