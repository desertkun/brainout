package com.desertkun.brainout.utils;

import com.badlogic.gdx.utils.Json;
import com.badlogic.gdx.utils.JsonValue;
import com.desertkun.brainout.Constants;

public class CoreSettings implements Json.Serializable
{
    /**
     * Mirror of {@link Constants.Core#isSandboxMode()}, parsed from the top level "sandbox"
     * key of the settings file. On by default; see Constants.Core for what it does.
     *
     * Parsed explicitly by ServerSettings and ClientSettings rather than here, because the
     * settings hierarchy also reuses this class for nested condition blocks.
     */
    private boolean sandbox = true;

    public boolean isSandbox()
    {
        return sandbox;
    }

    protected void setSandbox(boolean sandbox)
    {
        this.sandbox = sandbox;
    }

    @Override
    public void write(Json json)
    {

    }

    @Override
    public void read(Json json, JsonValue jsonData)
    {
    }
}
