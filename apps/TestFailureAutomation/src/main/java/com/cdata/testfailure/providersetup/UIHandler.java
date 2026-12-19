package com.cdata.testfailure.providersetup;

import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.RoundRectangle2D;

/**
 * Handles UI interactions for Phase-2 provider setup.
 */
public final class UIHandler {

    public static final String TRIGGER_PHRASE = "Provider Setup";

    public record SetupInput(String providerName, String edition, String version,
                             boolean skipUpdates, boolean openIntelliJ,
                             boolean openExistingOnly, String action,
                             boolean alreadyBuilt,
                             boolean sequential, java.util.List<String> providerNames) {}

    public static final String ACTION_SETUP   = "Setup";
    public static final String ACTION_TESTS   = "Run tests";
    public static final String ACTION_DOCS    = "Build docs";
    public static final String ACTION_COMPILE = "Compile check";

    // ── Palette ─────────────────────────────────────────────────────────────
    private static final Color BG_TOP        = new Color(13, 17, 38);        // deep navy
    private static final Color BG_BOT        = new Color(22, 10, 46);        // deep purple
    private static final Color CARD_BG       = new Color(255, 255, 255, 9);  // glass card
    private static final Color ACCENT        = new Color(99, 102, 241);      // indigo
    private static final Color ACCENT_GLOW   = new Color(99, 102, 241, 60);
    private static final Color ACCENT_HOVER  = new Color(79,  82, 221);
    private static final Color ACCENT_LIGHT  = new Color(165, 180, 252);     // indigo-300
    private static final Color GREEN         = new Color(52, 211, 153);      // emerald
    private static final Color GREEN_DIM     = new Color(52, 211, 153, 20);
    private static final Color AMBER         = new Color(251, 191, 36);
    private static final Color AMBER_DIM     = new Color(251, 191, 36, 20);
    private static final Color RED_SOFT      = new Color(248, 113, 113);
    private static final Color RED_DIM       = new Color(248, 113, 113, 20);
    private static final Color TEXT_WHITE    = new Color(248, 250, 252);
    private static final Color TEXT_MUTED    = new Color(148, 163, 184);
    private static final Color TEXT_SUBTLE   = new Color(100, 116, 139);
    private static final Color FIELD_BG      = new Color(255, 255, 255, 12);
    private static final Color FIELD_BORDER  = new Color(255, 255, 255, 25);
    private static final Color DIVIDER       = new Color(255, 255, 255, 14);

    private UIHandler() {}

    public static boolean isProviderSetupMode(String[] args) {
        if (args == null || args.length == 0) return false;
        return String.join(" ", args).trim().equalsIgnoreCase(TRIGGER_PHRASE);
    }

    public static SetupInput promptSetupInput() {
        final SetupInput[] result = {null};
        try {
            SwingUtilities.invokeAndWait(() -> result[0] = showSetupDialog());
        } catch (Exception e) {
            System.out.println("Failed to show popup dialog: " + e.getMessage());
        }
        return result[0];
    }

    // ════════════════════════════════════════════════════════════════════════
    // Dialog
    // ════════════════════════════════════════════════════════════════════════
    /**
     * Tiny undecorated owner frame. Windows only gives a window a taskbar button if it (or its owner) is a
     * visible frame, so dialogs owned by this stay reachable via the taskbar / Alt+Tab instead of getting lost
     * behind other apps (a null-owner dialog has no taskbar button).
     */
    private static JFrame taskbarOwner(String title) {
        JFrame owner = new JFrame(title);
        owner.setUndecorated(true);
        owner.setSize(1, 1);
        owner.setLocation(-32000, -32000);
        owner.setVisible(true);
        return owner;
    }

    /** Always-on-top, taskbar-visible replacement for JOptionPane.showInputDialog(null, ...). Returns null on cancel. */
    public static String promptText(String message, String title, String prefill) {
        final String[] out = {null};
        Runnable r = () -> {
            JFrame owner = taskbarOwner(title);
            try {
                javax.swing.JOptionPane pane = new javax.swing.JOptionPane(message,
                        javax.swing.JOptionPane.PLAIN_MESSAGE, javax.swing.JOptionPane.OK_CANCEL_OPTION);
                pane.setWantsInput(true);
                pane.setInitialSelectionValue(prefill == null ? "" : prefill);
                pane.setInitialValue(null);
                JDialog d = pane.createDialog(owner, title);
                d.setAlwaysOnTop(true);
                d.setLocationRelativeTo(null);
                d.setVisible(true);
                Object v = pane.getValue();
                if (v instanceof Integer && (Integer) v == javax.swing.JOptionPane.OK_OPTION) {
                    Object in = pane.getInputValue();
                    out[0] = in == null || in == javax.swing.JOptionPane.UNINITIALIZED_VALUE ? "" : in.toString();
                }
                d.dispose();
            } finally {
                owner.dispose();
            }
        };
        try {
            if (SwingUtilities.isEventDispatchThread()) r.run(); else SwingUtilities.invokeAndWait(r);
        } catch (Exception e) {
            System.out.println("Failed to show input dialog: " + e.getMessage());
        }
        return out[0];
    }

    private static SetupInput showSetupDialog() {
        JFrame taskbarOwner = taskbarOwner("Provider Debug Setup");
        JDialog dialog = new JDialog(taskbarOwner, "Debug Setup", true);
        dialog.setUndecorated(true);
        dialog.setSize(500, 635);
        dialog.setLocationRelativeTo(null);
        dialog.setAlwaysOnTop(true);

        final SetupInput[] input = {null};

        // ── Root panel — gradient background ───────────────────────────────
        JPanel root = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                // gradient fill
                g2.setPaint(new GradientPaint(0, 0, BG_TOP, getWidth(), getHeight(), BG_BOT));
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 24, 24);
                // subtle border glow
                g2.setStroke(new BasicStroke(1.5f));
                g2.setColor(new Color(99, 102, 241, 80));
                g2.drawRoundRect(1, 1, getWidth()-3, getHeight()-3, 24, 24);
                g2.dispose();
            }
        };
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setOpaque(false);
        root.setBorder(BorderFactory.createEmptyBorder(28, 36, 26, 36));
        dialog.setContentPane(root);

        // ── Header area ────────────────────────────────────────────────────
        JLabel badge = new JLabel("⚙  PROVIDER DEBUG SETUP", SwingConstants.CENTER);
        badge.setForeground(ACCENT_LIGHT);
        badge.setFont(new Font("Segoe UI", Font.BOLD, 10));
        badge.setAlignmentX(Component.CENTER_ALIGNMENT);
        badge.setBorder(BorderFactory.createEmptyBorder(0, 0, 8, 0));

        JLabel title = new JLabel("Configure Debug Project", SwingConstants.CENTER);
        title.setForeground(TEXT_WHITE);
        title.setFont(new Font("Segoe UI", Font.BOLD, 22));
        title.setAlignmentX(Component.CENTER_ALIGNMENT);

        JLabel subtitle = new JLabel("Select version, edition and provider to set up", SwingConstants.CENTER);
        subtitle.setForeground(TEXT_MUTED);
        subtitle.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        subtitle.setAlignmentX(Component.CENTER_ALIGNMENT);
        subtitle.setBorder(BorderFactory.createEmptyBorder(4, 0, 20, 0));

        // ── Provider input field ────────────────────────────────────────────
        JLabel fieldLabel = makeLabel("Provider Name", TEXT_MUTED, 11, Font.BOLD);

        final boolean[] hasPlaceholder = {true};
        JTextField field = new JTextField(20) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(FIELD_BG);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
                if (isFocusOwner()) {
                    g2.setColor(ACCENT_GLOW);
                    g2.setStroke(new BasicStroke(2f));
                    g2.drawRoundRect(1, 1, getWidth()-3, getHeight()-3, 14, 14);
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        field.setOpaque(false);
        field.setForeground(new Color(148, 163, 184, 140));
        field.setCaretColor(ACCENT_LIGHT);
        field.setFont(new Font("Segoe UI", Font.PLAIN, 15));
        field.setHorizontalAlignment(JTextField.LEFT);
        field.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(FIELD_BORDER, 1, true),
                BorderFactory.createEmptyBorder(11, 16, 11, 16)));
        field.setMaximumSize(new Dimension(Integer.MAX_VALUE, 46));
        field.setAlignmentX(Component.CENTER_ALIGNMENT);
        field.setText("e.g.  ZohoProjects");
        field.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) {
                if (hasPlaceholder[0]) { field.setText(""); field.setForeground(TEXT_WHITE); hasPlaceholder[0] = false; }
                field.repaint();
            }
            @Override public void focusLost(FocusEvent e) {
                if (field.getText().trim().isEmpty()) {
                    field.setText("e.g.  ZohoProjects");
                    field.setForeground(new Color(148, 163, 184, 140));
                    hasPlaceholder[0] = true;
                }
                field.repaint();
            }
        });

        // ── Divider ─────────────────────────────────────────────────────────
        JSeparator sep1 = new JSeparator() {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(DIVIDER); g.fillRect(0, getHeight()/2, getWidth(), 1);
            }
        };
        sep1.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        sep1.setAlignmentX(Component.CENTER_ALIGNMENT);

        // ── Version + Edition row ────────────────────────────────────────────
        JPanel selRow = new JPanel(new GridLayout(1, 3, 14, 0));
        selRow.setOpaque(false);
        selRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 72));
        selRow.setAlignmentX(Component.CENTER_ALIGNMENT);

        JComboBox<String> versionCombo = makeCombo(new String[]{"v25", "v26", "v27"}, 1);
        JComboBox<String> editionCombo = makeCombo(new String[]{"jdbc", "odbc", "ado", "powerbi", "tableau"}, 0);

        selRow.add(makeLabeledCombo("Version", versionCombo));
        selRow.add(makeLabeledCombo("Edition", editionCombo));
        JComboBox<String> actionCombo = makeCombo(
                new String[]{ACTION_SETUP, ACTION_TESTS, ACTION_DOCS, ACTION_COMPILE}, 0);
        selRow.add(makeLabeledCombo("Action", actionCombo));

        // ── Divider ─────────────────────────────────────────────────────────
        JSeparator sep2 = new JSeparator() {
            @Override protected void paintComponent(Graphics g) {
                g.setColor(DIVIDER); g.fillRect(0, getHeight()/2, getWidth(), 1);
            }
        };
        sep2.setMaximumSize(new Dimension(Integer.MAX_VALUE, 18));
        sep2.setAlignmentX(Component.CENTER_ALIGNMENT);

        // ── Options section label ────────────────────────────────────────────
        JLabel optLabel = makeLabel("OPTIONS", TEXT_SUBTLE, 10, Font.BOLD);
        optLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 6, 0));

        // ── Checkboxes ───────────────────────────────────────────────────────
        JCheckBox updateCb    = makeCheckRow("SVN / Git update",
                "Runs git pull + svn update first", TEXT_MUTED, ACCENT, true);
        JCheckBox intellijCb  = makeCheckRow("Open in IntelliJ after setup",
                "Launches the .ipr project automatically",              GREEN,  GREEN, true);
        JCheckBox existingCb  = makeCheckRow("Already existing provider setup",
                "Setup: open the project directly. Run tests / Compile check: skip provider setup and run directly", AMBER, AMBER, false);

        JCheckBox multiCb     = makeCheckRow("Multiple providers, one after another",
                "Type several provider names separated by commas or spaces. Each one runs to completion before the next starts; "
                        + "the window closes by itself and its output is saved to Downloads\\batch-<provider>-<action>-<date>.log",
                ACCENT_LIGHT, ACCENT_LIGHT, false);

        existingCb.addActionListener(e -> {
            if (existingCb.isSelected() && ACTION_SETUP.equals(actionCombo.getSelectedItem())) intellijCb.setSelected(true);
        });

        JPanel multiCard    = makeCheckCard(multiCb,    ACCENT_LIGHT, false);
        Component gap0 = Box.createVerticalStrut(7);
        JPanel updateCard   = makeCheckCard(updateCb,   ACCENT, true);
        JPanel intellijCard = makeCheckCard(intellijCb, GREEN,  true);
        JPanel existingCard = makeCheckCard(existingCb, AMBER,  false);
        Component gap1 = Box.createVerticalStrut(7);
        Component gap2 = Box.createVerticalStrut(7);

        Runnable syncActionOptions = () -> {
            Object a = actionCombo.getSelectedItem();
            boolean setup = ACTION_SETUP.equals(a);
            boolean docs  = ACTION_DOCS.equals(a);
            intellijCard.setVisible(setup);
            gap1.setVisible(setup);
            existingCard.setVisible(!docs);
            gap2.setVisible(!docs);
        };
        actionCombo.addActionListener(e -> syncActionOptions.run());

        JPanel cbCol = new JPanel();
        cbCol.setLayout(new BoxLayout(cbCol, BoxLayout.Y_AXIS));
        cbCol.setOpaque(false);
        cbCol.setAlignmentX(Component.CENTER_ALIGNMENT);
        cbCol.add(multiCard);
        cbCol.add(gap0);
        cbCol.add(updateCard);
        cbCol.add(gap1);
        cbCol.add(intellijCard);
        cbCol.add(gap2);
        cbCol.add(existingCard);
        syncActionOptions.run();

        // ── Buttons ──────────────────────────────────────────────────────────
        JPanel btnRow = new JPanel(new GridLayout(1, 2, 14, 0));
        btnRow.setOpaque(false);
        btnRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 48));
        btnRow.setAlignmentX(Component.CENTER_ALIGNMENT);
        btnRow.setBorder(BorderFactory.createEmptyBorder(18, 0, 0, 0));

        JButton okBtn     = makeFilledButton("▶  INITIALIZE", ACCENT,   ACCENT_HOVER);
        JButton cancelBtn = makeFilledButton("✕  CANCEL",     RED_SOFT, new Color(220, 60, 60));

        // ── Actions ──────────────────────────────────────────────────────────
        Runnable submit = () -> {
            String text = field.getText().trim();
            if (!text.isEmpty() && !hasPlaceholder[0]) {
                java.util.List<String> names = new java.util.ArrayList<>();
                if (multiCb.isSelected()) {
                    for (String part : text.split("[,;\\s]+")) {
                        if (!part.trim().isEmpty() && !names.contains(normalise(part.trim()))) names.add(normalise(part.trim()));
                    }
                }
                if (names.isEmpty()) names.add(normalise(text));
                input[0] = new SetupInput(
                        names.get(0),
                        (String) editionCombo.getSelectedItem(),
                        (String) versionCombo.getSelectedItem(),
                        !updateCb.isSelected(),
                        intellijCb.isSelected(),
                        existingCb.isSelected() && ACTION_SETUP.equals(actionCombo.getSelectedItem()),
                        (String) actionCombo.getSelectedItem(),
                        existingCb.isSelected(),
                        multiCb.isSelected() && names.size() > 1,
                        names);
            }
            dialog.dispose();
        };

        okBtn.addActionListener(e -> submit.run());
        cancelBtn.addActionListener(e -> dialog.dispose());
        field.addActionListener(e -> submit.run());
        dialog.getRootPane().registerKeyboardAction(e -> dialog.dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.getRootPane().setDefaultButton(okBtn);

        btnRow.add(okBtn);
        btnRow.add(cancelBtn);

        // ── Assemble ─────────────────────────────────────────────────────────
        root.add(badge);
        root.add(title);
        root.add(subtitle);
        root.add(fieldLabel);
        root.add(Box.createVerticalStrut(6));
        root.add(field);
        root.add(sep1);
        root.add(selRow);
        root.add(sep2);
        root.add(optLabel);
        root.add(cbCol);
        root.add(btnRow);

        // ── Draggable ────────────────────────────────────────────────────────
        final Point[] drag = {null};
        root.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e)  { drag[0] = e.getPoint(); }
            @Override public void mouseReleased(MouseEvent e) { drag[0] = null; }
        });
        root.addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (drag[0] != null) {
                    Point l = dialog.getLocation();
                    dialog.setLocation(l.x + e.getX() - drag[0].x, l.y + e.getY() - drag[0].y);
                }
            }
        });

        dialog.setVisible(true);
        dialog.dispose();
        taskbarOwner.dispose();
        return input[0];
    }

    // ════════════════════════════════════════════════════════════════════════
    // Widget helpers
    // ════════════════════════════════════════════════════════════════════════

    private static JLabel makeLabel(String text, Color color, int size, int style) {
        JLabel l = new JLabel(text);
        l.setForeground(color);
        l.setFont(new Font("Segoe UI", style, size));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private static JComboBox<String> makeCombo(String[] items, int selected) {
        JComboBox<String> cb = new JComboBox<>(items);
        cb.setSelectedIndex(selected);
        cb.setFont(new Font("Segoe UI", Font.BOLD, 14));
        cb.setBackground(new Color(255, 255, 255, 15));
        cb.setForeground(TEXT_WHITE);
        cb.setBorder(new LineBorder(FIELD_BORDER, 1, true));
        cb.setFocusable(false);
        // renderer for item colors
        cb.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(
                    JList<?> list, Object value, int index, boolean sel, boolean focus) {
                super.getListCellRendererComponent(list, value, index, sel, focus);
                setBackground(sel ? ACCENT : new Color(22, 17, 46));
                setForeground(TEXT_WHITE);
                setFont(new Font("Segoe UI", Font.BOLD, 14));
                setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));
                return this;
            }
        });
        return cb;
    }

    private static JPanel makeLabeledCombo(String labelText, JComboBox<String> combo) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        JLabel lbl = new JLabel(labelText.toUpperCase());
        lbl.setForeground(TEXT_SUBTLE);
        lbl.setFont(new Font("Segoe UI", Font.BOLD, 10));
        lbl.setBorder(BorderFactory.createEmptyBorder(0, 2, 5, 0));
        combo.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        combo.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.add(lbl);
        p.add(combo);
        return p;
    }

    /** Checkbox styled as an interactive card row with a left accent strip. */
    private static JPanel makeCheckCard(JCheckBox cb, Color accent, boolean checked) {
        cb.setSelected(checked);
        JPanel card = new JPanel() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                Color bg = cb.isSelected()
                        ? new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 18)
                        : new Color(255, 255, 255, 6);
                g2.setColor(bg);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
                if (cb.isSelected()) {
                    g2.setColor(accent);
                    g2.fillRoundRect(0, 0, 4, getHeight(), 4, 4);
                }
                g2.setColor(new Color(255, 255, 255, 14));
                g2.setStroke(new BasicStroke(1f));
                g2.drawRoundRect(0, 0, getWidth()-1, getHeight()-1, 12, 12);
                g2.dispose();
            }
        };
        card.setLayout(new BorderLayout(10, 0));
        card.setOpaque(false);
        card.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, 52));
        card.setAlignmentX(Component.CENTER_ALIGNMENT);
        card.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        card.add(cb, BorderLayout.CENTER);
        cb.addActionListener(e -> card.repaint());
        card.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                cb.setSelected(!cb.isSelected());
                cb.getActionListeners()[0 < cb.getActionListeners().length ? 0 : 0].actionPerformed(
                        new ActionEvent(cb, ActionEvent.ACTION_PERFORMED, ""));
                card.repaint();
            }
            @Override public void mouseEntered(MouseEvent e) { card.repaint(); }
            @Override public void mouseExited(MouseEvent e)  { card.repaint(); }
        });
        return card;
    }

    private static JCheckBox makeCheckRow(String label, String tooltip, Color textColor, Color accent, boolean checked) {
        JCheckBox cb = new JCheckBox(label);
        cb.setSelected(checked);
        cb.setOpaque(false);
        cb.setForeground(textColor);
        cb.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        cb.setFocusPainted(false);
        cb.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        cb.setToolTipText(tooltip);
        return cb;
    }

    /** Solid filled button with hover darkening effect. */
    private static JButton makeFilledButton(String text, Color base, Color hover) {
        JButton btn = new JButton(text) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                Color bg = getModel().isRollover() ? hover : base;
                g2.setColor(bg);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
                g2.dispose();
                super.paintComponent(g);
            }
        };
        btn.setForeground(Color.WHITE);
        btn.setFont(new Font("Segoe UI", Font.BOLD, 13));
        btn.setOpaque(false);
        btn.setContentAreaFilled(false);
        btn.setFocusPainted(false);
        btn.setBorderPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        btn.setPreferredSize(new Dimension(160, 44));
        btn.addMouseListener(new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent e) { btn.repaint(); }
            @Override public void mouseExited(MouseEvent e)  { btn.repaint(); }
        });
        return btn;
    }

    // ── Normalisation ────────────────────────────────────────────────────────

    static String normalise(String raw) {
        return raw.startsWith("Provider") ? raw : "Provider" + raw;
    }
}
