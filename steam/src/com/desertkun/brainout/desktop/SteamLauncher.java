package com.desertkun.brainout.desktop;

import com.badlogic.gdx.Files;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3FileHandle;
import com.badlogic.gdx.utils.GdxRuntimeException;
import com.codedisaster.steamworks.SteamAPI;
import com.codedisaster.steamworks.SteamException;
import com.desertkun.brainout.ClientEnvironment;
import com.desertkun.brainout.client.settings.ClientSettings;
import com.desertkun.brainout.client.settings.ScreenResolutionProperty;
import com.desertkun.brainout.desktop.client.states.CSSteamInit;
import com.esotericsoftware.minlog.Log;

import java.io.*;


public class SteamLauncher
{
    public static void main(String[] args)
    {
        try
        {
            System.setErr(new PrintStream(new FileOutputStream("error.log")));
        }
        catch (FileNotFoundException e)
        {
            //
        }

        // Apply platform settings from platform.properties, if present, next to the jar.
        // This has to happen before anything class-loads Version so that the
        // "brainout.env.service" override is picked up: Steam's fixed launch command
        // can't inject -D properties before -jar.
        withPlatformConfig();

        // Read extra launch arguments from steam-args.txt, if present, next to the jar.
        // Lets the Steam install be configured without touching Steam's launch options.
        args = withArgsFile(args);

        // Apply the persisted server selection from play.conf, if present, next to
        // the jar. Steam's fixed launch command (bin/java -jar brainout-steam.jar)
        // can't inject --connect, so the in-game SERVER menu's choice is carried in
        // play.conf and picked up here — which is also why a steam://run relaunch
        // reconnects to the newly selected server.
        args = withPlayConf(args);

        CSSteamInit.TryInit();

        System.setProperty("java.awt.headless", "true");

        ClientEnvironment environment = new SteamEnvironment(args);
        ClientSettings settings;

        try
        {
            settings = SteamSettings.GetSteamSettings(environment);
        }
        catch (Exception e)
        {
            e.printStackTrace();

            if (Log.ERROR) Log.error("Error loading settings: " + e.getMessage());
            return;
        }

        Lwjgl3ApplicationConfiguration cfg = new Lwjgl3ApplicationConfiguration();
        cfg.setTitle(environment.getAppName());

        if (settings.getFullscreen().getValue())
        {
            ScreenResolutionProperty dm = settings.getDisplayMode();
            Graphics.DisplayMode selected = null;
            for (Graphics.DisplayMode displayMode : Lwjgl3ApplicationConfiguration.getDisplayModes())
            {
                if (dm.getWidth() == displayMode.width && dm.getHeight() == displayMode.height && dm.getHz() == displayMode.refreshRate
                        && dm.getBpp() == displayMode.bitsPerPixel)
                {
                    selected = displayMode;
                    break;
                }
            }

            if (selected == null)
            {
                for (Graphics.DisplayMode displayMode : Lwjgl3ApplicationConfiguration.getDisplayModes())
                {
                    if (displayMode.width < 1024)
                        continue;
                    if (displayMode.width >= 2200)
                        continue;
                    if (displayMode.refreshRate > 60)
                        continue;
                    if (selected != null && (selected.width > displayMode.width))
                        continue;
                    selected = displayMode;
                }
            }

            if (selected != null)
            {
                environment.setTargetFullScreenDisplayMode(selected);
            }

            cfg.setWindowedMode(1024, 768);
        }
        else
        {
            cfg.setWindowedMode(settings.getDisplayMode().getWidth(), settings.getDisplayMode().getHeight());
        }

        cfg.useVsync(settings.getvSync().getValue());
        cfg.setAudioConfig(64, 512, 9);

        try
        {
            Lwjgl3FileHandle h = new Lwjgl3FileHandle(new File(".prefs", "test"), Files.FileType.External);
            h.write(false);
        }
        catch (GdxRuntimeException exception)
        {
            if (Log.ERROR) Log.error("Cannot write into External folder, using Local instead!");
            cfg.setPreferencesConfig(".prefs", Files.FileType.Local);
        }

        cfg.setWindowIcon(Files.FileType.Internal,
        "icons/icon-128.png",
            "icons/icon-64.png",
            "icons/icon-32.png",
            "icons/icon-16.png");

        new Lwjgl3Application(BrainOutSteam.initSteamInstance(environment, settings), cfg);
    }

    /**
     * Applies system properties from platform.properties (located next to the jar),
     * if the file exists. Used to point the client at a self-hosted platform
     * (e.g. brainout.env.service=http://localhost:9503) without touching Steam's
     * launch options. Lines are "key=value"; '#' starts a comment.
     */
    private static void withPlatformConfig()
    {
        try
        {
            File jar = new File(SteamLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File configFile = new File(jar.getAbsoluteFile().getParentFile(), "platform.properties");

            if (!configFile.exists()) return;

            BufferedReader reader = new BufferedReader(new FileReader(configFile));
            String line;

            while ((line = reader.readLine()) != null)
            {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;

                int sep = line.indexOf('=');
                if (sep <= 0) continue;

                String key = line.substring(0, sep).trim();
                String value = line.substring(sep + 1).trim();

                System.setProperty(key, value);

                if (Log.INFO) Log.info("Applied platform config: " + key + " = " + value);
            }

            reader.close();
        }
        catch (Exception e)
        {
            if (Log.ERROR) Log.error("Failed to read platform.properties: " + e.getMessage());
        }
    }

    /**
     * Appends arguments from steam-args.txt (located next to the jar) to the given arguments.
     * If the file does not exist, the original arguments are returned unchanged.
     */
    private static String[] withArgsFile(String[] args)
    {
        try
        {
            File jar = new File(SteamLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File argsFile = new File(jar.getAbsoluteFile().getParentFile(), "steam-args.txt");

            if (!argsFile.exists()) return args;

            BufferedReader reader = new BufferedReader(new FileReader(argsFile));
            StringBuilder sb = new StringBuilder();
            String line;

            while ((line = reader.readLine()) != null)
            {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                sb.append(line).append(' ');
            }

            reader.close();

            String extra = sb.toString().trim();
            if (extra.isEmpty()) return args;

            // Split on whitespace so each flag/value becomes its own argument,
            // e.g. "--skip-steam-auth --unsafe --connect brainout://..." parses
            // as three separate arguments rather than one.
            String[] extraArgs = extra.split("\\s+");
            String[] result = new String[args.length + extraArgs.length];
            System.arraycopy(args, 0, result, 0, args.length);
            System.arraycopy(extraArgs, 0, result, args.length, extraArgs.length);

            if (Log.INFO) Log.info("Loaded extra launch arguments from steam-args.txt: " + extra);

            return result;
        }
        catch (Exception e)
        {
            if (Log.ERROR) Log.error("Failed to read steam-args.txt: " + e.getMessage());
            return args;
        }
    }

    /**
     * Appends "--connect brainout://<base64(lobby_server)>" from play.conf (located
     * next to the jar) when a lobby_server is set and no --connect was supplied
     * already (e.g. via steam-args.txt, which therefore wins). The base64 form
     * matches what bin/play.sh builds, so the client decodes it the same way.
     */
    private static String[] withPlayConf(String[] args)
    {
        try
        {
            File jar = new File(SteamLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            File playConf = new File(jar.getAbsoluteFile().getParentFile(), "play.conf");

            if (!playConf.exists()) return args;

            String lobbyServer = null;

            BufferedReader reader = new BufferedReader(new FileReader(playConf));
            String line;

            while ((line = reader.readLine()) != null)
            {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

                if (trimmed.startsWith("lobby_server="))
                    lobbyServer = unquote(trimmed.substring("lobby_server=".length()));
            }

            reader.close();

            if (lobbyServer == null || lobbyServer.isEmpty()) return args;

            for (String arg : args)
            {
                if ("--connect".equals(arg)) return args;
            }

            String connectUri = "brainout://" + base64(lobbyServer);

            String[] result = new String[args.length + 2];
            System.arraycopy(args, 0, result, 0, args.length);
            result[args.length] = "--connect";
            result[args.length + 1] = connectUri;

            if (Log.INFO) Log.info("Applying server selection from play.conf: --connect " + connectUri);

            return result;
        }
        catch (Exception e)
        {
            if (Log.ERROR) Log.error("Failed to read play.conf: " + e.getMessage());
            return args;
        }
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

    private static String base64(String value)
    {
        return java.util.Base64.getEncoder()
            .encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
