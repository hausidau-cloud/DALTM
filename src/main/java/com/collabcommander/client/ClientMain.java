package com.collabcommander.client;

import com.collabcommander.client.MainCommanderFrame.Theme;
import javax.swing.SwingUtilities;

public class ClientMain {
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            Theme.applyGlobalLookAndFeel();
            new LoginFrame().setVisible(true);
        });
    }
}
