package org.emrick.project;

import com.formdev.flatlaf.FlatClientProperties;
import com.formdev.flatlaf.FlatLaf;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The steps of starting Wi-Fi programming (network, firewall, show token, verification color) as pages of one
 * window. Each page slides in from the right, dots at the bottom show how many steps are left, the main button
 * is highlighted, Enter picks it and Escape cancels. Colors come from the current FlatLaf theme (light/dark).
 *
 * The caller's code runs between pages as before: each page method returns the answer, and the window stays
 * open on that page until the next page or {@link Wizard#close()}. While it is open the main window is
 * disabled, as with a modal dialog.
 *
 * The pages ask the same questions as the plain option panes they replace (D9).
 */
final class WifiProgrammingDialogs {
    private static final int DIALOG_WIDTH = 500;
    private static final int PAD = 24;
    private static final int TEXT_WIDTH = DIALOG_WIDTH - 2 * PAD;

    private WifiProgrammingDialogs() {
    }

    enum Tone { INFO, WARNING, DANGER }

    enum FirewallChoice { ADD_RULE, START_ANYWAY, CANCEL }

    /** The show token: a new one (fresh) or a saved one. */
    record TokenChoice(boolean fresh, int token) {
    }

    /** A message on its own (outside the programming steps), in the same look. */
    static void message(Window owner, String windowTitle, String heading, String text, Tone tone) {
        Wizard w = new Wizard(owner, windowTitle, 0);
        w.message(heading, text, tone);
        w.close();
    }

    // =================================================================== the window

    static final class Wizard {
        private static final Object CANCEL = new Object();
        private static final Object BACK = new Object();
        private static final int SLIDE_MS = 260;

        private final Window owner;
        private final JDialog dialog;
        private final Slider slider = new Slider();
        private final Dots dots = new Dots();
        private final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));

        private int total;
        private int step = -1;
        private Object answer;
        private boolean answered;
        private SecondaryLoop waiting;
        private boolean closed;

        /** {@code pages}: how many steps to show dots for (more can be added with {@link #addPages}). */
        Wizard(Window owner, String title, int pages) {
            this.owner = owner;
            this.total = pages;
            dialog = new JDialog(owner, title, Dialog.ModalityType.MODELESS);
            dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            dialog.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent e) {
                    answer(CANCEL);
                }
            });

            JPanel footer = new JPanel(new BorderLayout(12, 0));
            footer.setOpaque(false);
            footer.setBorder(new EmptyBorder(14, PAD, 18, PAD));
            JPanel dotsHolder = new JPanel(new GridBagLayout());
            dotsHolder.setOpaque(false);
            dotsHolder.add(dots);
            footer.add(dotsHolder, BorderLayout.WEST);
            buttons.setOpaque(false);
            footer.add(buttons, BorderLayout.EAST);

            JPanel content = new JPanel(new BorderLayout());
            content.add(slider, BorderLayout.CENTER);
            JPanel south = new JPanel(new BorderLayout());
            south.setOpaque(false);
            south.add(new JSeparator(), BorderLayout.NORTH);
            south.add(footer, BorderLayout.CENTER);
            content.add(south, BorderLayout.SOUTH);
            content.registerKeyboardAction(e -> answer(CANCEL), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                    JComponent.WHEN_IN_FOCUSED_WINDOW);
            dialog.setContentPane(content);
            dialog.setResizable(false);
        }

        /** One more step than planned (e.g. the firewall page). */
        void addPages(int n) {
            total += n;
            dots.repaint();
        }

        /** Ends the steps: closes the window and gives the main window back. Safe to call more than once. */
        void close() {
            if (closed) {
                return;
            }
            closed = true;
            answer(CANCEL);
            boolean wasShowing = dialog.isShowing();
            dialog.dispose();
            if (owner != null) {
                owner.setEnabled(true);
                if (wasShowing) {
                    owner.toFront();
                }
            }
        }

        // ---------------------------------------------------------------- pages

        /** Wi-Fi network and server address. {@code validate} returns what is wrong, or null. False if cancelled. */
        boolean network(JTextField ssid, JPasswordField password, JTextField port, JComboBox<Object> address,
                        JCheckBox remember, Supplier<String> validate) {
            password.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
            password.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Leave empty for an open network");
            port.setColumns(6);
            port.setMinimumSize(port.getPreferredSize());
            // the address list grows into the space left; its own preferred width would squeeze the port
            address.setPreferredSize(new Dimension(200, address.getPreferredSize().height));

            Page page = new Page("Connect the units", null, null);
            JPanel body = page.body;
            body.add(field("Wi-Fi network (SSID)", ssid, null, TEXT_WIDTH));
            body.add(Box.createVerticalStrut(10));
            body.add(field("Password", password, "Must match the router exactly. Leave it empty only if the network is open.", TEXT_WIDTH));
            body.add(Box.createVerticalStrut(16));

            JPanel addressRow = new JPanel(new GridBagLayout());
            addressRow.setOpaque(false);
            GridBagConstraints c = new GridBagConstraints();
            c.fill = GridBagConstraints.HORIZONTAL;
            c.anchor = GridBagConstraints.NORTHWEST;
            c.weightx = 1;
            addressRow.add(field("Server address (units download from)", address,
                    "Picked from the network above; choose another if needed.", TEXT_WIDTH - 110), c);
            c.weightx = 0;
            c.insets = new Insets(0, 12, 0, 0);
            addressRow.add(field("Port", port, "Any free port.", 90), c);
            addressRow.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(addressRow);
            body.add(Box.createVerticalStrut(12));
            remember.setOpaque(false);
            remember.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(remember);

            page.button("Cancel", CANCEL, false);
            page.button("Continue", Boolean.TRUE, true);
            page.focus = ssid.getText().isBlank() ? ssid : password;
            boolean first = true;
            while (true) {
                Object r = first ? show(page, true) : waitOn(page);
                first = false;
                if (r != Boolean.TRUE) {
                    return false;
                }
                String problem = validate.get();
                if (problem == null) {
                    return true;
                }
                page.error(problem);
            }
        }

        FirewallChoice firewall(int port) {
            Page page = new Page("Windows Firewall is blocking port " + port,
                    "No firewall rule lets units connect to this PC on port " + port + ", so they could not download their show.",
                    Tone.WARNING);
            page.body.add(wrapped("Add the rule now? Windows asks for administrator permission. Without it, programming "
                    + "still starts, but units may not be able to download.", false, TEXT_WIDTH));
            page.button("Cancel", FirewallChoice.CANCEL, false);
            page.button("Start without it", FirewallChoice.START_ANYWAY, false);
            page.button("Add rule", FirewallChoice.ADD_RULE, true);
            Object r = show(page, true);
            return r instanceof FirewallChoice choice ? choice : FirewallChoice.CANCEL;
        }

        /**
         * Show token: blank for a new one (made by {@code newToken}, once), or a saved one; then a page to check
         * it, with Back to change it. Null if cancelled.
         */
        TokenChoice token(IntSupplier newToken) {
            JTextField tokenField = new JTextField();
            tokenField.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Leave blank for a new token");
            Page entry = new Page("Show token", null, null);
            entry.body.add(field("Token", tokenField, "Enter a saved token to finish a show. Not for more than 200 units.", TEXT_WIDTH));
            entry.button("Cancel", CANCEL, false);
            entry.button("Continue", Boolean.TRUE, true);
            entry.focus = tokenField;

            int fresh = -1;   // made once, so going Back and on again shows the same new token
            Object r = show(entry, true);
            while (true) {
                if (r != Boolean.TRUE) {
                    return null;
                }
                String t = tokenField.getText().trim();
                TokenChoice choice;
                if (t.isEmpty()) {
                    if (fresh < 0) {
                        fresh = newToken.getAsInt();
                    }
                    choice = new TokenChoice(true, fresh);
                } else {
                    try {
                        int value = Integer.parseInt(t);
                        if (value < 0) {
                            throw new NumberFormatException();
                        }
                        choice = new TokenChoice(false, value);
                    } catch (NumberFormatException ex) {
                        entry.error("\"" + t + "\" is not a token. Tokens are whole numbers.");
                        r = waitOn(entry);
                        continue;
                    }
                }
                entry.error(null);

                Page confirm = choice.fresh()
                        ? new Page("New show token", "Save it to finish any missed boards later.", null)
                        : new Page("Use this token?", null, null);
                confirm.body.add(tokenCard(choice.token(), choice.fresh()));
                confirm.button("Back", BACK, false);
                confirm.button("Continue", Boolean.TRUE, true);
                Object c = show(confirm, true);
                if (c == Boolean.TRUE) {
                    return choice;
                }
                if (c != BACK) {
                    return null;
                }
                r = show(entry, false);
            }
        }

        static final Color[] PRESETS = {
                Color.WHITE, new Color(255, 0, 0), new Color(255, 128, 0), new Color(255, 255, 0), new Color(0, 255, 0),
                new Color(0, 255, 255), new Color(0, 0, 255), new Color(128, 0, 255), new Color(255, 0, 255)
        };
        static final String[] PRESET_NAMES = {
                "White", "Red", "Orange", "Yellow", "Green", "Cyan", "Blue", "Purple", "Magenta"
        };

        /** Verification color for a new token. Null if cancelled. */
        Color verificationColor(Color initial) {
            Color[] chosen = {initial == null ? Color.WHITE : initial};
            JLabel name = new JLabel();
            JComponent preview = new JComponent() {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = smooth(g);
                    g2.setColor(chosen[0]);
                    g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                    g2.setColor(cardBorder());
                    g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                    g2.dispose();
                }
            };
            preview.setPreferredSize(new Dimension(56, 40));

            List<Swatch> swatches = new ArrayList<>();
            ButtonGroup group = new ButtonGroup();
            JPanel grid = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            grid.setOpaque(false);
            Runnable refresh = () -> {
                name.setText(describe(chosen[0]));
                preview.repaint();
            };
            for (int i = 0; i < PRESETS.length; i++) {
                Swatch s = new Swatch(PRESETS[i], PRESET_NAMES[i]);
                s.addActionListener(e -> {
                    chosen[0] = s.color;
                    refresh.run();
                });
                group.add(s);
                swatches.add(s);
                grid.add(s);
                if (PRESETS[i].equals(chosen[0])) {
                    s.setSelected(true);
                }
            }
            JButton custom = new JButton("Custom...");
            custom.addActionListener(e -> {
                Color c = JColorChooser.showDialog(dialog, "Custom verification color", chosen[0]);
                if (c != null) {
                    chosen[0] = c;
                    group.clearSelection();
                    for (Swatch s : swatches) {
                        if (s.color.equals(c)) {
                            s.setSelected(true);
                        }
                    }
                    refresh.run();
                }
            });
            refresh.run();

            JPanel previewRow = new JPanel(new BorderLayout(12, 0));
            previewRow.setOpaque(false);
            previewRow.add(preview, BorderLayout.WEST);
            previewRow.add(name, BorderLayout.CENTER);
            JPanel customHolder = new JPanel(new GridBagLayout());
            customHolder.setOpaque(false);
            customHolder.add(custom);
            previewRow.add(customHolder, BorderLayout.EAST);

            Page page = new Page("Verification color", null, null);
            grid.setAlignmentX(Component.LEFT_ALIGNMENT);
            previewRow.setAlignmentX(Component.LEFT_ALIGNMENT);
            grid.setMaximumSize(new Dimension(TEXT_WIDTH, Integer.MAX_VALUE));
            page.body.add(grid);
            page.body.add(Box.createVerticalStrut(16));
            page.body.add(previewRow);
            page.button("Cancel", CANCEL, false);
            page.button("Use this color", Boolean.TRUE, true);
            Object r = show(page, true);
            return r == Boolean.TRUE ? chosen[0] : null;
        }

        /** A page with Cancel and {@code okText}. False if cancelled. (OD2: which firmware will be sent.) */
        boolean confirm(String heading, String text, Tone tone, String okText) {
            Page page = new Page(heading, text, tone);
            page.button("Cancel", CANCEL, false);
            page.button(okText, Boolean.TRUE, true);
            return show(page, true) == Boolean.TRUE;
        }

        /** A message with an OK button. The caller decides what happens next (carry on, or close). */
        void message(String heading, String text, Tone tone) {
            Page page = new Page(heading, text, tone);
            page.button("OK", Boolean.TRUE, true);
            show(page, true);
        }

        // ---------------------------------------------------------------- showing a page and waiting

        /** Slides {@code page} in (from the right going forward, from the left going back) and waits for a button. */
        private Object show(Page page, boolean forward) {
            if (closed) {
                return CANCEL;
            }
            step = forward ? step + 1 : Math.max(0, step - 1);
            total = Math.max(total, step + 1);
            dots.moveTo(step);

            buttons.removeAll();
            for (JButton b : page.buttons) {
                buttons.add(b);
            }
            dialog.getRootPane().setDefaultButton(page.defaultButton);   // FlatLaf draws it in the accent color
            buttons.revalidate();
            buttons.repaint();

            if (!dialog.isShowing()) {
                slider.show(page, true);
                dialog.pack();
                dialog.setLocationRelativeTo(owner);
                if (owner != null) {
                    owner.setEnabled(false);   // like a modal dialog, but the caller's code can run between pages
                }
                dialog.setVisible(true);
            } else {
                if (slider.grow(page)) {
                    dialog.pack();
                }
                slider.show(page, forward);
            }
            return waitOn(page);
        }

        /** Waits for a button on the page already showing (e.g. after showing an error on it). */
        private Object waitOn(Page page) {
            if (closed) {
                return CANCEL;
            }
            if (page.focus != null) {
                SwingUtilities.invokeLater(() -> page.focus.requestFocusInWindow());
            }
            answered = false;
            answer = null;
            waiting = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
            waiting.enter();   // the window keeps working until a button is pressed
            waiting = null;
            return answer;
        }

        private void answer(Object value) {
            if (answered) {
                return;
            }
            answer = value;
            answered = true;
            if (waiting != null) {
                waiting.exit();
            }
        }

        // ---------------------------------------------------------------- page

        private final class Page extends JPanel {
            final JPanel body = column();
            final List<JButton> buttons = new ArrayList<>();
            final JLabel errorLabel = new JLabel();
            JButton defaultButton;
            Component focus;

            Page(String heading, String description, Tone tone) {
                super(new BorderLayout(0, 16));
                setOpaque(false);
                setBorder(new EmptyBorder(20, PAD, 10, PAD));

                JPanel header = column();
                if (tone != null) {
                    JLabel eyebrow = new JLabel("Wi-Fi programming") {
                        @Override
                        public Color getForeground() {
                            return toneColor(tone);
                        }
                    };
                    eyebrow.setFont(baseFont().deriveFont(Font.BOLD, baseFont().getSize2D() - 1f));
                    header.add(eyebrow);
                    header.add(Box.createVerticalStrut(4));
                }
                JLabel title = new JLabel(heading);
                title.setFont(baseFont().deriveFont(Font.BOLD, baseFont().getSize2D() + 5f));
                title.setAlignmentX(Component.LEFT_ALIGNMENT);
                header.add(title);
                if (description != null && !description.isBlank()) {
                    header.add(Box.createVerticalStrut(6));
                    header.add(wrapped(description, true, TEXT_WIDTH));
                }
                add(header, BorderLayout.NORTH);
                body.setAlignmentY(Component.TOP_ALIGNMENT);
                JPanel bodyHolder = new JPanel(new BorderLayout());   // keeps the body at the top of a taller page
                bodyHolder.setOpaque(false);
                bodyHolder.add(body, BorderLayout.NORTH);
                add(bodyHolder, BorderLayout.CENTER);
                errorLabel.setForeground(toneColor(Tone.DANGER));
                errorLabel.setVisible(false);
                bodyHolder.add(errorLabel, BorderLayout.CENTER);
                errorLabel.setVerticalAlignment(SwingConstants.TOP);
                errorLabel.setBorder(new EmptyBorder(10, 0, 0, 0));
            }

            void button(String text, Object value, boolean primary) {
                JButton b = new JButton(text);
                b.addActionListener(e -> answer(value));
                if (primary) {
                    defaultButton = b;
                }
                buttons.add(b);
            }

            void error(String text) {
                if (text == null) {
                    errorLabel.setVisible(false);
                    return;
                }
                errorLabel.setText("<html><body style='width:" + TEXT_WIDTH + "px'>"
                        + text.replace("&", "&amp;").replace("<", "&lt;") + "</body></html>");
                errorLabel.setVisible(true);
                if (slider.grow(this)) {
                    dialog.pack();
                }
                revalidate();
                repaint();
            }
        }

        // ---------------------------------------------------------------- slide animation

        /** Holds the current page; a new one slides in from the right (or from the left, going back). */
        private final class Slider extends JPanel {
            private JComponent current;
            private int height;
            private BufferedImage from;
            private BufferedImage to;
            private float t;
            private int direction;
            private Timer timer;

            Slider() {
                super(null);
                setOpaque(true);
            }

            /** Makes room for {@code page}; true if the window has to grow. Never shrinks, so pages don't jump. */
            boolean grow(JComponent page) {
                int h = page.getPreferredSize().height;
                if (h > height) {
                    height = h;
                    return true;
                }
                return false;
            }

            @Override
            public Dimension getPreferredSize() {
                return new Dimension(DIALOG_WIDTH, height);
            }

            @Override
            public void doLayout() {
                if (current != null) {
                    current.setBounds(0, 0, getWidth(), getHeight());
                }
            }

            void show(JComponent next, boolean forward) {
                grow(next);
                finish();
                if (current == next) {
                    return;
                }
                if (current == null || !isShowing()) {
                    removeAll();
                    add(next);
                    current = next;
                    revalidate();
                    repaint();
                    return;
                }
                int w = getWidth();
                int h = getHeight();
                from = snapshot(current, w, h);
                remove(current);
                add(next);
                next.setBounds(0, 0, w, h);
                next.validate();
                to = snapshot(next, w, h);
                next.setVisible(false);
                current = next;
                direction = forward ? 1 : -1;
                t = 0;
                long start = System.nanoTime();
                timer = new Timer(10, e -> {
                    float x = Math.min(1f, (System.nanoTime() - start) / 1e6f / SLIDE_MS);
                    t = 1 - (1 - x) * (1 - x) * (1 - x);   // ease out
                    repaint();
                    if (x >= 1f) {
                        finish();
                    }
                });
                timer.start();
            }

            private void finish() {
                if (timer != null) {
                    timer.stop();
                    timer = null;
                }
                from = null;
                to = null;
                if (current != null && !current.isVisible()) {
                    current.setVisible(true);
                }
                repaint();
            }

            private BufferedImage snapshot(JComponent c, int w, int h) {
                AffineTransform tx = getGraphicsConfiguration() != null
                        ? getGraphicsConfiguration().getDefaultTransform() : new AffineTransform();
                double sx = tx.getScaleX();
                double sy = tx.getScaleY();
                BufferedImage img = new BufferedImage(Math.max(1, (int) Math.ceil(w * sx)),
                        Math.max(1, (int) Math.ceil(h * sy)), BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = img.createGraphics();
                g.scale(sx, sy);
                g.setColor(getBackground());
                g.fillRect(0, 0, w, h);
                c.paint(g);
                g.dispose();
                return img;
            }

            @Override
            protected void paintChildren(Graphics g) {
                if (from == null || to == null) {
                    super.paintChildren(g);
                    return;
                }
                int w = getWidth();
                int h = getHeight();
                int offset = Math.round(t * w) * direction;
                g.drawImage(from, -offset, 0, w, h, null);
                g.drawImage(to, direction * w - offset, 0, w, h, null);
            }
        }

        /** Page dots; the current one is a wider pill in the accent color that slides between positions. */
        private final class Dots extends JComponent {
            private static final int D = 7;
            private static final int GAP = 7;
            private static final int ACTIVE = 20;
            private float pos;
            private Timer timer;

            Dots() {
                setPreferredSize(new Dimension(160, 12));
            }

            void moveTo(int index) {
                if (timer != null) {
                    timer.stop();
                }
                if (!isShowing()) {
                    pos = index;
                    repaint();
                    return;
                }
                float startPos = pos;
                long start = System.nanoTime();
                timer = new Timer(10, e -> {
                    float x = Math.min(1f, (System.nanoTime() - start) / 1e6f / SLIDE_MS);
                    float ease = 1 - (1 - x) * (1 - x) * (1 - x);
                    pos = startPos + (index - startPos) * ease;
                    repaint();
                    if (x >= 1f) {
                        ((Timer) e.getSource()).stop();
                    }
                });
                timer.start();
            }

            @Override
            protected void paintComponent(Graphics g) {
                if (total <= 1) {
                    return;
                }
                Graphics2D g2 = smooth(g);
                int y = (getHeight() - D) / 2;
                float x = 0;
                for (int i = 0; i < total; i++) {
                    // how "current" this dot is, 0..1, so the pill grows and shrinks as it moves
                    float on = Math.max(0f, 1f - Math.abs(pos - i));
                    float w = D + (ACTIVE - D) * on;
                    Color base = i < pos ? alpha(accent(), 150) : alpha(fg(), dark() ? 60 : 45);
                    g2.setColor(blendAlpha(base, accent(), on));
                    g2.fill(new RoundRectangle2D.Float(x, y, w, D, D, D));
                    x += w + GAP;
                }
                g2.dispose();
            }
        }

        /** The token in a card: selectable (mouse, Ctrl+C, right-click Copy) with a Copy button. */
        private JComponent tokenCard(int token, boolean fresh) {
            JTextField value = new JTextField(String.valueOf(token));
            value.setEditable(false);
            value.setBorder(BorderFactory.createEmptyBorder());
            value.setOpaque(false);
            value.setFont(new Font(Font.MONOSPACED, Font.BOLD, Math.round(baseFont().getSize2D() + 12)));
            value.setCursor(Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR));
            JPopupMenu menu = new JPopupMenu();
            JMenuItem copyItem = new JMenuItem("Copy");
            copyItem.addActionListener(e -> {
                if (value.getSelectedText() == null || value.getSelectedText().isEmpty()) {
                    value.selectAll();
                }
                value.copy();
            });
            JMenuItem selectAll = new JMenuItem("Select all");
            selectAll.addActionListener(e -> value.selectAll());
            menu.add(copyItem);
            menu.add(selectAll);
            value.setComponentPopupMenu(menu);
            JPanel row = new JPanel(new BorderLayout(12, 0)) {
                @Override
                protected void paintComponent(Graphics g) {
                    Graphics2D g2 = smooth(g);
                    g2.setColor(cardBackground());
                    g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                    g2.setColor(cardBorder());
                    g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                    g2.dispose();
                }
            };
            row.setOpaque(false);
            row.setBorder(new EmptyBorder(12, 16, 12, 12));
            row.add(value, BorderLayout.CENTER);
            JButton copy = new JButton("Copy");
            copy.addActionListener(e -> {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(String.valueOf(token)), null);
                copy.setText("Copied");
            });
            JPanel copyHolder = new JPanel(new GridBagLayout());
            copyHolder.setOpaque(false);
            copyHolder.add(copy);
            row.add(copyHolder, BorderLayout.EAST);
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
            return row;
        }
    }

    // =================================================================== shared pieces

    private static String describe(Color c) {
        String name = "Custom";
        for (int i = 0; i < Wizard.PRESETS.length; i++) {
            if (Wizard.PRESETS[i].equals(c)) {
                name = Wizard.PRESET_NAMES[i];
            }
        }
        return "<html><b>" + name + "</b><br><span style='color:gray'>RGB " + c.getRed() + ", " + c.getGreen() + ", "
                + c.getBlue() + "</span></html>";
    }

    /** Round color button; a ring shows the selected one. */
    private static final class Swatch extends JToggleButton {
        final Color color;

        Swatch(Color color, String name) {
            this.color = color;
            setToolTipText(name);
            getAccessibleContext().setAccessibleName(name);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            int size = Math.round(baseFont().getSize2D() * 2.4f);
            setPreferredSize(new Dimension(size, size));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            int s = Math.min(getWidth(), getHeight());
            int ring = 3;
            if (isSelected() || getModel().isRollover() || isFocusOwner()) {
                g2.setColor(isSelected() ? accent() : alpha(fg(), 70));
                g2.setStroke(new BasicStroke(2f));
                g2.drawOval(1, 1, s - 3, s - 3);
            }
            g2.setColor(color);
            g2.fillOval(ring + 2, ring + 2, s - 2 * ring - 4, s - 2 * ring - 4);
            g2.setColor(cardBorder());
            g2.setStroke(new BasicStroke(1f));
            g2.drawOval(ring + 2, ring + 2, s - 2 * ring - 5, s - 2 * ring - 5);
            g2.dispose();
        }
    }

    private static JPanel column() {
        JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        return p;
    }

    /** A label above a field, with an optional hint underneath that wraps to {@code width}. */
    private static JPanel field(String label, JComponent input, String hint, int width) {
        JPanel p = column();
        JLabel l = new JLabel(label) {
            @Override
            public Color getForeground() {
                return mutedColor();
            }
        };
        l.setLabelFor(input);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        input.setAlignmentX(Component.LEFT_ALIGNMENT);
        input.setMaximumSize(new Dimension(Integer.MAX_VALUE, input.getPreferredSize().height));
        p.add(l);
        p.add(Box.createVerticalStrut(4));
        p.add(input);
        if (hint != null) {
            p.add(Box.createVerticalStrut(3));
            JTextArea h = wrapped(hint, true, width);
            h.setFont(baseFont().deriveFont(baseFont().getSize2D() - 1f));
            h.setSize(width, Short.MAX_VALUE);
            p.add(h);
        }
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        return p;
    }

    /** Text that wraps to {@code width}: the width it will really get, or its height comes out wrong. */
    private static JTextArea wrapped(String text, boolean muted, int width) {
        JTextArea a = new JTextArea(text) {
            @Override
            public Color getForeground() {
                return muted ? mutedColor() : fg();
            }
        };
        a.setEditable(false);
        a.setFocusable(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        a.setOpaque(false);
        a.setBorder(BorderFactory.createEmptyBorder());
        a.setFont(baseFont());
        a.setColumns(1);
        a.setSize(width, Short.MAX_VALUE);   // lets it work out its wrapped height
        a.setAlignmentX(Component.LEFT_ALIGNMENT);
        return a;
    }

    // =================================================================== theme

    private static boolean dark() {
        return FlatLaf.isLafDark();
    }

    private static Font baseFont() {
        Font f = UIManager.getFont("Label.font");
        return f != null ? f : new JLabel().getFont();
    }

    private static Color fg() {
        return UIManager.getColor("Label.foreground");
    }

    private static Color mutedColor() {
        Color c = UIManager.getColor("Label.disabledForeground");
        return c != null ? c : Color.GRAY;
    }

    private static Color accent() {
        Color c = UIManager.getColor("Component.accentColor");
        return c != null ? c : new Color(0xd6b400);
    }

    private static Color cardBackground() {
        Color bg = UIManager.getColor("Panel.background");
        return dark() ? blend(bg, Color.WHITE, 0.05f) : Color.WHITE;
    }

    private static Color cardBorder() {
        Color bg = UIManager.getColor("Panel.background");
        return dark() ? blend(bg, Color.WHITE, 0.12f) : blend(bg, Color.BLACK, 0.10f);
    }

    private static Color toneColor(Tone t) {
        boolean d = dark();
        return switch (t) {
            case INFO -> d ? new Color(0x6aa8ff) : new Color(0x1f63c6);
            case WARNING -> d ? new Color(0xf0b43c) : new Color(0xb36b00);
            case DANGER -> d ? new Color(0xff6b6b) : new Color(0xc62828);
        };
    }

    private static Color blend(Color a, Color b, float amount) {
        return new Color(
                Math.round(a.getRed() + (b.getRed() - a.getRed()) * amount),
                Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * amount),
                Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * amount));
    }

    /** Blend including alpha. */
    private static Color blendAlpha(Color a, Color b, float amount) {
        return new Color(
                Math.round(a.getRed() + (b.getRed() - a.getRed()) * amount),
                Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * amount),
                Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * amount),
                Math.round(a.getAlpha() + (b.getAlpha() - a.getAlpha()) * amount));
    }

    private static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), a);
    }

    private static Graphics2D smooth(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        return g2;
    }
}
