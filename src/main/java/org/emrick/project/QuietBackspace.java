package org.emrick.project;

import javax.swing.*;
import javax.swing.text.DefaultEditorKit;
import javax.swing.text.JTextComponent;
import java.awt.event.ActionEvent;

/**
 * For search boxes: Backspace or Delete with nothing left to delete does nothing, instead of the Windows
 * error sound. Everything else about the field is unchanged.
 */
public final class QuietBackspace {

    private QuietBackspace() {
    }

    public static <T extends JTextComponent> T install(T field) {
        quiet(field, DefaultEditorKit.deletePrevCharAction, true);
        quiet(field, DefaultEditorKit.deletePrevWordAction, true);
        quiet(field, DefaultEditorKit.deleteNextCharAction, false);
        quiet(field, DefaultEditorKit.deleteNextWordAction, false);
        return field;
    }

    private static void quiet(JTextComponent field, String name, boolean backwards) {
        Action original = field.getActionMap().get(name);
        if (original == null) {
            return;
        }
        field.getActionMap().put(name, new AbstractAction(name) {
            @Override
            public void actionPerformed(ActionEvent e) {
                if (somethingToDelete(field, backwards)) {
                    original.actionPerformed(e);
                }
            }
        });
    }

    /** True when a Backspace (backwards) or Delete at the caret would remove something. */
    static boolean somethingToDelete(JTextComponent field, boolean backwards) {
        if (!field.isEditable() || !field.isEnabled()) {
            return false;
        }
        if (field.getSelectionStart() != field.getSelectionEnd()) {
            return true;
        }
        int caret = field.getCaretPosition();
        return backwards ? caret > 0 : caret < field.getDocument().getLength();
    }
}
