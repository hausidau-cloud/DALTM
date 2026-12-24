package com.collabcommander.client;

import com.collabcommander.client.MainCommanderFrame.CollabEditorPanel;
import com.collabcommander.client.MainCommanderFrame.FileUtils;
import com.collabcommander.client.MainCommanderFrame.SharePermissionDialog;
import com.collabcommander.client.MainCommanderFrame.Theme;
import com.collabcommander.client.MainCommanderFrame.VersionHistoryDialog;
import com.collabcommander.client.MainCommanderFrame.WhiteboardPanel;
import com.collabcommander.client.NetworkClients.*;
import com.collabcommander.common.CoreUtils.JsonUtil;
import com.collabcommander.common.CoreUtils.Models.*;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferHeader;
import com.collabcommander.common.CoreUtils.Protocol.FileTransferResponse;
import com.collabcommander.common.CoreUtils.Protocol.TcpCommand;
import com.collabcommander.common.CoreUtils.Protocol;
import com.collabcommander.common.CoreUtils.SecurityUtils;
import com.collabcommander.common.OtEngine.OtTransformer;
import com.collabcommander.common.OtEngine.TextDiff;
import com.collabcommander.common.OtEngine.TextOp;
import javax.swing.*;

public class ClientMain {
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            Theme.applyGlobalLookAndFeel();
            new LoginFrame().setVisible(true);
        });
    }
}
