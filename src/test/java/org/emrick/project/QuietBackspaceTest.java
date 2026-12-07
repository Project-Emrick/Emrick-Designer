package org.emrick.project;

import org.junit.jupiter.api.Test;

import javax.swing.*;
import javax.swing.text.DefaultEditorKit;
import java.awt.event.ActionEvent;

import static org.junit.jupiter.api.Assertions.*;

/** Search boxes: Backspace/Delete still delete, but do nothing (no error sound) when there is nothing to delete. */
class QuietBackspaceTest {

    private static void press(JTextField f, String action) {
        f.getActionMap().get(action).actionPerformed(new ActionEvent(f, ActionEvent.ACTION_PERFORMED, ""));
    }

    @Test
    void stillDeletesText() {
        JTextField f = QuietBackspace.install(new JTextField("T10L"));
        f.setCaretPosition(4);
        press(f, DefaultEditorKit.deletePrevCharAction);
        assertEquals("T10", f.getText());
        f.setCaretPosition(0);
        press(f, DefaultEditorKit.deleteNextCharAction);
        assertEquals("10", f.getText());
        f.selectAll();
        press(f, DefaultEditorKit.deletePrevCharAction);
        assertEquals("", f.getText());
    }

    @Test
    void nothingToDeleteIsQuiet() {
        JTextField f = QuietBackspace.install(new JTextField(""));
        assertFalse(QuietBackspace.somethingToDelete(f, true));
        assertFalse(QuietBackspace.somethingToDelete(f, false));
        press(f, DefaultEditorKit.deletePrevCharAction);   // would beep without QuietBackspace
        assertEquals("", f.getText());
        JTextField g = QuietBackspace.install(new JTextField("ab"));
        g.setCaretPosition(0);
        assertFalse(QuietBackspace.somethingToDelete(g, true), "Backspace at the start");
        assertTrue(QuietBackspace.somethingToDelete(g, false));
        g.setCaretPosition(2);
        assertFalse(QuietBackspace.somethingToDelete(g, false), "Delete at the end");
    }
}
