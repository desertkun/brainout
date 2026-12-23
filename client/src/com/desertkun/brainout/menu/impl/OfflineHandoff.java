package com.desertkun.brainout.menu.impl;

import com.desertkun.brainout.BrainOutClient;
import com.desertkun.brainout.common.enums.DisconnectReason;

/**
 * Offline handoff into a locally hosted server.
 *
 * An offline build has no matchmaking, so the lobby hub on its own can't place
 * the player into a game. When the target server is reachable, connect to it
 * directly. By default it is expected to listen on the same host as the lobby
 * we are connected to, on a port block derived from the lobby ports (lobby
 * ports + the given offset) — this mirrors the hosted setup in bin/host.sh,
 * where the lobby occupies 36555-36557, the all-modes game server 36558-36560
 * and the free play server 36561-36563.
 *
 * The derived address can be overridden with a system property holding
 * "host;tcp;udp;http" (see the serverProperty argument), which the launchers
 * pass through when the hosted servers use non-default ports.
 *
 * The player is first disconnected from the current (lobby) server, mirroring
 * the online Matchmaking.Connect flow.
 */
public class OfflineHandoff
{
    public static void connect(String serverProperty, int portOffset, Runnable onConnectionFailed)
    {
        String host = BrainOutClient.ClientController.getServerLocation();
        int tcp = -1, udp = -1, http = -1;

        String override = System.getProperty(serverProperty);

        if (override != null)
        {
            String[] p = override.trim().split(";");

            if (p.length >= 4)
            {
                try
                {
                    String h = p[0].trim();
                    int t = Integer.parseInt(p[1].trim());
                    int u = Integer.parseInt(p[2].trim());
                    int ht = Integer.parseInt(p[3].trim());

                    host = h;
                    tcp = t;
                    udp = u;
                    http = ht;
                }
                catch (NumberFormatException ignored)
                {
                    // Malformed override — ignore it and fall back to derivation.
                }
            }
        }

        if (tcp == -1 && udp == -1 && http == -1)
        {
            int lobbyTcp = BrainOutClient.ClientController.getServerTcpPort();
            int lobbyUdp = BrainOutClient.ClientController.getServerUdpPort();
            int lobbyHttp = BrainOutClient.ClientController.getServerHttpPort();

            tcp = lobbyTcp == -1 ? -1 : lobbyTcp + portOffset;
            udp = lobbyUdp == -1 ? -1 : lobbyUdp + portOffset;
            http = lobbyHttp == -1 ? -1 : lobbyHttp + portOffset;
        }

        final String finalHost = host;
        final int finalTcp = tcp;
        final int finalUdp = udp;
        final int finalHttp = http;

        BrainOutClient.ClientController.disconnect(DisconnectReason.leave, () ->
            BrainOutClient.ClientController.connect(
                finalHost, finalTcp, finalUdp, finalHttp,
                null,
                false,
                -1,
                onConnectionFailed
            )
        );
    }
}