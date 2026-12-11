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
    static Rectangle chooseBounds(Point pointer,List<Rectangle> displays,Rectangle primary){
        if(pointer!=null)for(Rectangle bounds:displays)if(bounds.contains(pointer))return new Rectangle(bounds);
        return new Rectangle(primary);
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
                JPanel body=new JPanel(new BorderLayout(0,14));body.setBackground(new Color(32,39,53));body.setBorder(new EmptyBorder(14,20,16,20));ApprovalTitleBar.install(card,body);
                JPanel heading=new JPanel(new BorderLayout(10,0));heading.setOpaque(false);
                JLabel icon=new JLabel("◇");icon.setForeground(new Color(99,179,237));icon.setFont(icon.getFont().deriveFont(34f));icon.getAccessibleContext().setAccessibleName("Code Graph application");heading.add(icon,BorderLayout.WEST);
                boolean editor=r.path("type").asText().equals("editor_pairing"),summary=!editor&&!ApprovalPresentation.complex(r)&&r.has("sql");
                JLabel title=new JLabel(summary?"Approve this database request?":"Code Graph · Approval required");title.setForeground(Color.WHITE);title.setFont(title.getFont().deriveFont(Font.BOLD,21f));heading.add(title);
                body.add(heading,BorderLayout.NORTH);
                ApprovalDetailsView details=new ApprovalDetailsView(ApprovalPresentation.html(r));details.installShortcuts(card.getRootPane());
                if(summary){
                    // Connection, database, schema and SQL up front; everything else on request.
                    JPanel center=new JPanel(new BorderLayout(0,8));center.setOpaque(false);
                    center.add(new ApprovalSummaryView(r),BorderLayout.NORTH);
                    JToggleButton more=new JToggleButton("Show details ▸");more.setName("approval-show-details");more.setHorizontalAlignment(SwingConstants.LEFT);
                    details.setVisible(false);
                    more.addActionListener(e->{details.setVisible(more.isSelected());more.setText(more.isSelected()?"Hide details ▾":"Show details ▸");
                        if(more.isSelected()&&card.getHeight()<620)card.setSize(card.getWidth(),Math.min(card.getGraphicsConfiguration().getBounds().height-80,760));card.revalidate();});
                    JPanel detailsPanel=new JPanel(new BorderLayout(0,6));detailsPanel.setOpaque(false);
                    JPanel toggleRow=new JPanel(new FlowLayout(FlowLayout.LEFT,0,0));toggleRow.setOpaque(false);toggleRow.add(more);
                    detailsPanel.add(toggleRow,BorderLayout.NORTH);detailsPanel.add(details,BorderLayout.CENTER);
                    center.add(detailsPanel,BorderLayout.CENTER);body.add(center,BorderLayout.CENTER);
                }else body.add(details,BorderLayout.CENTER);
                JPanel footer=new JPanel();footer.setOpaque(false);footer.setLayout(new BoxLayout(footer,BoxLayout.Y_AXIS));
                boolean mutation=r.path("mutation").asBoolean(!r.path("eligiblePersistentRead").asBoolean());
                JLabel risk=new JLabel(editor?"Script collaboration only · No SQL execution or file saving":mutation?"This action can change database or application configuration.":"Read-only access requested.");
                risk.setForeground(mutation?new Color(255,183,104):new Color(154,213,187));if(!summary)footer.add(risk);
                JLabel confirmation=new JLabel(editor?"Choose a browser workspace. Database permissions remain unchanged.":"Choosing Allow confirms the exact request, target, and displayed risks.");confirmation.setForeground(Color.WHITE);if(!summary)footer.add(confirmation);
                if(r.has("readGrantError")){JLabel error=new JLabel(r.path("readGrantError").asText());error.setForeground(new Color(255,183,104));footer.add(error);}JLabel countdown=new JLabel();countdown.setForeground(new Color(185,198,216));footer.add(countdown);
                JLabel limitation=new JLabel("Application consent · No operating-system administrator privileges");limitation.setForeground(new Color(185,198,216));if(!summary)footer.add(limitation);
                JPanel actions=new JPanel(new FlowLayout(FlowLayout.RIGHT));actions.setOpaque(false);
                JButton deny=new JButton("Deny");deny.addActionListener(e->resolve("reject",false));actions.add(deny);
                if(editor){
                    JButton existing=new JButton("Use existing DBA tab");existing.setToolTipText("Approve collaboration; choose a tab in the browser if several are open");existing.addActionListener(e->resolve("editor_existing",true));actions.add(existing);
                    JButton fresh=new JButton("Open new DBA workspace");fresh.setToolTipText("Approve collaboration in a new workspace in your default browser");fresh.addActionListener(e->resolve("editor_new",true));actions.add(fresh);
                }else if(ApprovalPresentation.complex(r)){
                    JButton review=new JButton("Open detailed review in browser");review.addActionListener(e->{review.setEnabled(false);detailed.run();});actions.add(review);
                }else{
                    JButton once=new JButton("Allow once");once.addActionListener(e->resolve("approve_once",true));once.getAccessibleContext().setAccessibleDescription("Approve this exact request once without creating a permission");actions.add(once);
                    if(r.has("selectPermission")){
                        JButton read=new JButton("Allow SELECTs…");read.setEnabled(r.path("selectPermission").path("eligible").asBoolean());read.setToolTipText(r.path("selectPermission").path("reason").asText());
                        JPopupMenu scopes=new JPopupMenu();String[] levels={"object","schema","database","connection"},labels={"These tables/views…","These schemas…","These databases…","This connection…"};
                        for(int i=0;i<levels.length;i++){String level=levels[i];JMenuItem item=new JMenuItem(labels[i]);item.addActionListener(e->chooseReadScope(r,level));scopes.add(item);}
                        JMenuItem custom=new JMenuItem("Custom selection…");custom.addActionListener(e->detailed.run());scopes.add(custom);
                        read.addActionListener(e->scopes.show(read,0,read.getHeight()));actions.add(read);
                    }
                    // Always allow (this session / until revoked) are first-class buttons; similar-statement rules stay in the menu.
                    for(JsonNode choice:r.path("approvalChoices"))if(java.util.Set.of("session_exact","always_exact").contains(choice.path("action").asText())){
                        JButton b=new JButton(choice.path("label").asText());b.setEnabled(choice.path("enabled").asBoolean());b.setToolTipText(choice.path("reason").asText());
                        b.getAccessibleContext().setAccessibleDescription(choice.path("reason").asText());String action=choice.path("action").asText();b.addActionListener(e->resolve(action,true));actions.add(b);
                    }
                    if(r.path("approvalChoices").isArray()){
                        JButton arrow=new JButton("▾");arrow.setToolTipText("Reusable approval choices");arrow.getAccessibleContext().setAccessibleName("Reusable approval choices");
                        JPopupMenu menu=new JPopupMenu();menu.setBackground(new Color(32,39,53));menu.setForeground(Color.WHITE);
                        for(JsonNode choice:r.path("approvalChoices")){
                            if(java.util.Set.of("session_exact","always_exact","approve_once").contains(choice.path("action").asText()))continue;
                            JMenuItem item=new JMenuItem(choice.path("label").asText());item.setBackground(new Color(32,39,53));item.setForeground(Color.WHITE);
                            item.setEnabled(choice.path("enabled").asBoolean());item.setToolTipText(choice.path("reason").asText()+" · "+choice.path("lifetime").asText());
                            item.getAccessibleContext().setAccessibleDescription(item.getToolTipText());item.addActionListener(e->resolve(choice.path("action").asText(),true));menu.add(item);
                        }
                        String unavailable=ApprovalPresentation.reusableUnavailable(r);
                        if(!unavailable.isBlank()){
                            menu.addSeparator();
                            JLabel explanation=new JLabel("<html><body style='width:280px'>"+ApprovalPresentation.escape(unavailable)+"</body></html>");
                            explanation.setName("approval-reuse-unavailable");explanation.setForeground(new Color(185,198,216));
                            explanation.setBorder(new EmptyBorder(8,12,8,12));
                            explanation.getAccessibleContext().setAccessibleName("Reusable approval unavailable");
                            explanation.getAccessibleContext().setAccessibleDescription(unavailable);menu.add(explanation);
                        }
                        arrow.addActionListener(e->menu.show(arrow,Math.min(0,arrow.getWidth()-menu.getPreferredSize().width),arrow.getHeight()));actions.add(arrow);
                    }else if(r.path("eligiblePersistentRead").asBoolean()){
                        JComboBox<String> choices=new JComboBox<>(new String[]{"Always allow this read on this target"});
                        JButton persistent=new JButton("Allow selected read access");
                        persistent.addActionListener(e->resolve(r.has("projectId")?"always_binding_read":"always_connection_read",true));
                        actions.add(choices);actions.add(persistent);
                    }
                }
                footer.add(actions);body.add(footer,BorderLayout.SOUTH);
                card.getRootPane().registerKeyboardAction(e->resolve("reject",false),KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),JComponent.WHEN_IN_FOCUSED_WINDOW);
                WindowAdapter close=new WindowAdapter(){public void windowClosing(WindowEvent e){resolve("reject",false);}};card.addWindowListener(close);backdrop.addWindowListener(close);
                // Switching apps hides the input-blocking backdrop. Returning to the card restores it without stealing focus.
                card.addWindowFocusListener(new WindowAdapter(){
                    public void windowLostFocus(WindowEvent e){if(e.getWindow()==card&&backdrop!=null){releaseInitialRaise();backdrop.setVisible(false);}}
                    public void windowGainedFocus(WindowEvent e){JDialog current=card;JFrame shade=backdrop;if(e.getWindow()==current&&current!=null&&shade!=null&&!resolving){shade.setVisible(true);if(card==current&&current.isDisplayable())current.toFront();}}
                });
                int width=Math.min(820,Math.max(320,bounds.width-64)),height=Math.min(summary?Math.max(420,body.getPreferredSize().height+40):680,Math.max(240,bounds.height-80));
                card.setSize(width,height);card.setMinimumSize(new Dimension(Math.min(440,width),Math.min(300,height)));
                card.setLocation(bounds.x+(bounds.width-width)/2,bounds.y+(bounds.height-height)/2);
                long expires=r.path("expiresAt").asLong();
                timer=new Timer(1000,e->{try{long seconds=Math.max(0,(expires-System.currentTimeMillis()+999)/1000);countdown.setText(seconds+" seconds remaining · "+waitingCount+" request"+(waitingCount==1?"":"s")+" waiting");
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
