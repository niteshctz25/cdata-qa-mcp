package com.cdata.testfailure.rootcauseanalysisreport;

import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.RoundRectangle2D;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Swing popup dialog for Phase-3 Root Cause Analysis input.
 * <p>
 * Design: gradient indigo header · white card body · focus-glow fields · filled primary button.
 * <b>Phase-3 only — no dependency on Phase-1 or Phase-2 classes.</b>
 */
public final class RootCauseUIHandler {

    // ── Palette ──────────────────────────────────────────────────────────────
    private static final Color HDR_FROM    = new Color(67,  56, 202);   // #4338ca deep indigo
    private static final Color HDR_TO      = new Color(99, 102, 241);   // #6366f1 indigo
    private static final Color BG_BODY     = new Color(255, 255, 255);  // white
    private static final Color BG_OUTER    = new Color(241, 245, 249);  // #f1f5f9 slate-100
    private static final Color ACCENT      = new Color(79,  70, 229);   // #4f46e5
    private static final Color TEXT_MAIN   = new Color(15,  23,  42);   // #0f172a
    private static final Color TEXT_DIM    = new Color(100,116,139);    // #64748b
    private static final Color BORDER_IDLE = new Color(203,213,225);    // #cbd5e1
    private static final Color BORDER_FOCUS= new Color(99, 102,241);    // accent
    private static final Color RED_BTN     = new Color(220, 38,  38);   // #dc2626

    private RootCauseUIHandler() {}

    public static RootCauseInput promptInput(String defaultDriversPath) {
        final RootCauseInput[] result = {null};
        try {
            SwingUtilities.invokeAndWait(() -> result[0] = showDialog(defaultDriversPath));
        } catch (Exception e) {
            System.err.println("[Phase-3] Dialog error: " + e.getMessage());
        }
        return result[0];
    }

    // ── Dialog ────────────────────────────────────────────────────────────────

    private static RootCauseInput showDialog(String defaultDriversPath) {
        JDialog dialog = new JDialog((Frame) null, "Root Cause Analysis", true);
        dialog.setUndecorated(true);
        dialog.setSize(500, 640);
        dialog.setLocationRelativeTo(null);
        dialog.setAlwaysOnTop(true);

        final RootCauseInput[] input = {null};

        // ── Outer wrapper (outer glow / shadow illusion) ──────────────────────
        JPanel wrapper = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                // Soft shadow ring
                g2.setColor(new Color(79, 70, 229, 28));
                g2.fillRoundRect(4, 4, getWidth()-8, getHeight()-8, 24, 24);
                g2.setColor(BG_OUTER);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 20, 20);
                g2.dispose();
            }
        };
        wrapper.setOpaque(false);
        wrapper.setBorder(BorderFactory.createEmptyBorder(2, 2, 2, 2));

        // ── Card (rounded white body) ─────────────────────────────────────────
        JPanel card = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(BG_BODY);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 16, 16);
                g2.dispose();
            }
        };
        card.setOpaque(false);

        // ── Header panel with gradient ────────────────────────────────────────
        JPanel header = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                // Gradient top-to-bottom
                GradientPaint gp = new GradientPaint(0, 0, HDR_FROM, getWidth(), getHeight(), HDR_TO);
                g2.setPaint(gp);
                // Rounded only on top corners
                g2.fillRoundRect(0, 0, getWidth(), getHeight() + 20, 16, 16);
                g2.dispose();
            }
        };
        header.setOpaque(false);
        header.setPreferredSize(new Dimension(0, 100));
        header.setBorder(BorderFactory.createEmptyBorder(20, 28, 20, 28));

        // Phase badge
        JLabel badge = new JLabel("PHASE-3");
        badge.setFont(new Font("Segoe UI", Font.BOLD, 10));
        badge.setForeground(new Color(199, 210, 254)); // indigo-200
        badge.setOpaque(true);
        badge.setBackground(new Color(255, 255, 255, 35));
        badge.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(255,255,255,60), 1, true),
                BorderFactory.createEmptyBorder(2, 8, 2, 8)));

        JLabel titleLbl = new JLabel("Root Cause Analysis");
        titleLbl.setFont(new Font("Segoe UI", Font.BOLD, 20));
        titleLbl.setForeground(Color.WHITE);

        JLabel subLbl = new JLabel("Correlate failing providers with recent merged PRs");
        subLbl.setFont(new Font("Segoe UI", Font.PLAIN, 12));
        subLbl.setForeground(new Color(199, 210, 254)); // indigo-200

        JPanel hdrText = new JPanel();
        hdrText.setLayout(new BoxLayout(hdrText, BoxLayout.Y_AXIS));
        hdrText.setOpaque(false);
        hdrText.add(badge);
        hdrText.add(Box.createVerticalStrut(8));
        hdrText.add(titleLbl);
        hdrText.add(Box.createVerticalStrut(3));
        hdrText.add(subLbl);

        header.add(hdrText, BorderLayout.CENTER);

        // ── Form body ─────────────────────────────────────────────────────────
        JPanel form = new JPanel();
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setOpaque(false);
        form.setBorder(BorderFactory.createEmptyBorder(22, 28, 20, 28));

        // Date row
        JTextField startField = buildField(LocalDate.now().minusDays(7).toString());
        JTextField endField   = buildField(LocalDate.now().toString());

        JPanel dateRow = new JPanel(new GridLayout(1, 2, 12, 0));
        dateRow.setOpaque(false);
        dateRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
        dateRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        dateRow.add(boxed("Start Date (yyyy-MM-dd)", startField));
        dateRow.add(boxed("End Date (yyyy-MM-dd)", endField));
        form.add(dateRow);
        form.add(vgap(12));

        // Version selector row (v25 / v26)
        JPanel versionRow = new JPanel(new GridLayout(1, 2, 12, 0));
        versionRow.setOpaque(false);
        versionRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
        versionRow.setAlignmentX(Component.LEFT_ALIGNMENT);

        JComboBox<String> versionCombo = buildCombo(new String[]{"v25", "v26", "v27"}, 1);
        versionRow.add(boxedCombo("Build Version", versionCombo));
        // Second cell — empty filler to keep grid aligned
        JPanel filler = new JPanel(); filler.setOpaque(false);
        versionRow.add(filler);
        form.add(versionRow);
        form.add(vgap(12));

        // Drivers path
        JTextField driversField = buildField(defaultDriversPath);
        JPanel driversBox = boxed("Drivers Repo Path", driversField);
        driversBox.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
        driversBox.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(driversBox);
        form.add(vgap(14));

        // Providers label
        JLabel provLbl = new JLabel("Failing Providers  \u2014  one per line (optional)");
        provLbl.setFont(new Font("Segoe UI", Font.BOLD, 11));
        provLbl.setForeground(TEXT_DIM);
        provLbl.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(provLbl);
        form.add(vgap(5));

        // Providers textarea
        JTextArea provArea = new JTextArea(5, 20);
        provArea.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        provArea.setForeground(new Color(148, 163, 184));
        provArea.setBackground(BG_BODY);
        provArea.setCaretColor(ACCENT);
        provArea.setLineWrap(true);
        provArea.setWrapStyleWord(true);
        provArea.setBorder(BorderFactory.createEmptyBorder(9, 11, 9, 11));
        provArea.setText("e.g.\nBigCommerce\nGoogleAds\nOdoo");

        final LineBorder provBorderIdle  = new LineBorder(BORDER_IDLE,  1, true);
        final LineBorder provBorderFocus = new LineBorder(BORDER_FOCUS, 2, true);

        JScrollPane scroll = new JScrollPane(provArea) {
            @Override protected void paintBorder(Graphics g) {}
        };
        scroll.setBorder(provBorderIdle);
        scroll.setAlignmentX(Component.LEFT_ALIGNMENT);
        scroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 120));

        provArea.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) {
                scroll.setBorder(provBorderFocus);
                scroll.repaint();
                if (provArea.getText().startsWith("e.g.")) {
                    provArea.setText("");
                    provArea.setForeground(TEXT_MAIN);
                }
            }
            @Override public void focusLost(FocusEvent e) {
                scroll.setBorder(provBorderIdle);
                scroll.repaint();
                if (provArea.getText().trim().isEmpty()) {
                    provArea.setText("e.g.\nBigCommerce\nGoogleAds\nOdoo");
                    provArea.setForeground(new Color(148, 163, 184));
                }
            }
        });
        form.add(scroll);
        form.add(vgap(5));

        // Hint
        JLabel hint = new JLabel("Leave empty to display all merged PRs without filtering");
        hint.setFont(new Font("Segoe UI", Font.ITALIC, 11));
        hint.setForeground(new Color(148, 163, 184));
        hint.setAlignmentX(Component.LEFT_ALIGNMENT);
        form.add(hint);
        form.add(vgap(20));

        // Buttons
        JButton analyzeBtn = buildFilledButton("  Analyze  ", ACCENT);
        JButton cancelBtn  = buildOutlineButton("Cancel", RED_BTN);

        JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        btnRow.setOpaque(false);
        btnRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        btnRow.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        btnRow.add(cancelBtn);
        btnRow.add(analyzeBtn);
        form.add(btnRow);

        // ── Submit logic ──────────────────────────────────────────────────────
        Runnable submit = () -> {
            String s = startField.getText().trim();
            String e = endField.getText().trim();
            String d = driversField.getText().trim();
            String v = (String) versionCombo.getSelectedItem();
            if (s.isEmpty() || e.isEmpty()) {
                shake(dialog);
                JOptionPane.showMessageDialog(dialog, "Please enter both Start Date and End Date.",
                        "Missing input", JOptionPane.WARNING_MESSAGE);
                return;
            }
            String raw = provArea.getText().trim();
            List<String> providers = List.of();
            if (!raw.isEmpty() && !raw.startsWith("e.g.")) {
                providers = Arrays.stream(raw.split("[\\n,]+"))
                        .map(String::trim).filter(x -> !x.isEmpty())
                        .collect(Collectors.toList());
            }
            // Apply version substitution to drivers path
            String resolvedDriversPath = d.isEmpty() ? defaultDriversPath : d;
            resolvedDriversPath = applyVersion(resolvedDriversPath, v);
            input[0] = new RootCauseInput(s, e, providers, resolvedDriversPath, v);
            dialog.dispose();
        };

        analyzeBtn.addActionListener(ev -> submit.run());
        cancelBtn.addActionListener(ev -> dialog.dispose());
        startField.addActionListener(ev -> endField.requestFocus());
        endField.addActionListener(ev -> submit.run());

        dialog.getRootPane().registerKeyboardAction(
                ev -> dialog.dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.getRootPane().setDefaultButton(analyzeBtn);

        // ── Assemble ──────────────────────────────────────────────────────────
        card.add(header, BorderLayout.NORTH);
        card.add(form, BorderLayout.CENTER);
        wrapper.add(card);
        dialog.setContentPane(wrapper);

        // Draggable (drag from header)
        final Point[] dp = {null};
        header.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e)  { dp[0] = e.getPoint(); }
            @Override public void mouseReleased(MouseEvent e) { dp[0] = null; }
        });
        header.addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (dp[0] != null) {
                    Point l = dialog.getLocation();
                    dialog.setLocation(l.x + e.getX() - dp[0].x, l.y + e.getY() - dp[0].y);
                }
            }
        });

        dialog.setVisible(true);
        return input[0];
    }

    // ── Field builder ─────────────────────────────────────────────────────────

    private static JTextField buildField(String value) {
        JTextField f = new JTextField(value);
        f.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        f.setForeground(TEXT_MAIN);
        f.setBackground(BG_BODY);
        f.setCaretColor(ACCENT);
        f.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(BORDER_IDLE, 1, true),
                BorderFactory.createEmptyBorder(8, 11, 8, 11)));
        f.addFocusListener(new FocusAdapter() {
            @Override public void focusGained(FocusEvent e) {
                f.setBorder(BorderFactory.createCompoundBorder(
                        new LineBorder(BORDER_FOCUS, 2, true),
                        BorderFactory.createEmptyBorder(7, 10, 7, 10)));
            }
            @Override public void focusLost(FocusEvent e) {
                f.setBorder(BorderFactory.createCompoundBorder(
                        new LineBorder(BORDER_IDLE, 1, true),
                        BorderFactory.createEmptyBorder(8, 11, 8, 11)));
            }
        });
        return f;
    }

    private static JPanel boxed(String label, JComponent field) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        JLabel lbl = new JLabel(label);
        lbl.setFont(new Font("Segoe UI", Font.BOLD, 11));
        lbl.setForeground(TEXT_DIM);
        lbl.setBorder(BorderFactory.createEmptyBorder(0, 1, 4, 0));
        lbl.setAlignmentX(Component.LEFT_ALIGNMENT);
        field.setAlignmentX(Component.LEFT_ALIGNMENT);
        field.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        p.add(lbl);
        p.add(field);
        return p;
    }

    // ── Button builders ───────────────────────────────────────────────────────

    /** Filled primary button — solid background, white text. */
    private static JButton buildFilledButton(String text, Color bg) {
        JButton btn = new JButton(text) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                Color c = getModel().isRollover()
                        ? bg.darker() : bg;
                if (getModel().isPressed()) c = bg.darker().darker();
                g2.setColor(c);
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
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
        btn.setBorder(BorderFactory.createEmptyBorder(9, 26, 9, 26));
        btn.addMouseListener(new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent e) { btn.repaint(); }
            @Override public void mouseExited(MouseEvent e)  { btn.repaint(); }
        });
        return btn;
    }

    /** Outlined button — colored border/text, transparent background. */
    private static JButton buildOutlineButton(String text, Color color) {
        JButton btn = new JButton(text) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (getModel().isRollover()) {
                    g2.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 12));
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        btn.setForeground(color);
        btn.setFont(new Font("Segoe UI", Font.BOLD, 13));
        btn.setOpaque(false);
        btn.setContentAreaFilled(false);
        btn.setFocusPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        btn.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(new Color(color.getRed(), color.getGreen(), color.getBlue(), 140), 1, true),
                BorderFactory.createEmptyBorder(9, 20, 9, 20)));
        btn.addMouseListener(new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent e) { btn.repaint(); }
            @Override public void mouseExited(MouseEvent e)  { btn.repaint(); }
        });
        return btn;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static Component vgap(int h) { return Box.createVerticalStrut(h); }

    /** Build a styled JComboBox. */
    private static JComboBox<String> buildCombo(String[] items, int selected) {
        JComboBox<String> cb = new JComboBox<>(items);
        cb.setSelectedIndex(selected);
        cb.setFont(new Font("Segoe UI", Font.BOLD, 13));
        cb.setBackground(BG_BODY);
        cb.setForeground(TEXT_MAIN);
        cb.setBorder(new LineBorder(BORDER_IDLE, 1, true));
        cb.setFocusable(false);
        cb.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(
                    JList<?> list, Object value, int index, boolean sel, boolean focus) {
                super.getListCellRendererComponent(list, value, index, sel, focus);
                setBackground(sel ? ACCENT : BG_BODY);
                setForeground(sel ? Color.WHITE : TEXT_MAIN);
                setFont(new Font("Segoe UI", Font.BOLD, 13));
                setBorder(BorderFactory.createEmptyBorder(5, 10, 5, 10));
                return this;
            }
        });
        return cb;
    }

    /** Label + combo stacked vertically (same pattern as {@link #boxed}). */
    private static JPanel boxedCombo(String label, JComboBox<String> combo) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        JLabel lbl = new JLabel(label);
        lbl.setFont(new Font("Segoe UI", Font.BOLD, 11));
        lbl.setForeground(TEXT_DIM);
        lbl.setBorder(BorderFactory.createEmptyBorder(0, 1, 4, 0));
        lbl.setAlignmentX(Component.LEFT_ALIGNMENT);
        combo.setAlignmentX(Component.LEFT_ALIGNMENT);
        combo.setMaximumSize(new Dimension(Integer.MAX_VALUE, 38));
        p.add(lbl);
        p.add(combo);
        return p;
    }

    /**
     * Replace version token in a path (e.g. v25 → v26).
     * Handles both {@code /v25/} and {@code \v25\} separators.
     */
    private static String applyVersion(String path, String version) {
        if (version == null || version.isBlank() || "v25".equalsIgnoreCase(version)) return path;
        String num = version.replaceAll("[^0-9]", "");
        return path.replaceAll("(?i)v25", "v" + num)
                   .replaceAll("(?<=[/\\\\])25(?=[/\\\\]|$)", num);
    }

    /** Briefly shakes the dialog window to signal a validation error. */
    private static void shake(JDialog d) {
        Point orig = d.getLocation();
        int[] dx = {6, -6, 5, -5, 3, -3, 0};
        Timer t = new Timer(40, null);
        int[] i = {0};
        t.addActionListener(e -> {
            if (i[0] < dx.length) {
                d.setLocation(orig.x + dx[i[0]], orig.y);
                i[0]++;
            } else {
                d.setLocation(orig);
                t.stop();
            }
        });
        t.start();
    }
}
