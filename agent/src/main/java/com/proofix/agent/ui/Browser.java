package com.proofix.agent.ui;

import java.net.URI;

/**
 * Opens the DevBuddy page in the person's default browser through the JDK ({@link java.awt.Desktop}); no
 * shell command is run. Where the desktop cannot do it (no display, not supported) it throws, and the chat
 * tells the person to open the printed link themselves.
 */
public final class Browser {
    private Browser() {}

    public static void open(URI link) {
        try {
            if (java.awt.GraphicsEnvironment.isHeadless() || !java.awt.Desktop.isDesktopSupported()
                    || !java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
                throw new IllegalStateException("no desktop browser");
            }
            java.awt.Desktop.getDesktop().browse(link);
        } catch (java.io.IOException | UnsupportedOperationException | SecurityException e) {
            throw new IllegalStateException("the browser could not be opened");
        }
    }
}
