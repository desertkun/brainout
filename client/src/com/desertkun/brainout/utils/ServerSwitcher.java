package com.desertkun.brainout.utils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Self-hosting helper behind the lobby "SERVER" menu (bin/play.sh launcher).
 *
 * Picking a server here rewrites the two relevant keys of play.conf next to
 * play.sh — server_domain (the backend domain, resolved as https://env.<domain>)
 * and lobby_server (the host;tcp;udp;http block the client connects to) — and
 * then relaunches the client through play.sh so both changes take effect.
 *
 * Everything is file-driven: delete play.conf / play.sh / servers.json and the
 * game goes back to plain hand-launched behaviour.
 */
public class ServerSwitcher
{
    public static class Preset
    {
        public final String name;
        public final String serverDomain;
        public final String lobbyServer;

        public Preset(String name, String serverDomain, String lobbyServer)
        {
            this.name = name;
            this.serverDomain = serverDomain;
            this.lobbyServer = lobbyServer;
        }
    }

    public static class PlayConf
    {
        public String serverDomain;
        public String lobbyServer;
    }

    /** A resolved (server_domain, lobby_server) pair, ready to be applied. */
    public static class ParsedEntry
    {
        public final String serverDomain;
        public final String lobbyServer;

        public ParsedEntry(String serverDomain, String lobbyServer)
        {
            this.serverDomain = serverDomain;
            this.lobbyServer = lobbyServer;
        }
    }

    private static final Preset[] FALLBACK_PRESETS = new Preset[]
    {
        new Preset("Public (game.xixx.dev)", "xixx.dev", "game.xixx.dev;36555;36556;36557"),
        new Preset("Local host (127.0.0.1)", "xixx.dev", "127.0.0.1;37555;37556;37557"),
    };

    /**
     * Locates the launcher directory — the one holding play.sh — either from
     * the packaged jar's location (bin/client/brainout-desktop.jar -> bin) or
     * by walking up from the working directory. Returns null when there is no
     * play.sh around, i.e. the game was not launched through the pack.
     */
    public static File findBinDir()
    {
        List<File> candidates = new ArrayList<>();

        try
        {
            File codeSource = new File(ServerSwitcher.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());

            candidates.add(codeSource.getParentFile() != null
                ? codeSource.getParentFile().getParentFile()
                : null);

            candidates.add(codeSource.getParentFile());
        }
        catch (Exception ignored)
        {
        }

        File cwd = new File(System.getProperty("user.dir"));

        candidates.add(cwd);
        candidates.add(cwd.getParentFile());

        if (cwd.getParentFile() != null)
            candidates.add(cwd.getParentFile().getParentFile());

        for (File candidate : candidates)
        {
            if (candidate == null)
                continue;

            if (new File(candidate, "play.sh").isFile() ||
                new File(candidate, "steam_appid.txt").isFile())
                return candidate;
        }

        return null;
    }

    /**
     * Reads the selectable servers from servers.json next to play.sh. Missing
     * or broken files silently fall back to the built-in local/public pair so
     * the menu always offers something sane.
     */
    public static List<Preset> loadPresets(File binDir)
    {
        List<Preset> presets = new ArrayList<>();

        if (binDir != null)
        {
            File serversJson = new File(binDir, "servers.json");

            if (serversJson.isFile())
            {
                try
                {
                    String content = new String(Files.readAllBytes(serversJson.toPath()), StandardCharsets.UTF_8);
                    JSONArray array = new JSONArray(content);

                    for (int i = 0; i < array.length(); i++)
                    {
                        JSONObject entry = array.getJSONObject(i);

                        String name = entry.optString("name", "");
                        String domain = entry.optString("server_domain", "");
                        String lobby = entry.optString("lobby_server", "");

                        if (lobby.isEmpty())
                            continue;

                        presets.add(new Preset(name.isEmpty() ? lobby : name, domain, lobby));
                    }
                }
                catch (Exception ignored)
                {
                    presets.clear();
                }
            }
        }

        if (presets.isEmpty())
        {
            for (Preset preset : FALLBACK_PRESETS)
                presets.add(preset);
        }

        return presets;
    }

    /** Reads the currently persisted play.conf selection (both fields may be null). */
    public static PlayConf readPlayConf(File binDir)
    {
        PlayConf conf = new PlayConf();

        if (binDir == null)
            return conf;

        File playConf = new File(binDir, "play.conf");

        if (!playConf.isFile())
            return conf;

        try
        {
            for (String line : Files.readAllLines(playConf.toPath(), StandardCharsets.UTF_8))
            {
                String trimmed = line.trim();

                if (trimmed.startsWith("#"))
                    continue;

                if (trimmed.startsWith("server_domain="))
                    conf.serverDomain = unquote(trimmed.substring("server_domain=".length()));
                else if (trimmed.startsWith("lobby_server="))
                    conf.lobbyServer = unquote(trimmed.substring("lobby_server=".length()));
            }
        }
        catch (Exception ignored)
        {
        }

        return conf;
    }

    /**
     * Resolves free-form menu input into a (server_domain, lobby_server) pair.
     *
     * Accepted forms:
     * - a full connect block "host;tcp;udp;http" — used as-is, with the
     *   backend domain derived from the host (leftmost sublabel dropped, so
     *   game.xixx.dev resolves to xixx.dev; IPs fall back to brainout.org);
     * - a bare domain — matched against the known presets (by backend domain
     *   or connect host), in which case the preset's block is used.
     *
     * Returns null when the input matches nothing.
     */
    public static ParsedEntry parseEntry(String raw, List<Preset> presets)
    {
        if (raw == null)
            return null;

        String entry = raw.trim();

        if (entry.isEmpty())
            return null;

        if (entry.contains(";"))
        {
            if (!isValidLobbyServer(entry))
                return null;

            String host = entry.split(";", 2)[0];

            return new ParsedEntry(deriveDomain(host), entry);
        }

        for (Preset preset : presets)
        {
            String host = preset.lobbyServer.split(";", 2)[0];

            if (entry.equalsIgnoreCase(preset.serverDomain) ||
                entry.equalsIgnoreCase(host) ||
                host.endsWith("." + entry) ||
                entry.endsWith("." + host))
            {
                return new ParsedEntry(preset.serverDomain, preset.lobbyServer);
            }
        }

        return null;
    }

    /**
     * Derives the backend domain from a connect host: the registrable domain
     * (everything but the leftmost sublabel). Numeric-only hosts (IPs) and
     * single-label hosts fall back to brainout.org, the offline default.
     */
    private static String deriveDomain(String host)
    {
        String[] labels = host.split("\\.");

        if (labels.length >= 2)
        {
            boolean allNumeric = true;

            for (String label : labels)
            {
                if (!isNumeric(label))
                {
                    allNumeric = false;
                    break;
                }
            }

            if (!allNumeric)
            {
                StringBuilder domain = new StringBuilder();

                for (int i = 1; i < labels.length; i++)
                {
                    if (domain.length() > 0)
                        domain.append('.');

                    domain.append(labels[i]);
                }

                return domain.toString();
            }
        }

        return "brainout.org";
    }

    private static boolean isNumeric(String value)
    {
        if (value.isEmpty())
            return false;

        for (int i = 0; i < value.length(); i++)
        {
            if (!Character.isDigit(value.charAt(i)))
                return false;
        }

        return true;
    }

    /**
     * Persists the preset into play.conf and relaunches the client through
     * play.sh. Returns null on success, or a human-readable error message.
     */
    public static String apply(File binDir, Preset preset)
    {
        return apply(binDir, preset.serverDomain, preset.lobbyServer);
    }

    /**
     * Persists the given selection into play.conf and relaunches the client.
     * A null/empty lobbyServer means "platform-managed" (the default online
     * flow) and clears any direct-connect target. Returns null on success, or
     * an error message.
     */
    public static String apply(File binDir, String serverDomain, String lobbyServer)
    {
        if (binDir == null)
            return "Launcher script play.sh was not found next to the game."
                + " Launch the client through bin/play.sh to use the server switch.";

        boolean platformManaged = lobbyServer == null || lobbyServer.isEmpty();

        if (!platformManaged && !isValidLobbyServer(lobbyServer))
            return "Server entry is malformed (expected host;tcp;udp;http): " + lobbyServer;

        String domain = serverDomain == null || serverDomain.isEmpty()
            ? "brainout.org"
            : serverDomain;

        try
        {
            writePlayConf(new File(binDir, "play.conf"), domain, platformManaged ? null : lobbyServer);
        }
        catch (Exception e)
        {
            return "Could not update play.conf: " + e.getMessage();
        }

        // A Steam install (steam_appid.txt sitting next to the jar) is relaunched
        // through Steam itself — steam://run/<appid> — so the fresh client is a
        // Steam-tracked process (running state, overlay, playtime). Relaunching
        // play.sh directly would spawn a plain java process Steam never sees. The
        // connect target travels in play.conf, which SteamLauncher reads, so the
        // Steam relaunch still honours the selection.
        File steamAppId = new File(binDir, "steam_appid.txt");

        try
        {
            if (steamAppId.isFile())
                relaunchViaSteam(binDir, readSteamAppId(steamAppId));
            else
                relaunch(binDir, new File(binDir, "play.sh"));
        }
        catch (Exception e)
        {
            return "play.conf was updated, but the relaunch failed: " + e.getMessage();
        }

        return null;
    }

    private static void writePlayConf(File playConf, String serverDomain, String lobbyServer) throws IOException
    {
        List<String> lines = new ArrayList<>();

        boolean hasDomain = false;
        boolean hasLobby = false;

        if (playConf.isFile())
        {
            for (String line : Files.readAllLines(playConf.toPath(), StandardCharsets.UTF_8))
            {
                String trimmed = line.trim();

                if (!trimmed.startsWith("#"))
                {
                    if (trimmed.startsWith("server_domain="))
                    {
                        lines.add("server_domain=\"" + serverDomain + "\"");
                        hasDomain = true;
                        continue;
                    }
                    else if (trimmed.startsWith("lobby_server="))
                    {
                        hasLobby = true;

                        if (lobbyServer == null || lobbyServer.isEmpty())
                        {
                            // Platform-managed: keep the line for reference but
                            // comment it out, so play.sh / SteamLauncher see no
                            // connect target and fall back to the default flow.
                            lines.add("#" + trimmed);
                        }
                        else
                        {
                            lines.add("lobby_server=\"" + lobbyServer + "\"");
                        }
                        continue;
                    }
                }

                lines.add(line);
            }
        }

        if (!hasDomain)
            lines.add("server_domain=\"" + serverDomain + "\"");

        if (!hasLobby && lobbyServer != null && !lobbyServer.isEmpty())
            lines.add("lobby_server=\"" + lobbyServer + "\"");

        File tmp = new File(playConf.getParentFile(), "play.conf.tmp");

        Files.write(tmp.toPath(), lines, StandardCharsets.UTF_8);
        Files.move(tmp.toPath(), playConf.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void relaunch(File binDir, File playSh) throws IOException
    {
        File log = new File(binDir, "play-relaunch.log");

        // The short delay lets a launcher script that is still shutting down
        // release a lobby server it started before the relaunched one probes
        // the port — so the fresh play.sh either reuses a healthy server or
        // starts a clean replacement, never both.
        String script = "sleep 2; exec bash \"$0\"";
        String playShPath = playSh.getAbsolutePath();

        ProcessBuilder builder = new ProcessBuilder("setsid", "bash", "-c", script, playShPath);

        builder.directory(binDir);
        builder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        builder.redirectErrorStream(true);

        try
        {
            builder.start();
        }
        catch (IOException e)
        {
            // setsid is not present everywhere; a plain detached bash is fine too.
            builder.command("bash", "-c", script, playShPath);

            builder.start();
        }
    }

    /**
     * Hands the relaunch back to Steam (steam://run/&lt;appid&gt;) so the fresh
     * client is a Steam-tracked process. The helper waits for the current client
     * to actually exit — so Steam marks the app stopped and will launch a new
     * instance — pauses briefly, then fires the URL. The connect target is read
     * back from play.conf by SteamLauncher, so the relaunched client connects to
     * the newly selected server (or the default platform flow when cleared).
     */
    private static void relaunchViaSteam(File binDir, String appid) throws IOException
    {
        if (appid == null || appid.isEmpty())
            throw new IOException("steam_appid.txt is present but empty; can't relaunch through Steam.");

        File log = new File(binDir, "play-relaunch.log");

        long pid = currentPid();

        String waitPart = pid > 0
            ? "while kill -0 " + pid + " 2>/dev/null; do sleep 0.2; done;"
            : "";

        String script = waitPart + " sleep 2;"
            + " steam \"steam://run/" + appid + "\" 2>/dev/null"
            + " || xdg-open \"steam://run/" + appid + "\"";

        ProcessBuilder builder = new ProcessBuilder("setsid", "bash", "-c", script);

        builder.directory(binDir);
        builder.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        builder.redirectErrorStream(true);

        try
        {
            builder.start();
        }
        catch (IOException e)
        {
            // setsid is not present everywhere; a plain detached bash is fine too.
            builder.command("bash", "-c", script);

            builder.start();
        }
    }

    private static String readSteamAppId(File steamAppId)
    {
        try
        {
            return new String(Files.readAllBytes(steamAppId.toPath()), StandardCharsets.UTF_8).trim();
        }
        catch (Exception e)
        {
            return null;
        }
    }

    /** This JVM's OS pid, from the runtimeMXBean name "pid@host"; -1 if unknown. */
    private static long currentPid()
    {
        try
        {
            String name = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
            int at = name.indexOf('@');

            if (at > 0)
                return Long.parseLong(name.substring(0, at));
        }
        catch (Exception ignored)
        {
        }

        return -1;
    }

    private static boolean isValidLobbyServer(String lobbyServer)
    {
        if (lobbyServer == null)
            return false;

        String[] parts = lobbyServer.split(";");

        if (parts.length != 4 || parts[0].isEmpty())
            return false;

        for (int i = 1; i < 4; i++)
        {
            try
            {
                Integer.parseInt(parts[i]);
            }
            catch (NumberFormatException e)
            {
                return false;
            }
        }

        return true;
    }

    private static String unquote(String value)
    {
        value = value.trim();

        if (value.length() >= 2 &&
            ((value.startsWith("\"") && value.endsWith("\"")) ||
             (value.startsWith("'") && value.endsWith("'"))))
        {
            return value.substring(1, value.length() - 1);
        }

        return value;
    }
}