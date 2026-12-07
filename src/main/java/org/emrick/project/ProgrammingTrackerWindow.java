package org.emrick.project;

import com.formdev.flatlaf.FlatClientProperties;
import com.formdev.flatlaf.FlatLaf;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The window shown while units download their shows over Wi-Fi: a summary of where every board is,
 * and a grid of boards (by label, with the board ID underneath) that reflows with the window size.
 *
 * Every public method may be called from any thread (the programming server calls in from its own
 * threads); the work is done on the Swing thread. Colors come from the current FlatLaf theme at paint
 * time, so the window follows light and dark mode like the rest of Designer.
 */
public class ProgrammingTrackerWindow extends JFrame {

    /** Where one board is in this programming session. */
    enum State {
        WAITING("Not yet", "Waiting for this board to ask for its show"),
        DOWNLOADING("Downloading", "Show sent; waiting for the board to confirm it saved it"),
        INCOMPLETE("Incomplete", "Download was cut off; the board retries on the next broadcast"),
        CONFIRMED("Programmed", "The board saved this show and confirmed it"),
        PREVIOUS("Already had it", "Programmed with this show in an earlier session");

        final String title;
        final String meaning;

        State(String title, String meaning) {
            this.title = title;
            this.meaning = meaning;
        }

        boolean done() {
            return this == CONFIRMED || this == PREVIOUS;
        }
    }

    /**
     * OD3: the words the window uses. Programming (the default, unchanged) or a firmware update over Wi-Fi.
     * The states and their colors are the same: blue = done this session, green = already had it.
     */
    static final class Wording {
        final String windowTitle;
        final String running;       // status pill while running
        final String doneWord;      // "programmed": "12 of 40 boards programmed"
        final String stopText;
        final String[] titles;      // by State.ordinal()
        final String[] meanings;

        private Wording(String windowTitle, String running, String doneWord, String stopText, String[] titles, String[] meanings) {
            this.windowTitle = windowTitle;
            this.running = running;
            this.doneWord = doneWord;
            this.stopText = stopText;
            this.titles = titles;
            this.meanings = meanings;
        }

        String title(State s) {
            return titles[s.ordinal()];
        }

        String meaning(State s) {
            return meanings[s.ordinal()];
        }

        static final Wording PROGRAMMING;
        static {
            String[] t = new String[State.values().length];
            String[] m = new String[State.values().length];
            for (State s : State.values()) {
                t[s.ordinal()] = s.title;
                m[s.ordinal()] = s.meaning;
            }
            PROGRAMMING = new Wording("Wi-Fi Programming", "Programming", "programmed", "Stop programming", t, m);
        }

        static final Wording FIRMWARE = new Wording("Firmware Update", "Updating", "up to date", "Stop update",
                new String[] {"Not yet", "Updating", "Failed", "Updated", "Already up to date"},
                new String[] {
                        "Hasn't asked for the firmware yet",
                        "Firmware sent; waiting for the board to restart on it and confirm",
                        "The last try failed (see below); the board tries again on the next broadcast, up to 3 times",
                        "Restarted on the new firmware and confirmed it",
                        "Already runs this firmware"});

        /** Board IDs from the units' labels: blue = got a new ID this session, green = already had the right one. */
        static final Wording BOARD_IDS = new Wording("Board ID Assignment", "Assigning", "assigned", "Stop",
                new String[] {"Not yet", "Asked", "Problem", "ID changed", "Already right"},
                new String[] {
                        "No unit with this label has asked yet",
                        "Sent the ID; waiting for the unit to confirm it saved it",
                        "This unit was left as it is (see below)",
                        "Saved the new ID and position, and confirmed it",
                        "Already had this ID and position"});
    }

    private static final class Board {
        final int id;
        String label;
        State state;
        long since;
        String note;   // OD3: extra detail for the tooltip (why a firmware update failed, ...)
        String idText;   // the line under the label; null: "ID <id>"

        Board(int id, String label, State state, long since) {
            this.id = id;
            this.label = label;
            this.state = state;
            this.since = since;
        }
    }

    // By code, so the text is right whatever encoding the source is compiled with
    private static final String DOT = "  " + (char) 0xB7 + "  ";
    private static final String ELLIPSIS = String.valueOf((char) 0x2026);

    private final List<Board> boards = new ArrayList<>();
    private final Map<Integer, Board> byId = new HashMap<>();
    private final long startedAt = System.currentTimeMillis();

    private long lastBroadcastAt;
    private boolean finished;
    private boolean addressOk = true;
    private String addressText = "";

    private final JLabel statusPill = new Pill();
    private final JLabel subtitle = new MutedLabel();
    private final JLabel timing = new MutedLabel();
    private final JLabel warning = new JLabel();
    private final JLabel bigCount = new JLabel();
    private final JLabel percent = new MutedLabel();
    private final SegmentBar bar = new SegmentBar();
    private final Map<State, StatChip> chips = new HashMap<>();
    private final StatChip allChip;
    private final JTextField search = QuietBackspace.install(new JTextField(16));   // no error sound on an empty box
    private final JLabel showing = new MutedLabel();
    private final JPanel warningHolder;
    private final TileGrid grid = new TileGrid();
    private final JButton stopButton = new JButton();
    private final Wording wording;
    private String version = "";   // OD3: firmware being sent, shown in the header
    private final JButton logButton = new JButton("Open log");   // D10
    private java.io.File logFile;
    private final Timer clock;

    private State filter;   // null: every board

    public ProgrammingTrackerWindow(Component owner, String ssid, List<LEDStrip> strips, Set<Integer> previouslyProgrammed,
                                    Runnable stopAction) {
        this(owner, ssid, strips, previouslyProgrammed, stopAction, Wording.PROGRAMMING);
    }

    /** OD3: the same window for a firmware update: boards already on {@code version} start green. */
    public static ProgrammingTrackerWindow forFirmwareUpdate(Component owner, String ssid, List<LEDStrip> strips,
                                                             Set<Integer> alreadyCurrent, String version, Runnable stopAction) {
        ProgrammingTrackerWindow w = new ProgrammingTrackerWindow(owner, ssid, strips, alreadyCurrent, stopAction, Wording.FIRMWARE);
        w.version = version == null ? "" : version;
        w.refreshAll();
        return w;
    }

    /** The same window for board ID assignment: one tile per board in the show, under the ID it gets. */
    public static ProgrammingTrackerWindow forBoardIds(Component owner, String ssid, List<LEDStrip> strips, Runnable stopAction) {
        return new ProgrammingTrackerWindow(owner, ssid, strips, java.util.Collections.emptySet(), stopAction, Wording.BOARD_IDS);
    }

    private ProgrammingTrackerWindow(Component owner, String ssid, List<LEDStrip> strips, Set<Integer> previouslyProgrammed,
                                     Runnable stopAction, Wording wording) {
        super(wording.windowTitle);
        this.wording = wording;
        stopButton.setText(wording.stopText);
        setIconImage(Icons.loadToolkitImage("/images/icon.png"));
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);

        long now = System.currentTimeMillis();
        for (LEDStrip s : strips) {
            String label = s.getLabel() == null || s.getLabel().isBlank() ? "#" + s.getId() : s.getLabel();
            Board b = new Board(s.getId(), label, previouslyProgrammed.contains(s.getId()) ? State.PREVIOUS : State.WAITING, now);
            boards.add(b);
            byId.put(b.id, b);
        }

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBorder(new EmptyBorder(16, 18, 14, 18));

        // ---- header: title and status, network, timing
        JLabel title = new JLabel(wording.windowTitle);
        title.setFont(baseFont().deriveFont(Font.BOLD, baseFont().getSize2D() + 6f));
        JPanel titleRow = new JPanel(new BorderLayout(12, 0));
        titleRow.setOpaque(false);
        titleRow.add(title, BorderLayout.WEST);
        JPanel pillHolder = new JPanel(new GridBagLayout());
        pillHolder.setOpaque(false);
        pillHolder.add(statusPill);
        titleRow.add(pillHolder, BorderLayout.EAST);

        JPanel infoRow = new JPanel(new BorderLayout(12, 0));
        infoRow.setOpaque(false);
        infoRow.add(subtitle, BorderLayout.WEST);
        infoRow.add(timing, BorderLayout.EAST);
        this.ssid = ssid == null ? "" : ssid;

        warning.setOpaque(false);
        warning.setBorder(new EmptyBorder(8, 12, 8, 12));
        warningHolder = new JPanel(new BorderLayout()) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = smooth(g);
                Color c = tone(State.INCOMPLETE);
                g2.setColor(alpha(c, dark() ? 50 : 30));
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                g2.setColor(c);
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                g2.dispose();
            }
        };
        warningHolder.setOpaque(false);
        warningHolder.add(warning);
        warningHolder.setVisible(false);

        // ---- summary card: count, bar, one chip per state (click to filter)
        bigCount.setFont(baseFont().deriveFont(Font.BOLD, baseFont().getSize2D() + 10f));
        percent.setFont(baseFont().deriveFont(Font.BOLD, baseFont().getSize2D() + 2f));
        JPanel countRow = new JPanel(new BorderLayout(12, 0));
        countRow.setOpaque(false);
        countRow.add(bigCount, BorderLayout.WEST);
        JPanel percentHolder = new JPanel(new GridBagLayout());
        percentHolder.setOpaque(false);
        percentHolder.add(percent);
        countRow.add(percentHolder, BorderLayout.EAST);

        JPanel chipRow = new JPanel(new GridLayout(1, 0, 8, 0));
        chipRow.setOpaque(false);
        ButtonGroup group = new ButtonGroup();
        allChip = new StatChip(null);
        group.add(allChip);
        chipRow.add(allChip);
        for (State s : new State[] {State.CONFIRMED, State.PREVIOUS, State.DOWNLOADING, State.INCOMPLETE, State.WAITING}) {
            StatChip chip = new StatChip(s);
            chips.put(s, chip);
            group.add(chip);
            chipRow.add(chip);
        }
        allChip.setSelected(true);

        Card summary = new Card();
        summary.setLayout(new BoxLayout(summary, BoxLayout.Y_AXIS));
        for (JComponent c : new JComponent[] {countRow, bar, chipRow}) {
            c.setAlignmentX(LEFT_ALIGNMENT);
        }
        summary.add(countRow);
        summary.add(Box.createVerticalStrut(10));
        summary.add(bar);
        summary.add(Box.createVerticalStrut(12));
        summary.add(chipRow);

        JPanel header = new JPanel();
        header.setOpaque(false);
        header.setLayout(new BoxLayout(header, BoxLayout.Y_AXIS));
        for (JComponent c : new JComponent[] {titleRow, infoRow, warningHolder, summary}) {
            c.setAlignmentX(LEFT_ALIGNMENT);
            header.add(c);
            header.add(Box.createVerticalStrut(c == titleRow ? 4 : 12));
        }

        // ---- board grid with a search box
        search.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Find a label or board ID");
        search.putClientProperty(FlatClientProperties.TEXT_FIELD_SHOW_CLEAR_BUTTON, true);
        search.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { grid.refilter(); }
            public void removeUpdate(DocumentEvent e) { grid.refilter(); }
            public void changedUpdate(DocumentEvent e) { grid.refilter(); }
        });
        JPanel gridBar = new JPanel(new BorderLayout(12, 0));
        gridBar.setOpaque(false);
        gridBar.add(search, BorderLayout.WEST);
        gridBar.add(showing, BorderLayout.EAST);

        JScrollPane scroll = new JScrollPane(grid);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);

        Card gridCard = new Card();
        gridCard.setLayout(new BorderLayout(0, 10));
        gridCard.add(gridBar, BorderLayout.NORTH);
        gridCard.add(scroll, BorderLayout.CENTER);

        // ---- footer
        JLabel hint = new MutedLabel("Hover a board for details. Click a count above to show only those boards.");
        stopButton.addActionListener(e -> {
            if (finished) {
                dispose();
            } else if (confirmStop()) {
                stopAction.run();
            }
        });
        JPanel footer = new JPanel(new BorderLayout(12, 0));
        footer.setOpaque(false);
        footer.add(hint, BorderLayout.WEST);
        logButton.setVisible(false);
        logButton.setToolTipText("This session's programming log, to send when a board won't program");
        logButton.addActionListener(e -> openLog());
        JPanel footerButtons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        footerButtons.setOpaque(false);
        footerButtons.add(logButton);
        footerButtons.add(stopButton);
        footer.add(footerButtons, BorderLayout.EAST);

        root.add(header, BorderLayout.NORTH);
        root.add(gridCard, BorderLayout.CENTER);
        root.add(footer, BorderLayout.SOUTH);
        setContentPane(root);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                if (finished) {
                    dispose();
                } else if (confirmStop()) {
                    stopAction.run();
                }
            }
        });

        clock = new Timer(1000, e -> updateTiming());
        clock.start();

        refreshAll();
        Rectangle screen = (owner != null ? owner.getGraphicsConfiguration() : getGraphicsConfiguration()).getBounds();
        setSize(Math.min(1100, screen.width * 9 / 10), Math.min(760, screen.height * 9 / 10));
        setMinimumSize(new Dimension(760, 520));
        setLocationRelativeTo(owner);
    }

    private final String ssid;

    // ------------------------------------------------------------------ updates (any thread)

    /** Where units download from, and whether that address still belongs to this PC (D2). */
    public void setServerAddress(String address, int port, boolean active) {
        onEdt(() -> {
            addressOk = active;
            addressText = address + ":" + port;
            refreshHeader();
        });
    }

    /** D10: shows an "Open log" button for this session's programming log. */
    public void setLogFile(java.io.File file) {
        onEdt(() -> {
            logFile = file;
            logButton.setVisible(file != null);
        });
    }

    private void openLog() {
        try {
            Desktop.getDesktop().open(logFile);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "The log is at: " + logFile.getAbsolutePath(), "Programming log",
                    JOptionPane.INFORMATION_MESSAGE);
        }
    }

    /** The transmitter just broadcast the programming command (first time or a resend). */
    public void broadcastSent() {
        onEdt(() -> {
            lastBroadcastAt = System.currentTimeMillis();
            updateTiming();
        });
    }

    public void markDownloading(int id) {
        set(id, State.DOWNLOADING);
    }

    public void markIncomplete(int id) {
        set(id, State.INCOMPLETE);
    }

    public void markConfirmed(int id) {
        set(id, State.CONFIRMED);
    }

    /** OD3: a board already had it (green), e.g. a unit that reports it already runs the firmware. */
    public void markPrevious(int id) {
        set(id, State.PREVIOUS);
    }

    /** OD3: a line of detail in the board's tooltip ("try 2 of 3 failed: cut-off"); null clears it. */
    public void setNote(int id, String note) {
        onEdt(() -> {
            Board b = byId.get(id);
            if (b != null) {
                b.note = note;
                grid.repaint();
            }
        });
    }

    /** Replaces the "ID n" line under a board's label (e.g. "Not in show"); null puts it back. */
    public void setIdText(int id, String text) {
        onEdt(() -> {
            Board b = byId.get(id);
            if (b != null) {
                b.idText = text;
                grid.repaint();
            }
        });
    }

    /** A tile first named "#52" gets the label the unit reported ("C11L"). */
    public void renameBoard(int id, String label) {
        onEdt(() -> {
            Board b = byId.get(id);
            if (b != null && label != null && !label.isBlank()) {
                b.label = label;
                grid.tileSize = null;   // a longer label may need wider tiles
                refreshAll();
            }
        });
    }

    /** OD3: a unit that isn't in the open show (or no show is open) asked: give it a tile. */
    public void addBoard(int id, String label) {
        onEdt(() -> {
            if (byId.containsKey(id)) {
                return;
            }
            Board b = new Board(id, label == null || label.isBlank() ? "#" + id : label, State.WAITING, System.currentTimeMillis());
            boards.add(b);
            byId.put(id, b);
            grid.tileSize = null;   // a longer label may need wider tiles
            refreshAll();
        });
    }

    /** OD3: every board is up to date (or already had it). */
    public boolean allDone() {
        for (Board b : new ArrayList<>(boards)) {
            if (!b.state.done()) {
                return false;
            }
        }
        return !boards.isEmpty();
    }

    /** Every board is done and the server is stopping: keep the window up to show it, until closed. */
    public void markFinished() {
        onEdt(() -> {
            finished = true;
            stopButton.setText("Close");
            refreshAll();
        });
    }

    @Override
    public void dispose() {
        clock.stop();
        super.dispose();
    }

    private void set(int id, State state) {
        onEdt(() -> {
            Board b = byId.get(id);
            if (b == null || b.state == state) {
                return;
            }
            b.state = state;
            b.since = System.currentTimeMillis();
            refreshAll();
        });
    }

    private static void onEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) {
            r.run();
        } else {
            SwingUtilities.invokeLater(r);
        }
    }

    private boolean confirmStop() {
        int open = boards.size() - count(State.CONFIRMED) - count(State.PREVIOUS);
        if (open == 0) {
            return true;
        }
        int answer = JOptionPane.showConfirmDialog(this,
                open + (open == 1 ? " board is" : " boards are") + " not " + wording.doneWord + " yet.\n"
                        + wording.stopText + " anyway?",
                wording.stopText, JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        return answer == JOptionPane.YES_OPTION;
    }

    // ------------------------------------------------------------------ refresh

    private int count(State s) {
        int n = 0;
        for (Board b : boards) {
            if (b.state == s) {
                n++;
            }
        }
        return n;
    }

    private void refreshAll() {
        int total = boards.size();
        int done = count(State.CONFIRMED) + count(State.PREVIOUS);
        bigCount.setText(done + " of " + total + " boards " + wording.doneWord);
        percent.setText(total == 0 ? "" : (done * 100 / total) + "%");
        allChip.setCount(total);
        for (Map.Entry<State, StatChip> e : chips.entrySet()) {
            e.getValue().setCount(count(e.getKey()));
        }
        bar.repaint();
        refreshHeader();
        grid.refilter();
    }

    private void refreshHeader() {
        boolean problems = count(State.INCOMPLETE) > 0;
        if (finished) {
            ((Pill) statusPill).set("Complete", State.PREVIOUS);
        } else if (!addressOk) {
            ((Pill) statusPill).set("Units can't reach this PC", State.INCOMPLETE);
        } else if (problems) {
            ((Pill) statusPill).set(wording.running + DOT + "retries pending", State.DOWNLOADING);
        } else {
            ((Pill) statusPill).set(wording.running, State.DOWNLOADING);
        }
        String network = (version.isEmpty() ? "" : "Firmware " + version + (ssid.isEmpty() ? "" : DOT))
                + (ssid.isEmpty() ? "" : "Network " + ssid);
        subtitle.setText(addressText.isEmpty() ? network
                : (network.isEmpty() ? "" : network + DOT) + "Units download from " + addressText);
        warning.setText("<html><b>Units can't download: " + addressText + " is no longer an address of this PC.</b><br>"
                + "Check the network cable or Wi-Fi, then stop and restart programming.</html>");
        warning.setForeground(tone(State.INCOMPLETE));
        warningHolder.setVisible(!addressOk && !finished);
        updateTiming();
    }

    private void updateTiming() {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder("Running ").append(clockText(now - startedAt));
        if (lastBroadcastAt > 0 && !finished) {
            sb.append(DOT).append("last broadcast ").append(agoText(now - lastBroadcastAt));
        }
        timing.setText(finished ? "Finished after " + clockText(now - startedAt) : sb.toString());
    }

    private static String clockText(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
    }

    private static String agoText(long ms) {
        long s = Math.max(0, ms / 1000);
        return s < 60 ? s + " s ago" : clockText(ms) + " ago";
    }

    // ------------------------------------------------------------------ theme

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

    /** The same status colors as Developer Mode (DevUI). */
    static Color tone(State s) {
        boolean d = dark();
        return switch (s) {
            case CONFIRMED -> d ? new Color(0x6aa8ff) : new Color(0x1f63c6);   // blue: programmed this session (as before)
            case PREVIOUS -> d ? new Color(0x4cc77b) : new Color(0x1e8a4a);    // green: already had this show (as before)
            case DOWNLOADING -> d ? new Color(0xf0b43c) : new Color(0xb36b00);
            case INCOMPLETE -> d ? new Color(0xff6b6b) : new Color(0xc62828);
            case WAITING -> mutedColor();
        };
    }

    private static Color blend(Color a, Color b, float amount) {
        return new Color(
                Math.round(a.getRed() + (b.getRed() - a.getRed()) * amount),
                Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * amount),
                Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * amount));
    }

    private static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), a);
    }

    private static Graphics2D smooth(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        return g2;
    }

    /** Secondary text; the color is read at paint time so a light/dark switch is followed. */
    private static class MutedLabel extends JLabel {
        MutedLabel() {
        }

        MutedLabel(String text) {
            super(text);
        }

        @Override
        public Color getForeground() {
            return mutedColor();
        }
    }

    // ------------------------------------------------------------------ components

    /** Rounded panel with a subtle border, like the cards in Developer Mode. */
    private static class Card extends JPanel {
        Card() {
            setOpaque(false);
            setBorder(new EmptyBorder(14, 16, 14, 16));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            g2.setColor(cardBackground());
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 16, 16);
            g2.setColor(cardBorder());
            g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 16, 16);
            g2.dispose();
        }
    }

    /** Rounded status label with a tinted background. */
    private static class Pill extends JLabel {
        private State tone = State.DOWNLOADING;

        Pill() {
            setBorder(new EmptyBorder(4, 12, 4, 12));
            setFont(baseFont().deriveFont(Font.BOLD));
        }

        void set(String text, State tone) {
            setText(text);
            this.tone = tone;
            repaint();
        }

        @Override
        public Color getForeground() {
            return tone == null ? super.getForeground() : tone(tone);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            g2.setColor(alpha(tone(tone), dark() ? 46 : 34));
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), getHeight(), getHeight());
            g2.dispose();
            super.paintComponent(g);
        }
    }

    /** Progress bar split into one segment per state, in the order of the chips. */
    private class SegmentBar extends JComponent {
        SegmentBar() {
            setPreferredSize(new Dimension(10, 12));
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 12));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            int w = getWidth();
            int h = getHeight();
            Shape clip = new java.awt.geom.RoundRectangle2D.Float(0, 0, w, h, h, h);
            g2.setColor(dark() ? blend(cardBackground(), Color.WHITE, 0.10f) : blend(cardBackground(), Color.BLACK, 0.08f));
            g2.fill(clip);
            g2.clip(clip);
            int total = Math.max(1, boards.size());
            double x = 0;
            for (State s : new State[] {State.CONFIRMED, State.PREVIOUS, State.DOWNLOADING, State.INCOMPLETE}) {
                double segment = (double) w * count(s) / total;
                g2.setColor(tone(s));
                g2.fill(new java.awt.geom.Rectangle2D.Double(x, 0, segment, h));
                x += segment;
            }
            g2.dispose();
        }
    }

    /** A count with its color and name; selecting it filters the grid to that state. */
    private class StatChip extends JToggleButton {
        private final State state;
        private int count;

        StatChip(State state) {
            this.state = state;
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setToolTipText(state == null ? "Show every board" : wording.meaning(state));
            addActionListener(e -> {
                filter = state;
                grid.refilter();
            });
            Font f = baseFont();
            FontMetrics big = getFontMetrics(f.deriveFont(Font.BOLD, f.getSize2D() + 6f));
            FontMetrics small = getFontMetrics(f);
            int widest = small.stringWidth("All boards");
            for (State s : State.values()) {
                widest = Math.max(widest, small.stringWidth(wording.title(s)));
            }
            setPreferredSize(new Dimension(widest + 40,
                    big.getHeight() + small.getHeight() + 20));
        }

        void setCount(int count) {
            this.count = count;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            int w = getWidth();
            int h = getHeight();
            Color c = state == null ? fg() : tone(state);
            boolean on = isSelected();
            g2.setColor(on ? alpha(state == null ? accent() : c, dark() ? 40 : 28)
                    : (getModel().isRollover() ? alpha(fg(), 14) : alpha(fg(), 0)));
            g2.fillRoundRect(0, 0, w - 1, h - 1, 12, 12);
            g2.setColor(on ? (state == null ? accent() : c) : cardBorder());
            g2.setStroke(new BasicStroke(on ? 1.6f : 1f));
            g2.drawRoundRect(0, 0, w - 1, h - 1, 12, 12);

            Font f = baseFont();
            Font big = f.deriveFont(Font.BOLD, f.getSize2D() + 6f);
            FontMetrics bm = g2.getFontMetrics(big);
            FontMetrics sm = g2.getFontMetrics(f);
            int pad = 12;
            int y = (h - bm.getHeight() - sm.getHeight()) / 2;

            if (state != null) {
                int d = Math.max(8, sm.getAscent() / 2 + 2);
                g2.setColor(c);
                g2.fillOval(pad, y + (bm.getHeight() - d) / 2, d, d);
                pad += d + 8;
            }
            g2.setFont(big);
            g2.setColor(state == null || count > 0 ? fg() : mutedColor());
            g2.drawString(String.valueOf(count), pad, y + bm.getAscent());
            g2.setFont(f);
            g2.setColor(mutedColor());
            g2.drawString(state == null ? "All boards" : wording.title(state), pad, y + bm.getHeight() + sm.getAscent());
            g2.dispose();
        }
    }

    /** Every board as a tile (label, and ID underneath); reflows to the window width. */
    private class TileGrid extends JComponent implements Scrollable {
        private static final int GAP = 8;
        private final List<Board> shown = new ArrayList<>();
        Board hover;

        TileGrid() {
            setToolTipText("");
            ToolTipManager.sharedInstance().registerComponent(this);
            MouseAdapter mouse = new MouseAdapter() {
                @Override
                public void mouseMoved(MouseEvent e) {
                    Board b = boardAt(e.getPoint());
                    if (b != hover) {
                        hover = b;
                        repaint();
                    }
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hover = null;
                    repaint();
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
        }

        void refilter() {
            String q = search.getText().trim().toLowerCase(Locale.ROOT);
            shown.clear();
            for (Board b : boards) {
                if (filter != null && b.state != filter) {
                    continue;
                }
                if (!q.isEmpty() && !b.label.toLowerCase(Locale.ROOT).contains(q) && !String.valueOf(b.id).equals(q)) {
                    continue;
                }
                shown.add(b);
            }
            showing.setText(shown.size() == boards.size() ? boards.size() + " boards"
                    : "Showing " + shown.size() + " of " + boards.size());
            revalidate();
            repaint();
        }

        private Font labelFont() {
            Font f = baseFont();
            return f.deriveFont(Font.BOLD, f.getSize2D() + 2f);
        }

        private Font idFont() {
            Font f = baseFont();
            return f.deriveFont(f.getSize2D() - 1f);
        }

        private Font tileFont;
        private Dimension tileSize;

        private Dimension tile() {
            if (tileSize != null && labelFont().equals(tileFont)) {
                return tileSize;
            }
            tileFont = labelFont();
            FontMetrics lm = getFontMetrics(labelFont());
            FontMetrics im = getFontMetrics(idFont());
            int w = lm.stringWidth("WWW-00");
            for (Board b : boards) {
                w = Math.max(w, lm.stringWidth(b.label));
            }
            tileSize = new Dimension(Math.min(w, lm.stringWidth("W") * 12) + 28, lm.getHeight() + im.getHeight() + 16);
            return tileSize;
        }

        private int columns(int width) {
            return Math.max(1, (width + GAP) / (tile().width + GAP));
        }

        private Rectangle bounds(int index, int cols, Dimension t) {
            return new Rectangle((index % cols) * (t.width + GAP), (index / cols) * (t.height + GAP), t.width, t.height);
        }

        Board boardAt(Point p) {
            Dimension t = tile();
            int cols = columns(getWidth());
            int col = p.x / (t.width + GAP);
            int row = p.y / (t.height + GAP);
            int i = row * cols + col;
            if (col >= cols || i < 0 || i >= shown.size() || !bounds(i, cols, t).contains(p)) {
                return null;
            }
            return shown.get(i);
        }

        @Override
        public String getToolTipText(MouseEvent e) {
            Board b = boardAt(e.getPoint());
            return b == null ? null : tooltip(b);
        }

        String tooltip(Board b) {
            String when = b.state == State.WAITING || b.state == State.PREVIOUS ? ""
                    : " (" + agoText(System.currentTimeMillis() - b.since) + ")";
            return "<html><b>" + escape(b.label) + "</b> &nbsp;&middot;&nbsp; "
                    + (b.idText != null ? escape(b.idText) : "board ID " + b.id)
                    + "<br>" + wording.title(b.state) + when
                    + (b.note == null || b.note.isEmpty() ? "" : "<br>" + escape(b.note))
                    + "<br><span style='color:gray'>" + wording.meaning(b.state) + "</span></html>";
        }

        @Override
        public Dimension getPreferredSize() {
            Dimension t = tile();
            int width = getParent() != null ? getParent().getWidth() : 600;
            int cols = columns(width);
            int rows = (shown.size() + cols - 1) / cols;
            return new Dimension(width, Math.max(t.height, rows * (t.height + GAP) - GAP));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            Dimension t = tile();
            int cols = columns(getWidth());
            Rectangle clip = g2.getClipBounds();
            Font lf = labelFont();
            Font idf = idFont();
            FontMetrics lm = g2.getFontMetrics(lf);
            FontMetrics im = g2.getFontMetrics(idf);
            if (shown.isEmpty()) {
                g2.setColor(mutedColor());
                g2.setFont(baseFont());
                String text = boards.isEmpty() ? "This show has no boards." : "No boards match.";
                g2.drawString(text, (getWidth() - g2.getFontMetrics().stringWidth(text)) / 2, 30);
            }
            for (int i = 0; i < shown.size(); i++) {
                Rectangle r = bounds(i, cols, t);
                if (clip != null && !clip.intersects(r)) {
                    continue;
                }
                Board b = shown.get(i);
                Color c = tone(b.state);
                boolean waiting = b.state == State.WAITING;

                // tile: tinted by state; a waiting board is a plain card
                g2.setColor(waiting ? cardBackground() : alpha(c, b.state == State.CONFIRMED ? (dark() ? 70 : 50) : (dark() ? 40 : 28)));
                g2.fillRoundRect(r.x, r.y, r.width - 1, r.height - 1, 10, 10);
                g2.setColor(b == hover ? accent() : (waiting ? cardBorder() : alpha(c, 200)));
                g2.setStroke(new BasicStroke(b == hover || b.state == State.INCOMPLETE ? 2f : 1f));
                g2.drawRoundRect(r.x, r.y, r.width - 1, r.height - 1, 10, 10);

                // status dot, top right
                int d = 7;
                g2.setColor(c);
                if (waiting) {
                    g2.setStroke(new BasicStroke(1.2f));
                    g2.drawOval(r.x + r.width - d - 7, r.y + 7, d, d);
                } else {
                    g2.fillOval(r.x + r.width - d - 7, r.y + 7, d, d);
                }

                // label (fit to the tile), then the board ID
                String label = fit(b.label, lm, r.width - 20);
                g2.setFont(lf);
                g2.setColor(waiting ? fg() : (b.state == State.CONFIRMED || b.state == State.PREVIOUS ? fg() : c));
                int textTop = r.y + (r.height - lm.getHeight() - im.getHeight()) / 2;
                g2.drawString(label, r.x + (r.width - lm.stringWidth(label)) / 2, textTop + lm.getAscent());
                g2.setFont(idf);
                g2.setColor(mutedColor());
                String id = b.idText != null ? fit(b.idText, im, r.width - 12) : "ID " + b.id;
                g2.drawString(id, r.x + (r.width - im.stringWidth(id)) / 2, textTop + lm.getHeight() + im.getAscent());
            }
            g2.dispose();
        }

        private String fit(String s, FontMetrics fm, int width) {
            if (fm.stringWidth(s) <= width) {
                return s;
            }
            while (s.length() > 1 && fm.stringWidth(s + ELLIPSIS) > width) {
                s = s.substring(0, s.length() - 1);
            }
            return s + ELLIPSIS;
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return tile().height / 2 + GAP;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return Math.max(visibleRect.height - tile().height, tile().height);
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }

        @Override
        public void setBounds(int x, int y, int width, int height) {
            boolean widthChanged = width != getWidth();
            super.setBounds(x, y, width, height);
            if (widthChanged) {
                revalidate();   // the number of columns, and so the height, follows the width
            }
        }
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
