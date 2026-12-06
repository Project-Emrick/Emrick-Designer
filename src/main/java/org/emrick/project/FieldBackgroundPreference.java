package org.emrick.project;

import java.util.prefs.Preferences;

/** Which picture is drawn under the performers; remembered for each Windows user. */
final class FieldBackgroundPreference {
    enum Choice {
        EMRICK("Emrick Designer"),
        PURDUE("Purdue (Rohrman Field)");

        final String title;

        Choice(String title) {
            this.title = title;
        }
    }

    private static final String KEY = "fieldBackground";

    private FieldBackgroundPreference() {
    }

    static Choice get() {
        try {
            return Choice.valueOf(node().get(KEY, Choice.EMRICK.name()));
        } catch (RuntimeException e) {
            return Choice.EMRICK;
        }
    }

    static void set(Choice choice) {
        try {
            node().put(KEY, choice.name());
            node().flush();
        } catch (Exception e) {
            System.out.println("Could not save the field background choice: " + e);
        }
    }

    private static Preferences node() {
        return Preferences.userNodeForPackage(FieldBackgroundPreference.class);
    }
}
