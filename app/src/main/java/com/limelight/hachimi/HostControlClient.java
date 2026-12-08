package com.limelight.hachimi;

import com.google.gson.Gson;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Pure Java JSON-Lines client for the remote host control channel
 * exposed at 127.0.0.1:<localControlPort> via EasyTier --port-forward.
 */
public final class HostControlClient {
    public static final class HostRejectedException extends IOException {
        public HostRejectedException(String message) {
            super(message);
        }
    }

    private static final int TIMEOUT_MS = 5000;

    private final int localControlPort;
    private final String controlToken;
    private final Gson gson = new Gson();

    public HostControlClient(int localControlPort, String controlToken) {
        if (localControlPort <= 0 || localControlPort > 65535) {
            throw new IllegalArgumentException("Invalid localControlPort: " + localControlPort);
        }
        if (controlToken == null || controlToken.trim().isEmpty()) {
            throw new IllegalArgumentException("controlToken must not be empty");
        }
        this.localControlPort = localControlPort;
        this.controlToken = controlToken;
    }

    public int getLocalControlPort() {
        return localControlPort;
    }

    public HachimiModels.HostControlResponse sendCommand(HachimiModels.HostControlCommand command) throws IOException {
        return sendCommand(command, TIMEOUT_MS);
    }

    public HachimiModels.HostControlResponse sendCommand(HachimiModels.HostControlCommand command, int timeoutMs)
            throws IOException {
        int effectiveTimeout = timeoutMs > 0 ? timeoutMs : TIMEOUT_MS;
        HachimiModels.HostControlEnvelope envelope = new HachimiModels.HostControlEnvelope(controlToken, command);
        String payload = gson.toJson(envelope) + "\n";

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", localControlPort), effectiveTimeout);
            socket.setSoTimeout(effectiveTimeout);

            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            writer.write(payload);
            writer.flush();

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line = reader.readLine();
            if (line == null || line.trim().isEmpty()) {
                throw new IOException("Host control channel closed without response on 127.0.0.1:" + localControlPort);
            }

            HachimiModels.HostControlResponse response = gson.fromJson(line, HachimiModels.HostControlResponse.class);
            if (response == null) {
                throw new IOException("Failed to parse HostControlResponse JSON: " + line);
            }
            if (!response.ok) {
                String msg = response.message != null && !response.message.trim().isEmpty()
                        ? response.message
                        : "Host rejected control command without details";
                throw new HostRejectedException(msg);
            }
            return response;
        }
    }

    public HachimiModels.HostControlResponse getStatus(String sessionId) throws IOException {
        return sendCommand(HachimiModels.HostControlCommand.getStatus(sessionId));
    }

    public HachimiModels.HostControlResponse getStatus(String sessionId, int timeoutMs) throws IOException {
        return sendCommand(HachimiModels.HostControlCommand.getStatus(sessionId), timeoutMs);
    }

    public HachimiModels.HostControlResponse approvePairingPin(String sessionId, String pin, String clientName)
            throws IOException {
        return sendCommand(HachimiModels.HostControlCommand.approvePairingPin(sessionId, pin, clientName));
    }

    public HachimiModels.HostControlResponse setCurtain(String sessionId, HachimiModels.CurtainConfig config)
            throws IOException {
        return sendCommand(HachimiModels.HostControlCommand.setCurtain(sessionId, config));
    }

    public HachimiModels.HostControlResponse heartbeat(String sessionId) throws IOException {
        return sendCommand(HachimiModels.HostControlCommand.heartbeat(sessionId));
    }

    public HachimiModels.HostControlResponse endSession(String sessionId) throws IOException {
        return sendCommand(HachimiModels.HostControlCommand.endSession(sessionId));
    }
}
