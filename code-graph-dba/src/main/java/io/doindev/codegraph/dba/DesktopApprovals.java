package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import java.awt.*;
import java.awt.event.*;
import java.net.URI;
import java.util.List;
import java.util.Set;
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
        // Left: the session's approval mode. Right: Deny, then Allow once with ▾ for reusable rules, strictest first.
        JPanel left=new JPanel(new FlowLayout(FlowLayout.LEFT,0,0));left.setOpaque(false);decisions.add(left,BorderLayout.WEST);
        if(r.path("modeChoices").isArray()&&r.path("modeChoices").size()>0){
            JButton mode=ApprovalStyle.button(modeLabel(r)+" ▾",ApprovalStyle.Kind.SECONDARY);mode.setName("approval-mode");
            mode.setToolTipText("Approval mode for this agent session: "+r.path("currentMode").path("label").asText("Default Approvals"));
            mode.getAccessibleContext().setAccessibleName("Approval mode");mode.getAccessibleContext().setAccessibleDescription(mode.getToolTipText());
            JPopupMenu menu=ApprovalStyle.menu();String group="";JMenu saved=null;
            for(JsonNode choice:r.path("modeChoices")){
                String g=choice.path("group").asText();
                if(!g.equals(group)){group=g;saved=null;if(menu.getComponentCount()>0)menu.add(ApprovalStyle.separator());if(!g.equals("default"))menu.add(heading(g.equals("full")?"Full Access — runs anything without asking":"Assisted Approvals — runs verified reads without asking"));}
                JMenuItem item=ApprovalStyle.item(choice.path("label").asText());item.setEnabled(choice.path("enabled").asBoolean());
                item.setName("approval-mode-"+choice.path("id").asText().replace(':','-'));
                item.setToolTipText(choice.path("reason").asText().isBlank()?choice.path("detail").asText():choice.path("reason").asText());
                item.addActionListener(e->choose("mode",choice));
                // Until-revoked rows (offered only when the connection allows them) sit in a submenu to keep the menu short.
                if(choice.path("lifetime").asText().equals("until_revoked")){if(saved==null){saved=submenu("Until revoked");saved.setName("approval-mode-"+g+"-until-revoked");menu.add(saved);}saved.add(item);}
                else menu.add(item);
            }
            mode.addActionListener(e->ApprovalStyle.showAbove(menu,mode,false));mode.putClientProperty("approval.popup",menu);left.add(mode);
        }
        JPanel actions=new JPanel(new ApprovalStyle.WrapLayout(FlowLayout.RIGHT,8,0));actions.setOpaque(false);
        JButton deny=ApprovalStyle.button("Deny",ApprovalStyle.Kind.DENY);deny.setName("approval-deny");deny.addActionListener(e->resolve("reject",false));
        deny.getAccessibleContext().setAccessibleDescription("Reject this request. Escape and closing the window also deny.");actions.add(deny);
        JButton once=ApprovalStyle.button("Allow once",ApprovalStyle.Kind.PRIMARY);once.setName("approval-allow-once");once.addActionListener(e->resolve("approve_once",true));once.getAccessibleContext().setAccessibleDescription("Approve this exact request once without creating a permission");
        actions.add(once);
        if(r.path("allowChoices").size()>1){
            JButton arrow=ApprovalStyle.button("▾",ApprovalStyle.Kind.PRIMARY);arrow.setName("approval-allow-menu");arrow.setToolTipText("Allow this and similar requests without asking");
            arrow.getAccessibleContext().setAccessibleName("More ways to allow");
            JPopupMenu menu=ApprovalStyle.menu();String group="";JMenu saved=null;
            for(JsonNode choice:r.path("allowChoices")){
                String g=choice.path("group").asText();if(g.equals("once"))continue;
                if(!g.equals(group)){
                    group=g;
                    if(g.equals("select_always")){saved=submenu("All SELECT statements · until revoked");saved.setName("approval-allow-select-always");menu.add(saved);}
                    else{if(Set.of("select_session","custom").contains(g)||menu.getComponentCount()==0)if(menu.getComponentCount()>0)menu.add(ApprovalStyle.separator());if(g.equals("select_session"))menu.add(heading("All SELECT statements · this session"));}
                }
                JMenuItem item=ApprovalStyle.item(choice.path("label").asText());
                item.setEnabled(choice.path("enabled").asBoolean());item.setName("approval-allow-"+choice.path("id").asText().replace(':','-'));
                item.setToolTipText(choice.path("enabled").asBoolean()?choice.path("detail").asText():choice.path("reason").asText());
                item.addActionListener(e->{if(ApprovalChoices.CUSTOM.equals(choice.path("id").asText()))detailed.run();else choose("rule",choice);});
                if(g.equals("select_always"))saved.add(item);else menu.add(item);
            }
            String unavailable=ApprovalPresentation.reusableUnavailable(r);
            if(!unavailable.isBlank()){
                menu.add(ApprovalStyle.separator());JLabel explanation=ApprovalStyle.wrapped(unavailable,300);
                explanation.setName("approval-reuse-unavailable");explanation.setForeground(ApprovalStyle.MUTED);
                explanation.getAccessibleContext().setAccessibleName("Reusable approval unavailable");explanation.getAccessibleContext().setAccessibleDescription(unavailable);menu.add(explanation);
            }
            arrow.addActionListener(e->ApprovalStyle.showAbove(menu,arrow,true));arrow.putClientProperty("approval.popup",menu);actions.add(arrow);
        }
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
    static String modeLabel(JsonNode r){return switch(r.path("currentMode").path("mode").asText("default")){case "full"->"Full Access";case "assisted"->"Assisted Approvals";default->"Default Approvals";};}
    private static JMenu submenu(String text){
        JMenu m=new JMenu(text);m.setFont(m.getFont().deriveFont(Font.PLAIN,13f));m.setForeground(ApprovalStyle.TEXT);m.setBackground(ApprovalStyle.SURFACE);m.setOpaque(true);
        m.setBorder(new EmptyBorder(7,16,7,18));JPopupMenu popup=m.getPopupMenu();popup.setBackground(ApprovalStyle.SURFACE);popup.setBorder(ApprovalStyle.menu().getBorder());return m;
    }
    /** A section heading inside a menu (not selectable). */
    private static JComponent heading(String text){JLabel h=new JLabel(text);h.setOpaque(true);h.setBackground(ApprovalStyle.SURFACE);h.setForeground(ApprovalStyle.SUBTLE);h.setFont(h.getFont().deriveFont(Font.BOLD,11.5f));h.setBorder(new EmptyBorder(6,16,3,18));h.getAccessibleContext().setAccessibleDescription("Section heading");return h;}
    /** A mode or rule choice; a PROD choice first shows the server's confirmation text. */
    private void choose(String action,JsonNode choice){
        boolean confirmed=false;
        if(choice.has("confirm")){
            if(JOptionPane.showOptionDialog(card,ApprovalStyle.wrapped(choice.path("confirm").asText(),420),"Confirm on PROD",JOptionPane.OK_CANCEL_OPTION,JOptionPane.WARNING_MESSAGE,null,new String[]{"Confirm","Cancel"},"Cancel")!=0)return;
            confirmed=true;
        }
        resolve(action,true,Profiles.JSON.createObjectNode().put("choice",choice.path("id").asText()).put("confirmed",confirmed));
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
