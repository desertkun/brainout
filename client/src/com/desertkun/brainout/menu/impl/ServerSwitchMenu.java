package com.desertkun.brainout.menu.impl;

import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.actions.Actions;
import com.badlogic.gdx.scenes.scene2d.ui.Label;
import com.badlogic.gdx.scenes.scene2d.ui.Table;
import com.badlogic.gdx.scenes.scene2d.ui.TextButton;
import com.badlogic.gdx.scenes.scene2d.ui.TextField;
import com.badlogic.gdx.utils.Align;
import com.desertkun.brainout.BrainOutClient;
import com.desertkun.brainout.menu.Menu;
import com.desertkun.brainout.menu.ui.ClickOverListener;
import com.desertkun.brainout.utils.ServerSwitcher;

import java.io.File;
import java.util.List;

/**
 * Self-hosting convenience menu: type (or pick) which game server the client
 * connects to, persist the choice into play.conf and relaunch the client
 * through play.sh so both the connect target and the backend domain take
 * effect.
 *
 * See com.desertkun.brainout.utils.ServerSwitcher for the mechanics.
 */
public class ServerSwitchMenu extends Menu
{
    private final File binDir;
    private final List<ServerSwitcher.Preset> presets;

    private Table data;
    private TextField entry;
    private Label errorLabel;

    public ServerSwitchMenu()
    {
        this.binDir = ServerSwitcher.findBinDir();
        this.presets = ServerSwitcher.loadPresets(binDir);
    }

    @Override
    public Table createUI()
    {
        this.data = new Table();

        Label title = new Label("SERVER DOMAIN", BrainOutClient.Skin, "title-gray");
        title.setAlignment(Align.center);

        data.add(title).width(320).padBottom(12).row();

        ServerSwitcher.PlayConf current = ServerSwitcher.readPlayConf(binDir);

        String prefill = current.lobbyServer != null
            ? current.lobbyServer
            : "127.0.0.1;37555;37556;37557";

        entry = new TextField(prefill, BrainOutClient.Skin, "edit-default");
        entry.setAlignment(Align.center);
        // Select the prefilled value so typing replaces it outright.
        entry.selectAll();
        entry.setTextFieldListener((textField, c) ->
        {
            if (c == 13 || c == 10)
                apply();
        });

        data.add(entry).width(320).height(36).padBottom(4).row();

        Label hint = new Label("type a domain or host;tcp;udp;http",
            BrainOutClient.Skin, "title-small");
        hint.setAlignment(Align.center);

        data.add(hint).width(320).padBottom(2).row();

        errorLabel = new Label("", BrainOutClient.Skin, "title-small");
        errorLabel.setAlignment(Align.center);
        errorLabel.setWrap(true);

        data.add(errorLabel).width(320).padBottom(6).row();

        addButton("APPLY", this::apply);

        for (ServerSwitcher.Preset preset : presets)
            addButton(preset.name, () -> fill(preset.lobbyServer));

        addButton("REVERT DOMAIN", this::revertDomain);

        addButton("BACK", this::close);

        return data;
    }

    @Override
    public void onInit()
    {
        super.onInit();

        setKeyboardFocus(entry);
    }

    private void fill(String value)
    {
        entry.setText(value);
        entry.selectAll();
        setKeyboardFocus(entry);
    }

    private void apply()
    {
        String raw = entry == null ? null : entry.getText();

        ServerSwitcher.ParsedEntry parsed = ServerSwitcher.parseEntry(raw, presets);

        if (parsed == null)
        {
            errorLabel.setText("Unknown server. Type a domain from servers.json,"
                + " or a full host;tcp;udp;http block.");

            Menu.playSound(MenuSound.denied);
            return;
        }

        applyPair(parsed.serverDomain, parsed.lobbyServer);
    }

    /**
     * Puts the backend domain back to brainout.org AND clears the connect
     * target, returning the client to the default platform-managed flow
     * (Steam login -> platform -> spawned lobby). This is the reliable "back to
     * default" escape hatch: a stale direct-connect target (e.g. a local stack
     * that isn't running) would otherwise leave the relaunched client stuck on
     * "connecting" forever.
     */
    private void revertDomain()
    {
        applyPair("brainout.org", null);
    }

    private void applyPair(String serverDomain, String lobbyServer)
    {
        errorLabel.setText("");

        String error = ServerSwitcher.apply(binDir, serverDomain, lobbyServer);

        if (error != null)
        {
            showError(error);
            return;
        }

        // play.conf is persisted and play.sh is relaunching; give the player a
        // beat of feedback, then hand over to the fresh client.
        data.clear();

        Label restarting = new Label("RESTARTING...", BrainOutClient.Skin, "title-gray");
        restarting.setAlignment(Align.center);

        data.add(restarting).width(320).padBottom(8).row();

        Label target = new Label(lobbyServer == null || lobbyServer.isEmpty()
            ? serverDomain + "  ->  platform-managed (default)"
            : serverDomain + "  ->  " + lobbyServer,
            BrainOutClient.Skin, "title-small");
        target.setAlignment(Align.center);
        target.setWrap(true);

        data.add(target).width(320).row();

        data.addAction(Actions.sequence(
            Actions.delay(1.5f),
            Actions.run(BrainOutClient::exit)
        ));
    }

    private void showError(String message)
    {
        data.clear();

        Label error = new Label(message, BrainOutClient.Skin, "title-small");
        error.setAlignment(Align.center);
        error.setWrap(true);

        data.add(error).width(320).padBottom(16).row();

        addButton("BACK", this::close);
    }

    private void addButton(String title, Runnable action)
    {
        TextButton button = new TextButton(title,
                BrainOutClient.Skin, "button-default");

        button.addListener(new ClickOverListener()
        {
            @Override
            public void clicked(InputEvent event, float x, float y)
            {
                Menu.playSound(MenuSound.select);

                action.run();
            }
        });

        data.add(button).size(240, 40).pad(3).row();
    }

    @Override
    public boolean escape()
    {
        close();
        return true;
    }

    private void close()
    {
        pop();
    }
}